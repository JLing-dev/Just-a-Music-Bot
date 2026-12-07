import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Remembers which song a request resolved to, so repeats start faster. Lives in memory only. */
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

    public static String key(String input) {
        return input.trim().toLowerCase(Locale.ROOT);
    }

    public static synchronized Main.Song get(String key) {
        Entry entry = CACHE.get(key);
        if (entry == null) return null;
        if (System.currentTimeMillis() - entry.storedAt() > MAX_AGE_MS) {
            CACHE.remove(key);
            return null;
        }
        return entry.song();
    }

    public static synchronized void put(String key, Main.Song song) {
        CACHE.put(key, new Entry(song, System.currentTimeMillis()));
    }

    public static synchronized void remove(String key) {
        CACHE.remove(key);
    }
}