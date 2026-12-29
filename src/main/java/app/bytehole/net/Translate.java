package app.bytehole.net;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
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

        /** The same, told which language the texts are in. "auto" leaves that to the service. */
        default List<String> translate(List<String> texts, String target, String from) throws IOException, InterruptedException { return translate(texts, target); }
    }

    static final String DEFAULT_TARGET = "en";
    private static final String ENDPOINT = "https://translate.googleapis.com/translate_a/t";
    static final int MAX_BATCH = 64, MAX_CHUNK = 1800, MAX_CACHE = 12000, MAX_REQUEST = 4500, MAX_MISSES = 9, MAX_BODY = 1 << 20;
    private static final Duration TIMEOUT = Duration.ofSeconds(12);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    private final Client client;
    private final Supplier<String> target;
    private final Map<String, String> cache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > MAX_CACHE; }
    };

    private static final long REST = 30_000;

    /** Google's free endpoint. */
    private static final Client GOOGLE = new Client() {
        @Override public List<String> translate(List<String> texts, String target) throws IOException, InterruptedException { return google(texts, target, "auto"); }
        @Override public List<String> translate(List<String> texts, String target, String from) throws IOException, InterruptedException { return google(texts, target, from); }
    };

    /** After the service kept failing, titles wait until this time before they are asked for again. */
    private volatile long restUntil;

    public Translate() { this(GOOGLE, () -> DEFAULT_TARGET); }

    public Translate(Supplier<String> target) { this(GOOGLE, target); }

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
        return System.currentTimeMillis() >= restUntil && missing(texts);
    }

    private boolean missing(List<String> texts) {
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
        AtomicInteger misses = new AtomicInteger();
        translateAll(batchable, language, "auto", misses);
        translateLeftovers(batchable, language, misses);
        restUntil = misses.get() >= MAX_MISSES ? System.currentTimeMillis() + REST : 0;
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

    /** Translates everything people read in a torrent post. The author stays as it is, and a file keeps its own name beside the translated one. */
    public PostDetails.Details details(PostDetails.Details details) {
        if (details == null) return PostDetails.Details.empty("", "");
        List<String> texts = new ArrayList<>();
        texts.add(details.categoryPath());
        texts.add(details.summary());
        texts.add(details.note());
        texts.add(details.posted());
        for (PostDetails.FileEntry file : details.files()) texts.add(file.name());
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
        List<PostDetails.FileEntry> files = new ArrayList<>();
        for (PostDetails.FileEntry file : details.files()) {
            String name = shown(file.name());
            files.add(new PostDetails.FileEntry(name, file.size(), name.equals(file.name()) ? "" : file.name()));
        }
        return new PostDetails.Details(details.author(), shown(details.posted()), shown(details.categoryPath()), fields,
                shown(details.summary()), spoilers, files, details.sourceUrl(), shown(details.note()), details.images(), missing(texts));
    }

    /**
     * Translates one batch. A batch that fails is tried again and then halved, so one text the service chokes on no longer
     * takes its neighbours with it. {@code misses} counts failures in a row; past the limit the service is taken to be down.
     */
    private void translateBatch(List<String> batch, String language, String from, AtomicInteger misses, boolean whole) {
        if (batch.isEmpty()) return;
        for (int attempt = 0; attempt < (whole ? 2 : 1); attempt++) {
            if (misses.get() >= MAX_MISSES || Thread.currentThread().isInterrupted()) return;
            try {
                List<String> translated = client.translate(batch, language, from);
                if (translated != null && translated.size() == batch.size()) {
                    synchronized (cache) {
                        for (int i = 0; i < batch.size(); i++) {
                            String answer = translated.get(i);
                            if (answer != null && !answer.isBlank()) cache.put(key(language, batch.get(i)), answer);
                        }
                    }
                    misses.set(0);
                    return;
                }
                misses.incrementAndGet();
                break;     // asking the same again would give the same
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException | RuntimeException e) {
                misses.addAndGet(e instanceof HttpTimeoutException ? 3 : 1);
                Log.info("Could not translate text: " + e.getMessage());
            }
        }
        if (batch.size() == 1) return;
        translateBatch(batch.subList(0, batch.size() / 2), language, from, misses, false);
        translateBatch(batch.subList(batch.size() / 2, batch.size()), language, from, misses, false);
    }

    /** Batches small enough for one request, by count and by length. */
    private void translateAll(List<String> texts, String language, String from, AtomicInteger misses) {
        List<String> batch = new ArrayList<>();
        int length = 0;
        for (String text : texts) {
            if (!batch.isEmpty() && (batch.size() >= MAX_BATCH || length + text.length() > MAX_REQUEST)) {
                translateBatch(batch, language, from, misses, true);
                batch = new ArrayList<>();
                length = 0;
            }
            batch.add(text);
            length += text.length();
        }
        translateBatch(batch, language, from, misses, true);
    }

    /**
     * A post that mixes languages is judged by its first words, so a Russian text that opens with product names can come
     * back as it was. Its leftover lines are asked for again one by one, naming the language.
     */
    private void translateLeftovers(List<String> texts, String language, AtomicInteger misses) {
        Map<String, List<String>> lines = new LinkedHashMap<>();
        Map<String, String> partly = new LinkedHashMap<>();
        synchronized (cache) {
            for (String text : texts) {
                String answer = cache.get(key(language, text));
                boolean plain = text.equals(answer) && text.chars().noneMatch(c -> c < 128 && Character.isLetter(c));
                if (answer != null && !plain && foreignScript(answer, language) != null) partly.put(text, answer);
            }
        }
        for (String answer : partly.values()) {
            for (String line : answer.split("\n")) {
                String from = foreignScript(line, language);
                if (from != null) lines.computeIfAbsent(from, x -> new ArrayList<>()).add(line.strip());
            }
        }
        lines.forEach((from, all) -> translateAll(all.stream().distinct().toList(), language, from, misses));
        synchronized (cache) {
            partly.forEach((text, answer) -> {
                List<String> done = new ArrayList<>();
                for (String line : answer.split("\n", -1)) {
                    done.add(foreignScript(line, language) == null ? line : cache.getOrDefault(key(language, line.strip()), line));
                }
                cache.put(key(language, text), String.join("\n", done));
            });
        }
    }

    /** The language to name for text still largely in a script the target language does not use, or null when it reads fine. */
    static String foreignScript(String text, String language) {
        int letters = 0, cyrillic = 0, ukrainian = 0, han = 0, kana = 0, hangul = 0, arabic = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isLetter(c)) continue;
            letters++;
            switch (Character.UnicodeScript.of(c)) {
                case CYRILLIC -> { cyrillic++; if ("іїєґІЇЄҐ".indexOf(c) >= 0) ukrainian++; }
                case HAN -> han++;
                case HIRAGANA, KATAKANA -> kana++;
                case HANGUL -> hangul++;
                case ARABIC -> arabic++;
                default -> { }
            }
        }
        if (letters == 0) return null;
        String most = cyrillic * 4 > letters ? ukrainian > 0 ? "uk" : "ru" : kana * 6 > letters ? "ja" : hangul * 4 > letters ? "ko"
                : arabic * 4 > letters ? "ar" : han * 4 > letters ? "zh-CN" : null;
        if (most == null || most.equals(language) || most.equals("uk") && language.equals("ru") || most.equals("zh-CN") && language.equals("ja")) return null;
        return most;
    }

    private boolean needs(String text, String language) {
        return text != null && !text.isBlank() && !skip(text) && !alreadyIn(text, language);
    }

    /** Magnets, info hashes, file paths and pure numbers are identifiers, not language to translate. */
    static boolean skip(String text) {
        String value = text.strip();
        if (value.regionMatches(true, 0, "magnet:", 0, 7)) return true;
        if (value.matches("(?i)[a-f0-9]{40}") || value.matches("(?i)[a-z2-7]{32}")) return true;
        if (value.matches("(?i)[a-z]:[\\\\/].*") || value.startsWith("\\\\")) return true;
        // A slash or backslash inside a sentence does not make it a path.
        if ((value.startsWith("/") || value.contains("\\") && value.contains(".")) && !value.contains(" ")) return true;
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
        if ("en".equals(language) && latin && !cyrillic) return !otherLatin(text);
        if ("ru".equals(language) && cyrillic && !latin) return true;
        return false;
    }

    private static final Set<String> ENGLISH = Set.of("the", "and", "of", "to", "is", "in", "for", "with", "this", "that", "are", "on", "from", "by", "it", "you", "or", "as", "at", "be");
    /** Everyday words of Spanish, French, German, Portuguese, Italian, Dutch and Polish that English does not have. */
    private static final Set<String> OTHER_LATIN = Set.of("el", "los", "las", "del", "que", "una", "para", "por", "con", "es", "y", "está", "le", "les", "des", "du", "et", "est", "une", "pour",
            "dans", "avec", "sur", "der", "das", "und", "ist", "mit", "von", "für", "ein", "eine", "nicht", "auf", "o", "os", "um", "uma", "não", "com", "em", "il", "di", "della", "che", "gli", "per",
            "sono", "nel", "het", "een", "van", "niet", "voor", "jest", "się", "nie", "dla", "oraz", "z", "w", "la", "de", "en");

    /** Whether text in Latin letters reads as another language than English. Short names such as "La La Land" stay as they are. */
    static boolean otherLatin(String text) {
        int english = 0, other = 0, all = 0;
        for (String word : text.toLowerCase(Locale.ROOT).split("[^\\p{L}]+")) {
            if (word.isEmpty()) continue;
            all++;
            if (ENGLISH.contains(word)) english++;
            if (OTHER_LATIN.contains(word)) other++;
        }
        return all >= 5 && other >= 2 && other > english * 2 && other * 8 >= all;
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

    static List<String> google(List<String> texts, String target) throws IOException, InterruptedException { return google(texts, target, "auto"); }

    private static List<String> google(List<String> texts, String target, String from) throws IOException, InterruptedException {
        StringBuilder form = new StringBuilder();
        for (String text : texts) {
            if (!form.isEmpty()) form.append('&');
            form.append("q=").append(Web.encode(text));
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(ENDPOINT + "?client=gtx&sl=" + Web.encode(from) + "&tl=" + Web.encode(target)))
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
