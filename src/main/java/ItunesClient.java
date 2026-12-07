import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.List;

public class ItunesClient {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private static final Pattern TRACK_ID_PARAM = Pattern.compile("[?&]i=(\\d+)");
    private static final Pattern SONG_PATH_ID = Pattern.compile("/song/[^/]+/(\\d+)");

    /** Searches iTunes for a song and returns the top hit, if there is one. */
    public static Optional<TrackInfo> search(String query) throws Exception {
        String url = "https://itunes.apple.com/search?media=music&entity=song&limit=5&term="
                + URLEncoder.encode(query, StandardCharsets.UTF_8);
        return firstTrack(fetch(url));
    }

    /** Returns up to `limit` songs matching the query, best match first. */
    public static List<TrackInfo> searchAll(String query, int limit) throws Exception {
        String url = "https://itunes.apple.com/search?media=music&entity=song&limit=" + limit + "&term="
                + URLEncoder.encode(query, StandardCharsets.UTF_8);
        DataArray results = fetch(url).getArray("results");
        List<TrackInfo> list = new ArrayList<>();
        for (int i = 0; i < results.length(); i++) {
            DataObject r = results.getObject(i);
            if (!r.hasKey("trackName") || !r.hasKey("artistName")) continue;
            int seconds = (int) Math.round(r.getLong("trackTimeMillis", 0) / 1000.0);
            list.add(new TrackInfo(r.getString("trackName"), r.getString("artistName"), seconds));
        }
        return list;
    }

    /** Looks up the song behind an Apple Music link (it must be a link to one song). */
    public static Optional<TrackInfo> fromAppleMusicUrl(String link) throws Exception {
        String id = null;
        Matcher inParam = TRACK_ID_PARAM.matcher(link);
        if (inParam.find()) {
            id = inParam.group(1);
        } else {
            Matcher inPath = SONG_PATH_ID.matcher(link);
            if (inPath.find()) id = inPath.group(1);
        }
        if (id == null) return Optional.empty();
        return firstTrack(fetch("https://itunes.apple.com/lookup?id=" + id));
    }

    private static DataObject fetch(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", "MusicBot")
                .GET()
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new RuntimeException("iTunes returned HTTP " + response.statusCode());
        }
        return DataObject.fromJson(response.body());
    }

    private static Optional<TrackInfo> firstTrack(DataObject json) {
        DataArray results = json.getArray("results");
        for (int i = 0; i < results.length(); i++) {
            DataObject r = results.getObject(i);
            if (!r.hasKey("trackName") || !r.hasKey("artistName")) continue;
            int seconds = (int) Math.round(r.getLong("trackTimeMillis", 0) / 1000.0);
            return Optional.of(new TrackInfo(r.getString("trackName"), r.getString("artistName"), seconds));
        }
        return Optional.empty();
    }
}