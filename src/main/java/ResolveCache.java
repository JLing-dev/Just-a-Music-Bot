import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Remembers which song a request resolved to, so repeats start faster. Saved to disk so restarts keep it. */
public class ResolveCache {

    private static final int MAX_ENTRIES = 500;
    private static final long MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000; // a week

    private record Entry(Main.Song song, long storedAt) {}

    private static final Map<String, Entry> CACHE = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
            return size() > MAX_ENTRIES;
        }
    };

    private static Path file = null; // set by load()

    public static String key(String input) {
        return input.trim().toLowerCase(Locale.ROOT);
    }

    /** Loads saved matches from DATA_DIR/cache.tsv (default: ./data/cache.tsv) and keeps saving there. */
    public static synchronized void load() {
        String dir = System.getenv().getOrDefault("DATA_DIR", "data");
        file = Path.of(dir, "cache.tsv");
        if (!Files.exists(file)) {
            System.out.println("No saved match cache yet (it will be created at " + file.toAbsolutePath() + ").");
            return;
        }
        long now = System.currentTimeMillis();
        int loaded = 0;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] parts = line.split("\t", -1);
                if (parts.length != 4) continue;
                long storedAt;
                try {
                    storedAt = Long.parseLong(parts[0]);
                } catch (NumberFormatException e) {
                    continue;
                }
                if (now - storedAt > MAX_AGE_MS) continue;
                CACHE.put(parts[1], new Entry(new Main.Song(parts[2], parts[3]), storedAt));
                loaded++;
            }
        } catch (IOException e) {
            System.err.println("Couldn't read the match cache: " + e.getMessage());
        }
        System.out.println("Loaded " + loaded + " saved matches.");
    }

    public static synchronized Main.Song get(String key) {
        Entry entry = CACHE.get(key);
        if (entry == null) return null;
        if (System.currentTimeMillis() - entry.storedAt() > MAX_AGE_MS) {
            CACHE.remove(key);
            save();
            return null;
        }
        return entry.song();
    }

    public static synchronized void put(String key, Main.Song song) {
        CACHE.put(key, new Entry(song, System.currentTimeMillis()));
        save();
    }

    public static synchronized void remove(String key) {
        if (CACHE.remove(key) != null) save();
    }

    private static void save() {
        if (file == null) return;
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Entry> e : CACHE.entrySet()) {
                Entry entry = e.getValue();
                sb.append(entry.storedAt()).append('\t')
                        .append(clean(e.getKey())).append('\t')
                        .append(clean(entry.song().title())).append('\t')
                        .append(clean(entry.song().pageUrl())).append('\n');
            }
            Path temp = file.resolveSibling("cache.tsv.tmp");
            Files.writeString(temp, sb.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("Couldn't save the match cache: " + e.getMessage());
        }
    }

    private static String clean(String s) {
        return s.replaceAll("[\\t\\r\\n]+", " ");
    }
}