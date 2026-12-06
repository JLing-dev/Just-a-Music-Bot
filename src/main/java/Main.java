import club.minnced.discord.jdave.interop.JDaveSessionFactory;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.audio.AudioModuleConfig;
import net.dv8tion.jda.api.audio.AudioSendHandler;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.GuildVoiceState;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

public class Main extends ListenerAdapter {

    // ---- Settings you can tweak ----
    private static final int MAX_QUEUED_PER_USER = 10;
    private static final int MAX_QUEUE_SIZE = 100;
    private static final int PLAYLIST_LIMIT = 25;
    private static final long IDLE_LEAVE_MINUTES = 5;   // nothing playing (or paused)
    private static final long ALONE_LEAVE_MINUTES = 2;  // no humans left in the channel

    private static final ExecutorService WORKER = Executors.newCachedThreadPool();
    private static final ScheduledExecutorService SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "scheduler");
                t.setDaemon(true);
                return t;
            });

    private final Map<Long, GuildPlayer> players = new ConcurrentHashMap<>();

    public static void main(String[] args) throws Exception {
        String token = System.getenv("DISCORD_TOKEN");
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("DISCORD_TOKEN is missing.");
        }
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
                Commands.slash("skip", "Skip the current song"),
                Commands.slash("pause", "Pause the music"),
                Commands.slash("resume", "Resume the music"),
                Commands.slash("queue", "Show what's playing and what's next"),
                Commands.slash("stop", "Stop playing, clear the queue and leave")
        ).queue();
    }

    @Override
    public void onSlashCommandInteraction(@NotNull SlashCommandInteractionEvent event) {
        Guild guild = event.getGuild();
        if (guild == null) {
            event.reply("Use this in a server.").setEphemeral(true).queue();
            return;
        }
        GuildPlayer player = players.computeIfAbsent(guild.getIdLong(), id -> new GuildPlayer(guild));

        switch (event.getName()) {
            case "play" -> handlePlay(event, guild, player);
            case "skip" -> event.reply(player.skip() ? "Skipped." : "Nothing is playing.").queue();
            case "pause" -> event.reply(player.pause() ? "Paused." : "Nothing is playing.").queue();
            case "resume" -> event.reply(player.resume() ? "Resumed." : "Nothing is paused.").queue();
            case "queue" -> event.reply(player.describeQueue()).queue();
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

        long userId = event.getUser().getIdLong();
        if (player.queuedBy(userId) >= MAX_QUEUED_PER_USER) {
            event.reply("You already have " + MAX_QUEUED_PER_USER
                    + " songs in the queue. Wait for some to play first.").setEphemeral(true).queue();
            return;
        }

        String input = event.getOption("song").getAsString().trim();
        event.deferReply().queue();
        guild.getAudioManager().openAudioConnection(voiceState.getChannel());

        // Lookups take a few seconds, so keep them off Discord's event thread
        WORKER.submit(() -> {
            try {
                List<Song> songs = Song.resolveAll(input);
                GuildPlayer.AddResult result = player.enqueueAll(songs, userId);

                String message;
                if (result.added() == 0) {
                    message = "The queue limit has been reached. Wait for some songs to play first.";
                } else if (songs.size() == 1) {
                    message = (result.startedNow() ? "Now playing: " : "Queued: ") + songs.get(0).title();
                } else {
                    message = "Added " + result.added() + " songs";
                    if (result.added() < songs.size()) {
                        message += " (" + (songs.size() - result.added()) + " skipped because of queue limits)";
                    }
                    message += result.startedNow() ? ". Now playing: " + songs.get(0).title() : ".";
                }
                event.getHook().sendMessage(message).queue();
            } catch (Exception e) {
                player.idleCheck();
                event.getHook().sendMessage("Couldn't find that: " + e.getMessage()).queue();
            }
        });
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
            String key = input.trim().toLowerCase(Locale.ROOT);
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
            return resolveDirect("ytsearch1:" + input);
        }

        static Song resolveDirect(String target) throws Exception {
            Process p = new ProcessBuilder("yt-dlp", "--no-playlist", "--no-warnings",
                    "--print", "title", "--print", "webpage_url", target)
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new RuntimeException("yt-dlp timed out");
            }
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
            Process p = new ProcessBuilder("yt-dlp", "--flat-playlist", "--no-warnings",
                    "--playlist-end", String.valueOf(PLAYLIST_LIMIT),
                    "--print", "%(title)s ::: %(url)s", url)
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(60, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new RuntimeException("yt-dlp timed out");
            }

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
    }

    /** A song waiting in the queue, and who asked for it. */
    record QueueItem(Song song, long requesterId) {}

    /** yt-dlp downloads the audio and pipes it into ffmpeg, which outputs raw PCM that Discord wants. */
    static List<Process> startPipeline(String pageUrl) throws IOException {
        ProcessBuilder ytDlp = new ProcessBuilder("yt-dlp", "-f", "bestaudio/best", "--no-playlist",
                "-q", "--no-warnings", "-o", "-", pageUrl)
                .redirectError(ProcessBuilder.Redirect.INHERIT);
        ProcessBuilder ffmpeg = new ProcessBuilder("ffmpeg", "-loglevel", "error",
                "-i", "pipe:0", "-vn", "-f", "s16be", "-ar", "48000", "-ac", "2", "pipe:1")
                .redirectError(ProcessBuilder.Redirect.INHERIT);
        return ProcessBuilder.startPipeline(List.of(ytDlp, ffmpeg));
    }

    /** Queue and playback state for one server. */
    static class GuildPlayer {
        record AddResult(int added, boolean startedNow) {}

        private final Guild guild;
        private final Queue<QueueItem> queue = new ConcurrentLinkedQueue<>();
        private StreamHandler current;
        private Song nowPlaying;
        private StreamHandler preloaded;
        private QueueItem preloadedItem;
        private ScheduledFuture<?> idleLeave;
        private ScheduledFuture<?> aloneLeave;

        GuildPlayer(Guild guild) {
            this.guild = guild;
        }

        synchronized int queuedBy(long userId) {
            int count = 0;
            for (QueueItem item : queue) {
                if (item.requesterId() == userId) count++;
            }
            return count;
        }

        /** Starts fetching the next queued song in the background, so it's ready the moment it's needed. */
        private synchronized void preloadNext() {
            if (preloaded != null) return;
            QueueItem next = queue.peek();
            if (next == null) return;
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

        /** Adds songs, respecting the queue limits. Starts playing if nothing was playing. */
        synchronized AddResult enqueueAll(List<Song> songs, long requesterId) {
            int room = Math.min(MAX_QUEUED_PER_USER - queuedBy(requesterId), MAX_QUEUE_SIZE - queue.size());
            int added = 0;
            for (Song song : songs) {
                if (added >= room) break;
                queue.add(new QueueItem(song, requesterId));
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
            playNext();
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

        synchronized void stop() {
            cancelIdleLeave();
            cancelAloneLeave();
            queue.clear();
            if (current != null) {
                current.stop();
                current = null;
            }
            nowPlaying = null;
            guild.getAudioManager().setSendingHandler(null);
            guild.getAudioManager().closeAudioConnection();
        }

        synchronized String describeQueue() {
            if (nowPlaying == null && queue.isEmpty()) return "The queue is empty.";
            StringBuilder sb = new StringBuilder();
            if (nowPlaying != null) {
                boolean paused = current != null && current.isPaused();
                sb.append(paused ? "Paused: " : "Now playing: ").append(nowPlaying.title()).append("\n");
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

        private synchronized void playNext() {
            cancelIdleLeave();
            if (current != null) {
                current.stop();
                current = null;
            }
            nowPlaying = null;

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
                    nowPlaying = song;
                    guild.getAudioManager().setSendingHandler(current);
                    preloadNext();
                    return;
                } catch (IOException e) {
                    System.err.println("Couldn't start " + song.title() + ": " + e.getMessage());
                }
            }
            discardPreload();
            guild.getAudioManager().setSendingHandler(null); // queue is empty
            scheduleIdleLeave();
        }

        private synchronized void onTrackEnd(StreamHandler finished) {
            if (current == finished) {
                playNext();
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

    /** Feeds ffmpeg's PCM output to JDA in 20 ms frames. */
    static class StreamHandler implements AudioSendHandler {
        private static final int FRAME_BYTES = 3840; // 20 ms of 48 kHz, 16-bit, stereo

        private final BlockingQueue<byte[]> frames = new ArrayBlockingQueue<>(500); // ~10 s buffer
        private final List<Process> processes;
        private final Consumer<StreamHandler> onEnd;
        private final AtomicBoolean ended = new AtomicBoolean(false);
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
        }

        @Override
        public boolean canProvide() {
            if (stopped || paused) return false;
            boolean done = readerDone;
            if (!frames.isEmpty()) return true;
            if (done && ended.compareAndSet(false, true)) {
                onEnd.accept(this); // song finished
            }
            return false;
        }

        @Override
        public ByteBuffer provide20MsAudio() {
            byte[] frame = frames.poll();
            return frame == null ? null : ByteBuffer.wrap(frame);
        }

        void setPaused(boolean paused) {
            this.paused = paused;
        }

        boolean isPaused() {
            return paused;
        }

        void stop() {
            stopped = true;
            processes.forEach(Process::destroyForcibly);
            frames.clear();
        }
    }
}