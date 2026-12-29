package app.bytehole.net;

import app.bytehole.core.Config;
import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.core.Settings;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jsoup.parser.Parser;

/**
 * Translates search-result titles with Google Cloud Translation. The official API needs the user's own key; without
 * one, titles stay as the source wrote them. Magnets, hashes and file paths are left alone. A failed call keeps the
 * original title and never holds up a search.
 */
public final class Translate {
    /** Asks Google, or a stand-in during tests, to translate a batch of titles into {@code target}. */
    @FunctionalInterface
    interface Client {
        List<String> translate(List<String> texts, String target, String apiKey) throws IOException, InterruptedException;
    }

    static final String TARGET = "en";
    private static final String ENDPOINT = "https://translation.googleapis.com/language/translate/v2";
    private static final int MAX_BATCH = 64, MAX_TITLE = 500, MAX_CACHE = 2000, MAX_BODY = 1 << 20;
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    private final Config config;
    private final Client client;
    private final Map<String, String> cache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > MAX_CACHE; }
    };

    public Translate(Config config) { this(config, Translate::google); }

    Translate(Config config, Client client) {
        this.config = config;
        this.client = client;
    }

    /** The title to show: a cached English translation when there is one, otherwise the original. */
    public String shown(String title) {
        if (title == null || title.isEmpty() || skip(title) || key().isEmpty()) return title == null ? "" : title;
        synchronized (cache) {
            String translated = cache.get(title);
            return translated == null ? title : translated;
        }
    }

    /** Translates the given titles and remembers the answers. Failures leave those titles unchanged. */
    void translateNow(List<String> titles) {
        String apiKey = key();
        if (apiKey.isEmpty() || titles == null || titles.isEmpty()) return;
        List<String> missing = new ArrayList<>();
        synchronized (cache) {
            for (String title : titles) {
                if (title == null || title.isBlank() || skip(title) || title.length() > MAX_TITLE) continue;
                if (!cache.containsKey(title) && !missing.contains(title)) missing.add(title);
            }
        }
        for (int from = 0; from < missing.size(); from += MAX_BATCH) {
            List<String> batch = missing.subList(from, Math.min(from + MAX_BATCH, missing.size()));
            try {
                List<String> translated = client.translate(batch, TARGET, apiKey);
                if (translated == null || translated.size() != batch.size()) continue;
                synchronized (cache) {
                    for (int i = 0; i < batch.size(); i++) {
                        String english = translated.get(i);
                        if (english != null && !english.isBlank()) cache.put(batch.get(i), english);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException | RuntimeException e) {
                Log.info("Could not translate search titles: " + e.getMessage());
            }
        }
    }

    private String key() { return Settings.get(config, "translateKey").strip(); }

    /** Magnets, info hashes and file paths are identifiers, not titles to translate. */
    static boolean skip(String title) {
        String text = title.strip();
        if (text.regionMatches(true, 0, "magnet:", 0, 7)) return true;
        if (text.matches("(?i)[a-f0-9]{40}") || text.matches("(?i)[a-z2-7]{32}")) return true;
        if (text.matches("(?i)[a-z]:[\\\\/].*") || text.startsWith("\\\\") || text.startsWith("/")) return true;
        return text.contains("\\") && text.contains(".");
    }

    static List<String> google(List<String> texts, String target, String apiKey) throws IOException, InterruptedException {
        Json body = new Json().object().put("target", target).put("format", "text").key("q").array();
        for (String text : texts) body.value(text);
        String json = body.endArray().endObject().toString();
        HttpRequest request = HttpRequest.newBuilder(URI.create(ENDPOINT)).timeout(TIMEOUT)
                .header("Content-Type", "application/json; charset=utf-8")
                .header("X-goog-api-key", apiKey)
                .header("User-Agent", "ByteHole")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        HttpResponse<InputStream> reply = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = reply.body()) {
            byte[] bytes = in.readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) throw new IOException("the answer is too large");
            String answer = new String(bytes, StandardCharsets.UTF_8);
            if (reply.statusCode() != 200) throw new IOException("Google Translate answered with error " + reply.statusCode());
            return read(answer, texts.size());
        }
    }

    static List<String> read(String json, int expected) throws IOException {
        try {
            Object parsed = Json.parse(json);
            if (!(parsed instanceof Map<?, ?> root) || !(root.get("data") instanceof Map<?, ?> data)) throw new IOException("the answer made no sense");
            List<Map<String, Object>> rows = Json.objects(data.get("translations"));
            if (rows.size() != expected) throw new IOException("the answer made no sense");
            List<String> titles = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) {
                Object text = row.get("translatedText");
                titles.add(text == null ? "" : Parser.unescapeEntities(text.toString(), false));
            }
            return titles;
        } catch (IllegalArgumentException e) {
            throw new IOException("the answer made no sense", e);
        }
    }
}
