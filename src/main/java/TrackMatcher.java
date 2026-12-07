import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class TrackMatcher {

    private static final String SEP = " ::: ";

    // Words that usually mean "not the studio version" (unless the person asked for them)
    private static final List<String> HARD_PENALTY = List.of(
            "live", "cover", "remix", "karaoke", "instrumental", "slowed", "reverb", "sped up",
            "speed up", "nightcore", "8d", "reaction", "tutorial", "lesson", "mashup",
            "flashmob", "acoustic", "parody", "medley");
    private static final List<String> SOFT_PENALTY = List.of(
            "lyrics", "lyric video", "full album", "playlist", "compilation", "hour");

    private record Candidate(String id, String title, String channel, int duration) {}

    // Videos people reported as the wrong match (cleared when the bot restarts)
    private static final Set<String> BANNED = ConcurrentHashMap.newKeySet();

    public static void ban(String videoId) {
        BANNED.add(videoId);
    }

    /** The first YouTube result that hasn't been reported as wrong. Used when iTunes can't help. */
    public static Main.Song topResult(String query) throws Exception {
        for (Candidate c : search(query)) {
            if (BANNED.contains(c.id())) continue;
            return new Main.Song(c.title(), "https://www.youtube.com/watch?v=" + c.id());
        }
        throw new RuntimeException("no YouTube results for " + query);
    }

    /** True if the person typed something like "live" or "remix", so we shouldn't force the studio version. */
    public static boolean wantsVariant(String userQuery) {
        String padded = " " + norm(userQuery) + " ";
        for (String word : HARD_PENALTY) {
            if (padded.contains(" " + word + " ")) return true;
        }
        return false;
    }

    /** Finds the YouTube video that best matches the real song. */
    public static Main.Song findBest(TrackInfo info, String userQuery) throws Exception {
        List<Candidate> candidates = search(info.artist() + " " + info.title());

        System.out.println("Candidates for " + info.display() + " (" + info.durationSeconds() + "s):");
        Candidate best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Candidate c : candidates) {
            if (BANNED.contains(c.id())) continue;
            double s = score(c, info, userQuery);
            System.out.printf("  %6.1f  %s | %s | %ds%n", s, c.title(), c.channel(), c.duration());
            if (s > bestScore) {
                bestScore = s;
                best = c;
            }
        }
        if (best == null) {
            throw new RuntimeException("no YouTube results for " + info.display());
        }
        return new Main.Song(info.display(), "https://www.youtube.com/watch?v=" + best.id());
    }

    private static List<Candidate> search(String query) throws Exception {
        Process p = new ProcessBuilder("yt-dlp", "--flat-playlist", "--no-warnings",
                "--print", "%(id)s" + SEP + "%(title)s" + SEP + "%(channel)s" + SEP + "%(duration)s",
                "ytsearch10:" + query)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        if (!p.waitFor(30, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new RuntimeException("yt-dlp timed out");
        }

        List<Candidate> list = new ArrayList<>();
        for (String line : out.split("\\R")) {
            String[] parts = line.split(Pattern.quote(SEP), -1);
            if (parts.length != 4) continue;
            String channel = parts[2].trim().equals("NA") ? "" : parts[2].trim();
            list.add(new Candidate(parts[0].trim(), parts[1].trim(), channel, parseSeconds(parts[3])));
        }
        return list;
    }

    private static double score(Candidate c, TrackInfo info, String userQuery) {
        double score = 0;

        // 1. Length: the strongest signal
        if (c.duration() <= 0 || info.durationSeconds() <= 0) {
            score -= 15;
        } else {
            int diff = Math.abs(c.duration() - info.durationSeconds());
            if (diff <= 3) score += 50;
            else if (diff <= 6) score += 40;
            else if (diff <= 10) score += 25;
            else if (diff <= 20) score += 5;
            else score -= 60;
        }

        String title = norm(c.title());
        String channel = norm(c.channel());
        String wantTitle = norm(cleanTitle(info.title()));
        String artist = norm(primaryArtist(info.artist()));

        // 2. Title words
        score += 25 * wordOverlap(wantTitle, title);

        // 3. Artist name
        if (!artist.isEmpty()) {
            if (channel.contains(artist)) score += 20;
            if (title.contains(artist)) score += 10;
        }

        // 4. Auto-generated "Artist - Topic" channels carry the album audio
        if (c.channel().endsWith(" - Topic")) score += 20;

        // 5. Official audio
        if (title.contains("official audio")) score += 10;

        // Penalties, unless those words belong to the real title or the person's own request
        String context = " " + norm(info.title()) + " " + norm(userQuery) + " ";
        for (String word : HARD_PENALTY) {
            if (containsWord(title, word) && !context.contains(" " + word + " ")) score -= 40;
        }
        for (String word : SOFT_PENALTY) {
            if (containsWord(title, word) && !context.contains(" " + word + " ")) score -= 10;
        }
        return score;
    }

    private static String norm(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    /** "Bohemian Rhapsody (Remastered 2011)" and "Song - Remastered" become the plain title. */
    private static String cleanTitle(String t) {
        return t.replaceAll("\\(.*?\\)|\\[.*?\\]", " ").replaceAll("\\s-\\s.*$", "").trim();
    }

    /** "Artist A & Artist B" or "Artist feat. X" becomes "Artist A". */
    private static String primaryArtist(String a) {
        return a.split("\\s*(,|&|\\bfeat\\b\\.?|\\bft\\b\\.?)\\s*", 2)[0].trim();
    }

    private static boolean containsWord(String text, String word) {
        return (" " + text + " ").contains(" " + word + " ");
    }

    private static double wordOverlap(String wanted, String text) {
        if (wanted.isEmpty()) return 0;
        List<String> have = List.of(text.split(" "));
        String[] words = wanted.split(" ");
        int hits = 0;
        for (String w : words) {
            if (have.contains(w)) hits++;
        }
        return (double) hits / words.length;
    }

    private static int parseSeconds(String s) {
        try {
            return (int) Math.round(Double.parseDouble(s.trim()));
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}