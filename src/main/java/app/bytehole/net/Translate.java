package app.bytehole.net;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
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
import java.util.function.Supplier;
import org.jsoup.parser.Parser;

/**
 * Translates search titles and torrent-page details with Google Translate. The public endpoint needs no API key.
 * Magnets, hashes, file paths and pure numbers are left alone. A failed call keeps the original text.
 */
public final class Translate {
    /** Asks Google, or a stand-in during tests, to translate a batch of texts into {@code target}. */
    @FunctionalInterface
    interface Client {
        List<String> translate(List<String> texts, String target) throws IOException, InterruptedException;
    }

    static final String DEFAULT_TARGET = "en";
    private static final String ENDPOINT = "https://translate.googleapis.com/translate_a/t";
    static final int MAX_BATCH = 64, MAX_CHUNK = 1800, MAX_CACHE = 4000, MAX_BODY = 1 << 20;
    private static final Duration TIMEOUT = Duration.ofSeconds(12);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    private final Client client;
    private final Supplier<String> target;
    private final Map<String, String> cache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > MAX_CACHE; }
    };

    public Translate() { this(Translate::google, () -> DEFAULT_TARGET); }

    public Translate(Supplier<String> target) { this(Translate::google, target); }

    Translate(Client client) { this(client, () -> DEFAULT_TARGET); }

    Translate(Client client, Supplier<String> target) {
        this.client = client;
        this.target = target == null ? () -> DEFAULT_TARGET : target;
    }

    String target() {
        String value = target.get();
        return value == null || value.isBlank() ? DEFAULT_TARGET : value;
    }

    /** The text to show: a cached translation for the current language, otherwise the original. */
    public String shown(String text) {
        if (text == null || text.isEmpty() || skip(text)) return text == null ? "" : text;
        String language = target();
        if (alreadyIn(text, language)) return text;
        synchronized (cache) {
            String translated = cache.get(key(language, text));
            return translated == null ? text : translated;
        }
    }

    /** True when any of the texts still needs a translation into the current language. */
    public boolean pending(List<String> texts) {
        if (texts == null || texts.isEmpty()) return false;
        String language = target();
        synchronized (cache) {
            for (String text : texts) {
                if (needs(text, language) && !cache.containsKey(key(language, text))) return true;
            }
        }
        return false;
    }

    /** Translates the given texts and remembers the answers. Failures leave those texts unchanged. */
    public void translateNow(List<String> texts) {
        if (texts == null || texts.isEmpty()) return;
        String language = target();
        List<String> missing = new ArrayList<>();
        synchronized (cache) {
            for (String text : texts) {
                if (!needs(text, language)) continue;
                if (text.length() > MAX_CHUNK) {
                    for (String chunk : chunks(text)) {
                        if (needs(chunk, language) && !cache.containsKey(key(language, chunk)) && !missing.contains(chunk)) missing.add(chunk);
                    }
                    if (!cache.containsKey(key(language, text)) && !missing.contains(text)) missing.add(text);
                } else if (!cache.containsKey(key(language, text)) && !missing.contains(text)) {
                    missing.add(text);
                }
            }
        }
        List<String> batchable = new ArrayList<>();
        for (String text : missing) {
            if (text.length() > MAX_CHUNK) continue;
            batchable.add(text);
        }
        for (int from = 0; from < batchable.size(); from += MAX_BATCH) {
            List<String> batch = batchable.subList(from, Math.min(from + MAX_BATCH, batchable.size()));
            translateBatch(batch, language);
        }
        synchronized (cache) {
            for (String text : texts) {
                if (text == null || text.length() <= MAX_CHUNK || cache.containsKey(key(language, text))) continue;
                StringBuilder joined = new StringBuilder();
                boolean complete = true;
                for (String chunk : chunks(text)) {
                    String piece = cache.get(key(language, chunk));
                    if (piece == null) { complete = false; break; }
                    if (!joined.isEmpty()) joined.append('\n');
                    joined.append(piece);
                }
                if (complete && !joined.isEmpty()) cache.put(key(language, text), joined.toString());
            }
        }
    }

    /** Translates human-language fields of a torrent post. File names, authors and dates stay as they are. */
    public PostDetails.Details details(PostDetails.Details details) {
        if (details == null) return PostDetails.Details.empty("", "");
        List<String> texts = new ArrayList<>();
        texts.add(details.categoryPath());
        texts.add(details.summary());
        texts.add(details.note());
        for (String[] field : details.fields()) {
            if (field.length >= 1) texts.add(field[0]);
            if (field.length >= 2) texts.add(field[1]);
        }
        for (PostDetails.Spoiler spoiler : details.spoilers()) {
            texts.add(spoiler.title());
            texts.add(spoiler.body());
        }
        translateNow(texts);
        List<String[]> fields = new ArrayList<>();
        for (String[] field : details.fields()) {
            if (field.length >= 2) fields.add(new String[] {shown(field[0]), shown(field[1])});
        }
        List<PostDetails.Spoiler> spoilers = new ArrayList<>();
        for (PostDetails.Spoiler spoiler : details.spoilers()) {
            spoilers.add(new PostDetails.Spoiler(shown(spoiler.title()), shown(spoiler.body())));
        }
        return new PostDetails.Details(details.author(), details.posted(), shown(details.categoryPath()), fields,
                shown(details.summary()), spoilers, details.files(), details.sourceUrl(), shown(details.note()));
    }

    private void translateBatch(List<String> batch, String language) {
        try {
            List<String> translated = client.translate(batch, language);
            if (translated == null || translated.size() != batch.size()) return;
            synchronized (cache) {
                for (int i = 0; i < batch.size(); i++) {
                    String answer = translated.get(i);
                    if (answer != null && !answer.isBlank()) cache.put(key(language, batch.get(i)), answer);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            Log.info("Could not translate text: " + e.getMessage());
        }
    }

    private boolean needs(String text, String language) {
        return text != null && !text.isBlank() && !skip(text) && !alreadyIn(text, language);
    }

    /** Magnets, info hashes, file paths and pure numbers are identifiers, not language to translate. */
    static boolean skip(String text) {
        String value = text.strip();
        if (value.regionMatches(true, 0, "magnet:", 0, 7)) return true;
        if (value.matches("(?i)[a-f0-9]{40}") || value.matches("(?i)[a-z2-7]{32}")) return true;
        if (value.matches("(?i)[a-z]:[\\\\/].*") || value.startsWith("\\\\") || value.startsWith("/")) return true;
        if (value.contains("\\") && value.contains(".")) return true;
        if (value.matches("[\\d\\s.,:+\\-/%]+")) return true;
        return value.chars().noneMatch(Character::isLetter);
    }

    /** Skip a round trip when the text is already in the selected language. Russian still goes to English. */
    static boolean alreadyIn(String text, String language) {
        if (text == null || language == null) return false;
        boolean latin = true, cyrillic = false, letter = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isLetter(c)) continue;
            letter = true;
            Character.UnicodeScript script = Character.UnicodeScript.of(c);
            if (script == Character.UnicodeScript.CYRILLIC) { cyrillic = true; latin = false; }
            else if (script != Character.UnicodeScript.LATIN) latin = false;
        }
        if (!letter) return true;
        if ("en".equals(language) && latin && !cyrillic) return true;
        if ("ru".equals(language) && cyrillic && !latin) return true;
        return false;
    }

    static List<String> chunks(String text) {
        List<String> parts = new ArrayList<>();
        int from = 0;
        while (from < text.length()) {
            int to = Math.min(text.length(), from + MAX_CHUNK);
            if (to < text.length()) {
                int split = Math.max(text.lastIndexOf('\n', to), text.lastIndexOf(". ", to));
                if (split > from + MAX_CHUNK / 3) to = split + 1;
            }
            parts.add(text.substring(from, to).strip());
            from = to;
        }
        parts.removeIf(String::isBlank);
        return parts;
    }

    private static String key(String language, String text) { return language + "\n" + text; }

    static List<String> google(List<String> texts, String target) throws IOException, InterruptedException {
        StringBuilder form = new StringBuilder();
        for (String text : texts) {
            if (!form.isEmpty()) form.append('&');
            form.append("q=").append(Web.encode(text));
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(ENDPOINT + "?client=gtx&sl=auto&tl=" + Web.encode(target)))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                .header("User-Agent", "ByteHole")
                .POST(HttpRequest.BodyPublishers.ofString(form.toString(), StandardCharsets.UTF_8))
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
            if (!(parsed instanceof List<?> rows) || rows.size() != expected) throw new IOException("the answer made no sense");
            List<String> titles = new ArrayList<>(rows.size());
            for (Object row : rows) {
                Object text = row instanceof List<?> cells && !cells.isEmpty() ? cells.getFirst() : row;
                titles.add(text == null ? "" : Parser.unescapeEntities(text.toString(), false));
            }
            return titles;
        } catch (IllegalArgumentException e) {
            throw new IOException("the answer made no sense", e);
        }
    }
}
