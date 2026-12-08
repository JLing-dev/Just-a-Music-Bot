import club.minnced.discord.jdave.interop.JDaveSessionFactory;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.audio.AudioModuleConfig;
import net.dv8tion.jda.api.audio.AudioSendHandler;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.GuildVoiceState;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import org.jetbrains.annotations.NotNull;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Main extends ListenerAdapter {

    // ---- Settings you can tweak ----
    private static final int MAX_QUEUED_PER_USER = 10;
    private static final int MAX_QUEUE_SIZE = 100;
    private static final int PLAYLIST_LIMIT = 25;
    private static final long IDLE_LEAVE_MINUTES = 5;    // nothing playing (or paused)
    private static final long ALONE_LEAVE_MINUTES = 2;   // no humans left in the channel
    private static final long SEARCH_EXPIRY_MS = 5 * 60 * 1000; // how long a /search dropdown stays valid

    private static final ExecutorService WORKER = Executors.newCachedThreadPool();
    private static final ScheduledExecutorService SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "scheduler");
                t.setDaemon(true);
                return t;
            });

    enum LoopMode { OFF, SONG, QUEUE }

    /** How the current song is leaving: finished by itself, skipped by a person, or dropped entirely. */
    enum Advance { FINISHED, SKIPPED, DROP }

    record PendingSearch(long userId, List<TrackInfo> results, long createdAt) {}

    private final Map<Long, GuildPlayer> players = new ConcurrentHashMap<>();
    private final Map<String, PendingSearch> pendingSearches = new ConcurrentHashMap<>();

    public static void main(String[] args) throws Exception {
        String token = System.getenv("DISCORD_TOKEN");
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("DISCORD_TOKEN is missing.");
        }
        ResolveCache.load();
        JDABuilder.createDefault(token)
                .setAudioModuleConfig(new AudioModuleConfig()
                        .withDaveSessionFactory(new JDaveSessionFactory()))
                .enableIntents(GatewayIntent.GUILD_VOICE_STATES)
                .enableCache(CacheFlag.VOICE_STATE)
                .addEventListeners(new Main())
                .build();
    }

    @Override
    public void onReady(@NotNull ReadyEvent event) {
        System.out.println(event.getJDA().getSelfUser().getName() + " is online!");
        event.getJDA().updateCommands().addCommands(
                Commands.slash("play", "Play a song or playlist from a link or a search")
                        .addOption(OptionType.STRING, "song", "A URL or the name of a song", true),
                Commands.slash("search", "Search for a song and pick the right one")
                        .addOption(OptionType.STRING, "query", "What to search for", true),
                Commands.slash("skip", "Skip the current song"),
                Commands.slash("pause", "Pause the music"),
                Commands.slash("resume", "Resume the music"),
                Commands.slash("nowplaying", "Show the current song"),
                Commands.slash("queue", "Show what's playing and what's next"),
                Commands.slash("shuffle", "Shuffle the queue"),
                Commands.slash("loop", "Repeat the current song or the whole queue")
                        .addOptions(new OptionData(OptionType.STRING, "mode", "What to repeat", true)
                                .addChoice("off", "off")
                                .addChoice("song", "song")
                                .addChoice("queue", "queue")),
                Commands.slash("remove", "Remove a song from the queue")
                        .addOptions(new OptionData(OptionType.INTEGER, "position", "Its number in /queue", true)
                                .setMinValue(1)),
                Commands.slash("wrongsong", "The current song is the wrong version: play the next best match"),
                Commands.slash("stop", "Stop playing, clear the queue and leave")
        ).queue();
    }

    @Override
    public void onSlashCommandInteraction(@NotNull SlashCommandInteractionEvent event) {
        try {
            handleCommand(event);
        } catch (Exception e) {
            e.printStackTrace();
            String message = "Something went wrong: " + e.getMessage();
            if (event.isAcknowledged()) {
                event.getHook().sendMessage(message).queue(null, ignored -> {});
            } else {
                event.reply(message).setEphemeral(true).queue(null, ignored -> {});
            }
        }
    }

    private void handleCommand(SlashCommandInteractionEvent event) {
        Guild guild = event.getGuild();
        if (guild == null) {
            event.reply("Use this in a server.").setEphemeral(true).queue();
            return;
        }
        GuildPlayer player = players.computeIfAbsent(guild.getIdLong(), id -> new GuildPlayer(guild));

        switch (event.getName()) {
            case "play" -> handlePlay(event, guild, player);
            case "search" -> handleSearch(event);
            case "wrongsong" -> handleWrongSong(event, player);
            case "skip" -> event.reply(player.skip() ? "Skipped." : "Nothing is playing.").queue();
            case "pause" -> event.reply(player.pause() ? "Paused." : "Nothing is playing.").queue();
            case "resume" -> event.reply(player.resume() ? "Resumed." : "Nothing is paused.").queue();
            case "nowplaying" -> event.reply(player.describeNowPlaying()).queue();
            case "queue" -> event.reply(player.describeQueue()).queue();
            case "shuffle" -> {
                int count = player.shuffle();
                event.reply(count < 2 ? "Need at least 2 songs in the queue to shuffle."
                        : "Shuffled " + count + " songs.").queue();
            }
            case "loop" -> {
                LoopMode mode = LoopMode.valueOf(event.getOption("mode").getAsString().toUpperCase(Locale.ROOT));
                player.setLoop(mode);
                event.reply("Loop: " + mode.name().toLowerCase(Locale.ROOT)).queue();
            }
            case "remove" -> {
                int position = (int) event.getOption("position").getAsLong();
                Song removed = player.remove(position);
                event.reply(removed == null ? "There's no song at position " + position + "."
                        : "Removed: " + removed.title()).queue();
            }
            case "stop" -> {
                player.stop();
                event.reply("Stopped and left the channel.").queue();
            }
            default -> event.reply("Unknown command.").setEphemeral(true).queue();
        }
    }

    /** Leave when everyone else has left the voice channel. */
    @Override
    public void onGuildVoiceUpdate(@NotNull GuildVoiceUpdateEvent event) {
        Guild guild = event.getGuild();
        GuildPlayer player = players.get(guild.getIdLong());
        if (player == null) return;
        AudioChannel connected = guild.getAudioManager().getConnectedChannel();
        if (connected == null) return;
        boolean alone = connected.getMembers().stream().noneMatch(m -> !m.getUser().isBot());
        player.setAlone(alone);
    }

    private void handlePlay(SlashCommandInteractionEvent event, Guild guild, GuildPlayer player) {
        Member member = event.getMember();
        GuildVoiceState voiceState = member == null ? null : member.getVoiceState();
        if (voiceState == null || !voiceState.inAudioChannel()) {
            event.reply("Join a voice channel first.").setEphemeral(true).queue();
            return;
        }
        String problem = voiceProblem(guild, voiceState.getChannel());
        if (problem != null) {
            event.reply(problem).setEphemeral(true).queue();
            return;
        }

        long userId = event.getUser().getIdLong();
        if (player.queuedBy(userId) >= MAX_QUEUED_PER_USER) {
            event.reply("You already have " + MAX_QUEUED_PER_USER
                    + " songs in the queue. Wait for some to play first.").setEphemeral(true).queue();
            return;
        }

        String input = event.getOption("song").getAsString().trim();
        event.deferReply().queue();
        player.setNotifyChannel(event.getChannel());
        guild.getAudioManager().openAudioConnection(voiceState.getChannel());

        // Lookups take a few seconds, so keep them off Discord's event thread
        WORKER.submit(() -> {
            try {
                List<Song> songs = Song.resolveAll(input);
                GuildPlayer.AddResult result = player.enqueueAll(songs, userId, input);
                event.getHook().sendMessage(describeAdd(result, songs)).queue();
            } catch (Exception e) {
                player.idleCheck();
                event.getHook().sendMessage("Couldn't find that: " + e.getMessage()).queue();
            }
        });
    }

    /** /search: show the top iTunes matches in a dropdown. */
    private void handleSearch(SlashCommandInteractionEvent event) {
        String query = event.getOption("query").getAsString().trim();
        long userId = event.getUser().getIdLong();
        event.deferReply().queue();

        WORKER.submit(() -> {
            try {
                List<TrackInfo> results = ItunesClient.searchAll(query, 5);
                if (results.isEmpty()) {
                    event.getHook().sendMessage("No songs found for that. Try /play, which can also search YouTube directly.").queue();
                    return;
                }

                long now = System.currentTimeMillis();
                pendingSearches.values().removeIf(p -> now - p.createdAt() > SEARCH_EXPIRY_MS);
                String searchId = UUID.randomUUID().toString().substring(0, 8);
                pendingSearches.put(searchId, new PendingSearch(userId, results, now));

                StringSelectMenu.Builder menu = StringSelectMenu.create("pick:" + searchId)
                        .setPlaceholder("Pick the right song");
                for (int i = 0; i < results.size(); i++) {
                    TrackInfo t = results.get(i);
                    menu.addOption(cut(t.display(), 100), String.valueOf(i), fmt(t.durationSeconds()));
                }
                event.getHook().sendMessage("Which one did you mean?")
                        .addComponents(ActionRow.of(menu.build())).queue();
            } catch (Exception e) {
                event.getHook().sendMessage("Search failed: " + e.getMessage()).queue();
            }
        });
    }

    /** The person picked a result from a /search dropdown. */
    @Override
    public void onStringSelectInteraction(@NotNull StringSelectInteractionEvent event) {
        if (!event.getComponentId().startsWith("pick:")) return;
        String searchId = event.getComponentId().substring("pick:".length());
        PendingSearch pending = pendingSearches.get(searchId);
        Guild guild = event.getGuild();
        Member member = event.getMember();

        if (pending == null || guild == null || member == null) {
            event.reply("That search has expired. Run /search again.").setEphemeral(true).queue();
            return;
        }
        if (pending.userId() != event.getUser().getIdLong()) {
            event.reply("Only the person who searched can pick a result.").setEphemeral(true).queue();
            return;
        }
        GuildVoiceState voiceState = member.getVoiceState();
        if (voiceState == null || !voiceState.inAudioChannel()) {
            event.reply("Join a voice channel first, then pick again.").setEphemeral(true).queue();
            return;
        }
        String problem = voiceProblem(guild, voiceState.getChannel());
        if (problem != null) {
            event.reply(problem).setEphemeral(true).queue();
            return;
        }
        if (!pendingSearches.remove(searchId, pending)) {
            return; // already handled
        }

        TrackInfo info = pending.results().get(Integer.parseInt(event.getValues().get(0)));
        long userId = event.getUser().getIdLong();
        GuildPlayer player = players.computeIfAbsent(guild.getIdLong(), id -> new GuildPlayer(guild));
        player.setNotifyChannel(event.getChannel());

        event.editMessage("Picked: " + info.display() + " - looking it up...")
                .setComponents(Collections.emptyList()).queue();
        guild.getAudioManager().openAudioConnection(voiceState.getChannel());

        WORKER.submit(() -> {
            try {
                Song song = TrackMatcher.findBest(info, "");
                GuildPlayer.AddResult result = player.enqueueAll(List.of(song), userId, info.display());
                event.getHook().sendMessage(describeAdd(result, List.of(song))).queue();
            } catch (Exception e) {
                player.idleCheck();
                event.getHook().sendMessage("Couldn't find that: " + e.getMessage()).queue();
            }
        });
    }

    /** /wrongsong: blacklist the current video and play the next best match. */
    private void handleWrongSong(SlashCommandInteractionEvent event, GuildPlayer player) {
        QueueItem item = player.currentItem();
        if (item == null) {
            event.reply("Nothing is playing.").setEphemeral(true).queue();
            return;
        }
        String query = item.query();
        if (!Song.isReMatchable(query)) {
            event.reply("That song came from a direct link, so there's nothing to correct.")
                    .setEphemeral(true).queue();
            return;
        }

        event.deferReply().queue();
        player.setNotifyChannel(event.getChannel());
        WORKER.submit(() -> {
            try {
                String badId = Song.videoId(item.song().pageUrl());
                if (badId != null) TrackMatcher.ban(badId);
                ResolveCache.remove(ResolveCache.key(query));

                Song better = Song.resolve(query); // runs the matching again, without the banned video
                boolean replaced = player.replaceCurrent(item, new QueueItem(better, item.requesterId(), query));
                event.getHook().sendMessage(replaced ? "Replaced it with: " + better.title()
                        : "That song already finished.").queue();
            } catch (Exception e) {
                event.getHook().sendMessage("Couldn't find another match: " + e.getMessage()).queue();
            }
        });
    }

    /** Returns a sentence explaining why the bot can't join this voice channel, or null if it can. */
    private static String voiceProblem(Guild guild, AudioChannelUnion channel) {
        Member self = guild.getSelfMember();
        List<String> missing = new ArrayList<>();
        if (!self.hasPermission(channel, Permission.VIEW_CHANNEL)) missing.add("View Channel");
        if (!self.hasPermission(channel, Permission.VOICE_CONNECT)) missing.add("Connect");
        if (!self.hasPermission(channel, Permission.VOICE_SPEAK)) missing.add("Speak");
        if (!missing.isEmpty()) {
            return "I can't use " + channel.getAsMention() + " because my role is missing: "
                    + String.join(", ", missing)
                    + ". Give my role those permissions on that channel (or its category).";
        }

        AudioChannel connected = guild.getAudioManager().getConnectedChannel();
        boolean alreadyThere = connected != null && connected.getIdLong() == channel.getIdLong();
        if (!alreadyThere && channel.getType() == ChannelType.VOICE) {
            VoiceChannel voice = channel.asVoiceChannel();
            int limit = voice.getUserLimit();
            if (limit > 0 && voice.getMembers().size() >= limit
                    && !self.hasPermission(channel, Permission.VOICE_MOVE_OTHERS)) {
                return channel.getAsMention() + " is full (" + limit + " users). Make room, or give my role "
                        + "the Move Members permission so I can join anyway.";
            }
        }
        return null;
    }

    private static String describeAdd(GuildPlayer.AddResult result, List<Song> songs) {
        if (result.added() == 0) {
            return "The queue limit has been reached. Wait for some songs to play first.";
        }
        if (songs.size() == 1) {
            return (result.startedNow() ? "Now playing: " : "Queued: ") + songs.get(0).title();
        }
        String message = "Added " + result.added() + " songs";
        if (result.added() < songs.size()) {
            message += " (" + (songs.size() - result.added()) + " skipped because of queue limits)";
        }
        return message + (result.startedNow() ? ". Now playing: " + songs.get(0).title() : ".");
    }

    private static String fmt(long totalSeconds) {
        return String.format("%d:%02d", totalSeconds / 60, totalSeconds % 60);
    }

    private static String cut(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }

    /** A song we know how to stream: a display title plus a page URL for yt-dlp. */
    record Song(String title, String pageUrl) {

        /** Everything a request turns into: one song, or the first songs of a playlist. */
        static List<Song> resolveAll(String input) throws Exception {
            if (isPlaylistUrl(input)) {
                return resolvePlaylist(input);
            }
            return List.of(resolve(input));
        }

        /** Remembers results, so asking for the same thing again is fast. */
        static Song resolve(String input) throws Exception {
            String key = ResolveCache.key(input);
            Song cached = ResolveCache.get(key);
            if (cached != null) return cached;
            Song song = resolveUncached(input);
            ResolveCache.put(key, song);
            return song;
        }

        /** Turns whatever the person typed into the best song to play. */
        static Song resolveUncached(String input) throws Exception {
            String lower = input.toLowerCase(Locale.ROOT);

            if (lower.contains("spotify.com/") || lower.startsWith("spotify:")) {
                throw new RuntimeException("Spotify links aren't supported yet - try the song name instead.");
            }
            if (lower.contains("music.apple.com/")) {
                Optional<TrackInfo> info = ItunesClient.fromAppleMusicUrl(input);
                if (info.isEmpty()) {
                    throw new RuntimeException("Please use a link to a single Apple Music song.");
                }
                return TrackMatcher.findBest(info.get(), "");
            }
            if (input.startsWith("http")) {
                return resolveDirect(input); // YouTube, SoundCloud, etc.: play exactly what was linked
            }
            if (!TrackMatcher.wantsVariant(input)) {
                Optional<TrackInfo> info = ItunesClient.search(input);
                if (info.isPresent()) {
                    System.out.println("Looked up: " + info.get().display());
                    return TrackMatcher.findBest(info.get(), input);
                }
            }
            // Asked for a live/remix/etc. version, or iTunes doesn't know it: trust YouTube's top result
            return TrackMatcher.topResult(input);
        }

        static Song resolveDirect(String target) throws Exception {
            String out = YtDlp.run(List.of("yt-dlp", "--no-playlist", "--no-warnings",
                    "--print", "title", "--print", "webpage_url", target), 30);
            String[] lines = out.strip().split("\\R");
            if (lines.length < 2) {
                throw new RuntimeException("yt-dlp found nothing");
            }
            return new Song(lines[0].trim(), lines[1].trim());
        }

        /** Only links to a playlist page count. A video link that merely has list= in it plays just that video. */
        static boolean isPlaylistUrl(String input) {
            String lower = input.toLowerCase(Locale.ROOT);
            return lower.contains("youtube.com/playlist") && lower.contains("list=");
        }

        static List<Song> resolvePlaylist(String url) throws Exception {
            String out = YtDlp.run(List.of("yt-dlp", "--flat-playlist", "--no-warnings",
                    "--playlist-end", String.valueOf(PLAYLIST_LIMIT),
                    "--print", "%(title)s ::: %(url)s", url), 60);

            List<Song> songs = new ArrayList<>();
            for (String line : out.split("\\R")) {
                String[] parts = line.split(Pattern.quote(" ::: "), -1);
                if (parts.length != 2) continue;
                String link = parts[1].trim();
                if (!link.startsWith("http")) {
                    if (link.matches("[\\w-]{11}")) link = "https://www.youtube.com/watch?v=" + link;
                    else continue;
                }
                songs.add(new Song(parts[0].trim(), link));
            }
            if (songs.isEmpty()) {
                throw new RuntimeException("couldn't read that playlist");
            }
            return songs;
        }

        /** True if the request was a search or an Apple Music link, so a better match can be found. */
        static boolean isReMatchable(String query) {
            String lower = query.toLowerCase(Locale.ROOT);
            return !lower.startsWith("http") || lower.contains("music.apple.com/");
        }

        /** The YouTube video id inside a watch link, or null. */
        static String videoId(String url) {
            Matcher m = Pattern.compile("[?&]v=([\\w-]{11})").matcher(url);
            return m.find() ? m.group(1) : null;
        }
    }

    /** A song waiting in the queue, who asked for it, and what they typed (used by /wrongsong). */
    record QueueItem(Song song, long requesterId, String query) {}

    /**
     * yt-dlp downloads the audio and pipes it into ffmpeg, which outputs raw PCM that Discord wants.
     * yt-dlp's error output is captured by StreamHandler so we can tell people what went wrong.
     */
    static List<Process> startPipeline(String pageUrl) throws IOException {
        ProcessBuilder ytDlp = new ProcessBuilder("yt-dlp", "-f", "bestaudio/best", "--no-playlist",
                "-q", "--no-warnings", "-o", "-", pageUrl);
        ProcessBuilder ffmpeg = new ProcessBuilder("ffmpeg", "-loglevel", "error",
                "-i", "pipe:0", "-vn", "-f", "s16be", "-ar", "48000", "-ac", "2", "pipe:1")
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        return ProcessBuilder.startPipeline(List.of(ytDlp, ffmpeg));
    }

    /** Queue and playback state for one server. */
    static class GuildPlayer {
        record AddResult(int added, boolean startedNow) {}

        private final Guild guild;
        private final Deque<QueueItem> queue = new ConcurrentLinkedDeque<>();
        private StreamHandler current;
        private QueueItem currentItem;
        private StreamHandler preloaded;
        private QueueItem preloadedItem;
        private LoopMode loop = LoopMode.OFF;
        private ScheduledFuture<?> idleLeave;
        private ScheduledFuture<?> aloneLeave;

        private volatile MessageChannel notifyChannel;
        private String lastNotice = "";
        private long lastNoticeAt = 0;

        GuildPlayer(Guild guild) {
            this.guild = guild;
        }

        /** Problems (like a song that couldn't be downloaded) are reported in the channel last used for commands. */
        void setNotifyChannel(MessageChannel channel) {
            this.notifyChannel = channel;
        }

        /** Posts a problem report in the channel (the same message at most once a minute). */
        private void notifyProblem(String text) {
            long now = System.currentTimeMillis();
            synchronized (this) {
                if (text.equals(lastNotice) && now - lastNoticeAt < 60_000) return;
                lastNotice = text;
                lastNoticeAt = now;
            }
            MessageChannel channel = notifyChannel;
            if (channel == null) return;
            channel.sendMessage(text).queue(null,
                    error -> System.err.println("Couldn't post in the channel: " + error.getMessage()));
        }

        synchronized int queuedBy(long userId) {
            int count = 0;
            for (QueueItem item : queue) {
                if (item.requesterId() == userId) count++;
            }
            return count;
        }

        synchronized QueueItem currentItem() {
            return currentItem;
        }

        /** Adds songs, respecting the queue limits. Starts playing if nothing was playing. */
        synchronized AddResult enqueueAll(List<Song> songs, long requesterId, String query) {
            int room = Math.min(MAX_QUEUED_PER_USER - queuedBy(requesterId), MAX_QUEUE_SIZE - queue.size());
            int added = 0;
            for (Song song : songs) {
                if (added >= room) break;
                queue.addLast(new QueueItem(song, requesterId, query));
                added++;
            }
            boolean startedNow = false;
            if (current == null && added > 0) {
                playNext();
                startedNow = current != null;
            }
            if (current == null) scheduleIdleLeave();
            if (current != null) preloadNext();
            return new AddResult(added, startedNow);
        }

        synchronized boolean skip() {
            if (current == null) return false;
            advance(Advance.SKIPPED);
            return true;
        }

        synchronized boolean pause() {
            if (current == null || current.isPaused()) return false;
            current.setPaused(true);
            scheduleIdleLeave(); // don't sit paused forever
            return true;
        }

        synchronized boolean resume() {
            if (current == null || !current.isPaused()) return false;
            current.setPaused(false);
            cancelIdleLeave();
            return true;
        }

        synchronized void setLoop(LoopMode mode) {
            loop = mode;
            discardPreload();
            if (current != null) preloadNext();
        }

        /** Shuffles the waiting songs (not the one playing). Returns how many there are. */
        synchronized int shuffle() {
            List<QueueItem> items = new ArrayList<>(queue);
            if (items.size() < 2) return items.size();
            Collections.shuffle(items);
            queue.clear();
            queue.addAll(items);
            discardPreload();
            preloadNext();
            return items.size();
        }

        /** Removes the song at this position in the queue (1 = next up). Returns it, or null if there isn't one. */
        synchronized Song remove(int position) {
            int i = 1;
            for (Iterator<QueueItem> it = queue.iterator(); it.hasNext(); i++) {
                QueueItem item = it.next();
                if (i == position) {
                    it.remove();
                    if (position == 1) {
                        discardPreload();
                        preloadNext();
                    }
                    return item.song();
                }
            }
            return null;
        }

        /** Swaps the song that's playing for a better match. Returns false if it already finished. */
        synchronized boolean replaceCurrent(QueueItem old, QueueItem replacement) {
            if (currentItem != old) return false;
            queue.addFirst(replacement);
            advance(Advance.DROP);
            return true;
        }

        synchronized void stop() {
            cancelIdleLeave();
            cancelAloneLeave();
            queue.clear();
            discardPreload();
            loop = LoopMode.OFF;
            if (current != null) {
                current.stop();
                current = null;
            }
            currentItem = null;
            guild.getAudioManager().setSendingHandler(null);
            guild.getAudioManager().closeAudioConnection();
        }

        synchronized String describeNowPlaying() {
            if (currentItem == null || current == null) return "Nothing is playing.";
            StringBuilder sb = new StringBuilder();
            sb.append(current.isPaused() ? "Paused: " : "Now playing: ").append(currentItem.song().title());
            sb.append(" (").append(fmt(current.elapsedSeconds())).append(" in)");
            sb.append("\n<").append(currentItem.song().pageUrl()).append(">");
            if (loop != LoopMode.OFF) {
                sb.append("\nLoop: ").append(loop.name().toLowerCase(Locale.ROOT));
            }
            return sb.toString();
        }

        synchronized String describeQueue() {
            if (currentItem == null && queue.isEmpty()) return "The queue is empty.";
            StringBuilder sb = new StringBuilder();
            if (currentItem != null) {
                boolean paused = current != null && current.isPaused();
                sb.append(paused ? "Paused: " : "Now playing: ").append(currentItem.song().title()).append("\n");
            }
            if (loop != LoopMode.OFF) {
                sb.append("Loop: ").append(loop.name().toLowerCase(Locale.ROOT)).append("\n");
            }
            if (!queue.isEmpty()) {
                sb.append("\nUp next:\n");
                int i = 1;
                for (QueueItem item : queue) {
                    if (i > 10) {
                        sb.append("...and ").append(queue.size() - 10).append(" more");
                        break;
                    }
                    sb.append(i++).append(". ").append(item.song().title()).append("\n");
                }
            }
            return sb.toString().strip();
        }

        /** Called when a request failed: make sure an idle bot doesn't stay in the channel. */
        synchronized void idleCheck() {
            if (current == null) scheduleIdleLeave();
        }

        synchronized void setAlone(boolean alone) {
            if (alone) {
                if (aloneLeave == null) {
                    aloneLeave = SCHEDULER.schedule(this::stop, ALONE_LEAVE_MINUTES, TimeUnit.MINUTES);
                }
            } else {
                cancelAloneLeave();
            }
        }

        /** Moves on from the current song, applying the loop mode. */
        private synchronized void advance(Advance how) {
            QueueItem finished = currentItem;
            if (finished != null) {
                if (how == Advance.FINISHED && loop == LoopMode.SONG) {
                    queue.addFirst(finished);          // play it again
                } else if (how != Advance.DROP && loop == LoopMode.QUEUE) {
                    queue.addLast(finished);           // goes to the back of the queue
                }
            }
            playNext();
        }

        private synchronized void playNext() {
            cancelIdleLeave();
            if (current != null) {
                current.stop();
                current = null;
            }
            currentItem = null;

            QueueItem item;
            while ((item = queue.poll()) != null) {
                Song song = item.song();
                try {
                    if (preloaded != null && preloadedItem == item) {
                        current = preloaded; // already warmed up
                        preloaded = null;
                        preloadedItem = null;
                    } else {
                        discardPreload();
                        current = new StreamHandler(startPipeline(song.pageUrl()),
                                finished -> WORKER.submit(() -> onTrackEnd(finished)));
                    }
                    currentItem = item;
                    guild.getAudioManager().setSendingHandler(current);
                    preloadNext();
                    return;
                } catch (IOException e) {
                    System.err.println("Couldn't start " + song.title() + ": " + e.getMessage());
                    notifyProblem("Couldn't start **" + song.title()
                            + "**: the bot's audio tools failed to launch. (Server owner: check yt-dlp and ffmpeg.)");
                }
            }
            discardPreload();
            guild.getAudioManager().setSendingHandler(null); // queue is empty
            scheduleIdleLeave();
        }

        /** A song stopped producing audio. If it barely played, it failed to download, so say why. */
        private void onTrackEnd(StreamHandler finished) {
            boolean failed = finished.framesPlayed() < 150; // under about 3 seconds
            String details = failed ? finished.errorText() : ""; // waits up to a second for yt-dlp's last words
            handleTrackEnd(finished, failed, details);
        }

        private synchronized void handleTrackEnd(StreamHandler finished, boolean failed, String details) {
            if (current != finished) return;
            if (failed) {
                String title = currentItem != null ? currentItem.song().title() : "that song";
                if (!details.isBlank()) {
                    System.err.println("Playback of " + title + " failed:\n" + details);
                }
                String reason = YtDlp.explain(details);
                notifyProblem("Couldn't play **" + title + "**: "
                        + (reason != null ? reason : "the download failed."));
            }
            advance(failed ? Advance.DROP : Advance.FINISHED);
        }

        /** Which song will play after this one, given the loop mode. */
        private QueueItem peekNext() {
            if (loop == LoopMode.SONG) return currentItem;
            QueueItem head = queue.peek();
            if (head != null) return head;
            return loop == LoopMode.QUEUE ? currentItem : null;
        }

        /** Starts fetching the next song in the background, so it's ready the moment it's needed. */
        private synchronized void preloadNext() {
            QueueItem next = peekNext();
            if (next == null) {
                discardPreload();
                return;
            }
            if (preloaded != null && preloadedItem == next) return;
            discardPreload();
            try {
                preloaded = new StreamHandler(startPipeline(next.song().pageUrl()),
                        finished -> WORKER.submit(() -> onTrackEnd(finished)));
                preloadedItem = next;
            } catch (IOException e) {
                System.err.println("Couldn't preload " + next.song().title() + ": " + e.getMessage());
            }
        }

        private synchronized void discardPreload() {
            if (preloaded != null) {
                preloaded.stop();
                preloaded = null;
                preloadedItem = null;
            }
        }

        private synchronized void scheduleIdleLeave() {
            cancelIdleLeave();
            idleLeave = SCHEDULER.schedule(this::stop, IDLE_LEAVE_MINUTES, TimeUnit.MINUTES);
        }

        private synchronized void cancelIdleLeave() {
            if (idleLeave != null) {
                idleLeave.cancel(false);
                idleLeave = null;
            }
        }

        private synchronized void cancelAloneLeave() {
            if (aloneLeave != null) {
                aloneLeave.cancel(false);
                aloneLeave = null;
            }
        }
    }

    /** Feeds ffmpeg's PCM output to JDA in 20 ms frames, and remembers yt-dlp's error output. */
    static class StreamHandler implements AudioSendHandler {
        private static final int FRAME_BYTES = 3840; // 20 ms of 48 kHz, 16-bit, stereo

        private final BlockingQueue<byte[]> frames = new ArrayBlockingQueue<>(500); // ~10 s buffer
        private final List<Process> processes;
        private final Consumer<StreamHandler> onEnd;
        private final AtomicBoolean ended = new AtomicBoolean(false);
        private final AtomicLong framesPlayed = new AtomicLong();
        private final Deque<String> errorLines = new ConcurrentLinkedDeque<>();
        private final Thread errorReader;
        private volatile boolean readerDone = false;
        private volatile boolean stopped = false;
        private volatile boolean paused = false;

        StreamHandler(List<Process> processes, Consumer<StreamHandler> onEnd) {
            this.processes = processes;
            this.onEnd = onEnd;

            Thread reader = new Thread(() -> {
                try (InputStream in = processes.get(processes.size() - 1).getInputStream()) {
                    while (!stopped) {
                        byte[] frame = in.readNBytes(FRAME_BYTES);
                        if (frame.length < FRAME_BYTES) break; // end of the stream
                        frames.put(frame);
                    }
                } catch (Exception ignored) {
                    // stream closed or interrupted
                }
                readerDone = true;
            }, "audio-reader");
            reader.setDaemon(true);
            reader.start();

            // Keep the last few lines yt-dlp says, so a failed song can be explained
            errorReader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(
                        processes.get(0).getErrorStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        errorLines.addLast(line);
                        if (errorLines.size() > 20) errorLines.pollFirst();
                    }
                } catch (IOException ignored) {
                    // stream closed
                }
            }, "ytdlp-errors");
            errorReader.setDaemon(true);
            errorReader.start();
        }

        @Override
        public boolean canProvide() {
            if (stopped || paused) return false;
            boolean done = readerDone;
            if (!frames.isEmpty()) return true;
            if (done && ended.compareAndSet(false, true)) {
                onEnd.accept(this); // song finished (or failed)
            }
            return false;
        }

        @Override
        public ByteBuffer provide20MsAudio() {
            byte[] frame = frames.poll();
            if (frame == null) return null;
            framesPlayed.incrementAndGet();
            return ByteBuffer.wrap(frame);
        }

        long framesPlayed() {
            return framesPlayed.get();
        }

        long elapsedSeconds() {
            return framesPlayed.get() / 50; // 50 frames per second
        }

        /** yt-dlp's recent error output. Waits up to a second so the last lines have arrived. */
        String errorText() {
            try {
                errorReader.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return String.join("\n", errorLines);
        }

        void setPaused(boolean paused) {
            this.paused = paused;
        }

        boolean isPaused() {
            return paused;
        }

        void stop() {
            stopped = true;
            frames.clear();
            // Clean up off-thread: ask yt-dlp to quit first so it stops properly, then make sure everything is gone
            WORKER.submit(() -> {
                Process downloader = processes.get(0);
                downloader.destroy();
                try {
                    downloader.waitFor(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                processes.forEach(Process::destroyForcibly);
            });
        }
    }
}