package app.bytehole.engine;

import app.bytehole.core.Log;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** Public trackers added to public torrents: a bundled list, refreshed weekly from the ngosang/trackerslist project. */
public final class Trackers {
    private static final URI SOURCE =
            URI.create("https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_best.txt");
    private static final Duration MAX_AGE = Duration.ofDays(7);
    private static final int MAX_TRACKERS = 40;

    private final Path cache;
    private volatile List<String> urls;

    public Trackers(Path cache) {
        this.cache = cache;
        this.urls = load();
    }

    public List<String> urls() { return urls; }

    /** Blocking; call off the engine thread. */
    public void refresh() {
        try {
            if (Files.exists(cache) && Files.getLastModifiedTime(cache).toInstant().isAfter(Instant.now().minus(MAX_AGE))) return;
            try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()) {
                HttpResponse<String> reply = client.send(
                        HttpRequest.newBuilder(SOURCE).timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.ofString());
                List<String> fresh = parse(reply.body());
                if (reply.statusCode() != 200 || fresh.isEmpty()) return;
                Files.writeString(cache, String.join("\n", fresh));
                urls = fresh;
                Log.info("Refreshed tracker list: " + fresh.size());
            }
        } catch (IOException e) {
            Log.info("Tracker list not refreshed, using the saved one: " + e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static List<String> parse(String text) {
        return text.lines().map(String::trim)
                .filter(line -> line.startsWith("udp://") || line.startsWith("http://") || line.startsWith("https://"))
                .distinct().limit(MAX_TRACKERS).toList();
    }

    private List<String> load() {
        try {
            if (Files.exists(cache)) {
                List<String> saved = parse(Files.readString(cache));
                if (!saved.isEmpty()) return saved;
            }
            try (InputStream in = Trackers.class.getResourceAsStream("/trackers.txt")) {
                return in == null ? List.of() : parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            Log.error("Could not read tracker list", e);
            return List.of();
        }
    }
}
