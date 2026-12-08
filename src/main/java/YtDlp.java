import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Runs yt-dlp and turns its error messages into something people can read. */
public class YtDlp {

    /** Runs yt-dlp and returns what it printed. Throws a readable error if it printed nothing. */
    public static String run(List<String> command, long timeoutSeconds) throws Exception {
        Process p = new ProcessBuilder(command).start();
        CompletableFuture<String> stderr = CompletableFuture.supplyAsync(() -> {
            try {
                return new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            } catch (Exception e) {
                return "";
            }
        });
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new RuntimeException("yt-dlp timed out");
        }
        String errors = stderr.get(3, TimeUnit.SECONDS);
        if (!errors.isBlank()) {
            System.err.println(errors.strip());
        }
        if (out.isBlank()) {
            String reason = explain(errors);
            throw new RuntimeException(reason != null ? reason : "yt-dlp found nothing");
        }
        return out;
    }

    /** A short, friendly reason based on yt-dlp's error output, or null if it isn't recognized. */
    public static String explain(String stderr) {
        String s = stderr.toLowerCase(Locale.ROOT);
        if (s.contains("not a bot") || s.contains("sign in to confirm you")) {
            return "YouTube is blocking the bot right now (bot check). Try again later.";
        }
        if (s.contains("http error 429") || s.contains("too many requests")) {
            return "YouTube is rate-limiting the bot. Try again in a few minutes.";
        }
        if (s.contains("http error 403")) {
            return "YouTube refused the download (HTTP 403). Try again later.";
        }
        if (s.contains("confirm your age") || s.contains("age-restricted") || s.contains("age restricted")) {
            return "that video is age-restricted.";
        }
        if (s.contains("private video")) {
            return "that video is private.";
        }
        if (s.contains("members-only") || s.contains("join this channel")) {
            return "that video is for channel members only.";
        }
        if (s.contains("not available in your country") || s.contains("blocked it in your country")
                || s.contains("blocked in your country")) {
            return "that video is blocked in the bot's country.";
        }
        if (s.contains("video unavailable") || s.contains("is not available") || s.contains("has been removed")
                || s.contains("no longer available")) {
            return "that video isn't available (removed or private).";
        }
        if (s.contains("name resolution") || s.contains("network is unreachable") || s.contains("timed out")) {
            return "the bot couldn't reach YouTube (network problem).";
        }
        return null;
    }
}