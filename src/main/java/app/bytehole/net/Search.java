package app.bytehole.net;

import app.bytehole.core.Config;
import app.bytehole.core.Json;
import app.bytehole.core.Log;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Searches the built-in free catalogs and any Prowlarr, Jackett or Torznab source the user has added, all at once. */
public final class Search {
    /** The first four are built in. The user adds the others. */
    public enum Kind {
        ARCHIVE, FOSS, ACADEMIC, FILMS, PROWLARR, JACKETT, TORZNAB;

        boolean builtIn() { return compareTo(PROWLARR) < 0; }
    }

    /** What a result is, as far as its source or title tells. */
    public enum Type { VIDEO, AUDIO, BOOK, SOFTWARE, SYSTEM, DATA, OTHER }

    public record Source(Kind kind, String name, String url, String key) {}

    /**
     * {@code link} is a magnet link or the address of a torrent file. Negative seeds, peers or popularity mean the source
     * does not say, and so do year 0 and an empty license. Popularity counts downloads.
     */
    public record Result(String title, long size, int seeds, int peers, String source, String link, Type type, int year, long popularity, String license) {}

    /**
     * One search as it stands. {@code id} grows with every new search. {@code results} are best first and change order as
     * sources answer; a result's place in {@code arrivals} never changes. {@code waiting} names the sources still searching.
     */
    public record Status(int id, String query, boolean running, List<Result> results, List<String> problems, List<Result> arrivals, List<String> waiting) {}

    public static final List<Source> BUILT_IN = List.of(
            new Source(Kind.ARCHIVE, "Internet Archive", "https://archive.org", ""),
            new Source(Kind.FOSS, "FOSS Torrents", "https://fosstorrents.com/feed/torrents.xml", ""),
            new Source(Kind.ACADEMIC, "Academic Torrents", "https://academictorrents.com/database.xml", ""),
            new Source(Kind.FILMS, "Blender open films", "https://webtorrent.io/free-torrents", ""));
    private static final String STORE = "searchSources", OFF = "searchOff";
    private static final int MAX_RESULTS = 200, ENOUGH = 20;
    private static final Duration PATIENCE = Duration.ofSeconds(45), SHORT_PATIENCE = Duration.ofSeconds(25);

    private final Config config;
    private final Catalog foss, academic;
    private volatile Status status = new Status(0, "", false, List.of(), List.of(), List.of(), List.of());

    public Search(Config config) {
        this.config = config;
        foss = new Catalog(BUILT_IN.get(1).name(), BUILT_IN.get(1).url(), config.beside("catalog-foss.txt"));
        academic = new Catalog(BUILT_IN.get(2).name(), BUILT_IN.get(2).url(), config.beside("catalog-academic.txt"));
    }

    public Status status() { return status; }

    // ---- Sources ----

    /** The sources the user added, without the built-in ones. */
    public synchronized List<Source> sources() {
        List<Source> sources = new ArrayList<>();
        try {
            for (Map<String, Object> o : Json.objects(Json.parse(config.text(STORE, "[]")))) {
                sources.add(new Source(Kind.valueOf(String.valueOf(o.get("kind"))), String.valueOf(o.get("name")),
                        String.valueOf(o.get("url")), String.valueOf(o.get("key"))));
            }
        } catch (IllegalArgumentException e) {
            Log.error("Search sources are unreadable", e);
        }
        return sources;
    }

    /** Tries the source, then keeps it. Returns what went wrong, or null. */
    public String add(String kind, String url, String key) {
        try {
            Kind type = Kind.valueOf(kind.toUpperCase());
            if (type.builtIn()) return "That one is already included.";
            String address = url.strip().replaceAll("/+$", "");
            Source source = new Source(type, type == Kind.TORZNAB ? java.net.URI.create(address).getHost()
                    : type.name().charAt(0) + type.name().substring(1).toLowerCase(), address, key.strip());
            ask(source, "ubuntu");
            synchronized (this) {
                List<Source> all = sources();
                all.removeIf(s -> s.url().equals(address));
                all.add(source);
                store(all);
            }
            return null;
        } catch (IOException | IllegalArgumentException e) {
            Log.info("Search source refused: " + e);
            return "That source could not be added: " + reason(e) + ".";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Stopped.";
        }
    }

    public synchronized void remove(int index) {
        List<Source> all = sources();
        if (index < 0 || index >= all.size()) return;
        all.remove(index);
        store(all);
    }

    /** Whether a built-in catalog is searched. */
    public boolean on(Kind kind) { return !List.of(config.text(OFF, "").split(",")).contains(kind.name()); }

    public synchronized void turn(Kind kind, boolean on) {
        config.set(OFF, BUILT_IN.stream().map(Source::kind).filter(k -> k == kind ? !on : !on(k)).map(Kind::name).collect(Collectors.joining(",")));
    }

    private List<Source> searched() {
        List<Source> all = new ArrayList<>(BUILT_IN.stream().filter(s -> on(s.kind())).toList());
        all.addAll(sources());
        return all;
    }

    private void store(List<Source> all) {
        Json j = new Json().array();
        for (Source s : all) j.object().put("kind", s.kind().name()).put("name", s.name()).put("url", s.url()).put("key", s.key()).endObject();
        config.set(STORE, j.endArray().toString());
    }

    // ---- Searching ----

    private record Answer(List<Result> found, String problem) {}

    /** Starts a search. Results appear in {@link #status()} as each source answers. */
    public synchronized void start(String query) {
        String text = query.strip();
        List<Source> all = searched();
        int id = status.id() + 1;
        status = new Status(id, text, !all.isEmpty(), List.of(), all.isEmpty() ? List.of("Every place to search is turned off.") : List.of(),
                List.of(), all.stream().map(Source::name).toList());
        for (Source source : all) {
            Thread.ofVirtual().name("search").start(() -> merge(id, source, answer(source, text, PATIENCE)));
        }
    }

    /** Searches everywhere and waits for the answers, best first, leaving {@link #status()} alone. Slow sources are left out. */
    public List<Result> find(String query) throws InterruptedException {
        String text = query.strip();
        List<Result> found = Collections.synchronizedList(new ArrayList<>());
        List<Thread> asking = searched().stream().map(source -> Thread.ofVirtual().name("search").start(() -> found.addAll(answer(source, text, SHORT_PATIENCE).found()))).toList();
        for (Thread thread : asking) thread.join();
        return best(text, found);
    }

    /** What the source found, or why it did not. A source out of time carries on, so a catalog's first fetch is not wasted. */
    private Answer answer(Source source, String query, Duration patience) {
        CompletableFuture<Answer> answer = new CompletableFuture<>();
        Thread.ofVirtual().name("search-ask").start(() -> {
            try {
                answer.complete(new Answer(ask(source, query), null));
            } catch (IOException | RuntimeException e) {
                Log.info("Search at " + source.name() + " failed: " + e);
                answer.complete(new Answer(List.of(), source.name() + " did not work: " + reason(e) + "."));
            } catch (InterruptedException e) {
                answer.complete(new Answer(List.of(), null));
            }
        });
        return answer.completeOnTimeout(new Answer(List.of(), source.name() + " is taking too long. Try again in a minute."),
                patience.toMillis(), TimeUnit.MILLISECONDS).join();
    }

    private static List<Result> best(String query, List<Result> found) {
        List<Result> ranked = Ranking.rank(query, found);
        return ranked.subList(0, Math.min(MAX_RESULTS, ranked.size()));
    }

    private synchronized void merge(int id, Source source, Answer answer) {
        if (status.id() != id) return;     // a newer search has started
        List<Result> arrivals = new ArrayList<>(status.arrivals());
        arrivals.addAll(answer.found());
        List<String> problems = new ArrayList<>(status.problems()), waiting = new ArrayList<>(status.waiting());
        if (answer.problem() != null) problems.add(answer.problem());
        waiting.remove(source.name());
        status = new Status(id, status.query(), !waiting.isEmpty(), best(status.query(), arrivals), problems, List.copyOf(arrivals), List.copyOf(waiting));
    }

    private static String reason(Exception e) {
        if (e instanceof java.net.ConnectException || e instanceof java.net.http.HttpConnectTimeoutException) return "nothing answered at that address";
        return e.getMessage() == null ? "it did not answer" : e.getMessage();
    }

    private List<Result> ask(Source source, String query) throws IOException, InterruptedException {
        return switch (source.kind()) {
            case ARCHIVE -> {
                List<Result> found = archive(Web.get(archiveAddress(query, true)).text());
                if (found.size() >= ENOUGH) yield found;
                List<Result> wider = new ArrayList<>(found);
                wider.addAll(archive(Web.get(archiveAddress(query, false)).text()));
                yield wider;
            }
            case FOSS -> foss.search(query);
            case ACADEMIC -> academic.search(query);
            case FILMS -> films(query);
            case PROWLARR -> prowlarr(Web.get(source.url() + "/api/v1/search?type=search&limit=100&query=" + Web.encode(query), "X-Api-Key", source.key()).text());
            case JACKETT, TORZNAB -> {
                String base = source.kind() == Kind.JACKETT && !source.url().contains("/api/")
                        ? source.url() + "/api/v2.0/indexers/all/results/torznab/api" : source.url();
                String address = base + (base.contains("?") ? "&" : "?") + "t=search&apikey=" + Web.encode(source.key()) + "&q=" + Web.encode(query);
                yield Rss.parse(Web.get(address).body()).stream()
                        .map(i -> new Result(i.title(), i.size(), i.seeds(), i.peers(), source.name(), i.link(), guess(i.title()), 0, -1, "")).toList();
            }
        };
    }

    /** Blender's Creative Commons films, which the WebTorrent project shares from its own server. */
    static List<Result> films(String query) {
        List<String> wanted = Ranking.words(query);
        List<Result> found = new ArrayList<>();
        for (String[] film : new String[][] {{"Big Buck Bunny", "2008", "big-buck-bunny"}, {"Sintel", "2010", "sintel"},
                {"Tears of Steel", "2012", "tears-of-steel"}, {"Cosmos Laundromat", "2015", "cosmos-laundromat"}}) {
            String words = String.join(" ", Ranking.words(film[0] + " " + film[1] + " blender open free film films movie movies creative commons"));
            if (wanted.isEmpty() || !wanted.stream().allMatch(words::contains)) continue;
            found.add(new Result(film[0], -1, -1, -1, "Blender open films", "https://webtorrent.io/torrents/" + film[2] + ".torrent",
                    Type.VIDEO, Integer.parseInt(film[1]), -1, "Creative Commons"));
        }
        return found;
    }

    static String archiveAddress(String query, boolean titleOnly) {
        // The Archive's search has its own syntax; only plain words are passed on, in lower case so that none is an operator.
        String words = "(" + query.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}' ]", " ").strip().replaceAll("\\s+", " AND ") + ")";
        StringBuilder address = new StringBuilder("https://archive.org/advancedsearch.php?q=")
                .append(Web.encode((titleOnly ? "title:" : "") + words + " AND format:\"Archive BitTorrent\" AND NOT access-restricted-item:true"));
        for (String field : new String[] {"identifier", "title", "item_size", "mediatype", "year", "downloads", "licenseurl"}) address.append("&fl%5B%5D=").append(field);
        return address.append("&sort%5B%5D=downloads+desc&rows=80&output=json").toString();
    }

    static List<Result> archive(String json) throws IOException {
        if (!(parse(json) instanceof Map<?, ?> root && root.get("response") instanceof Map<?, ?> response)) throw new IOException("the answer made no sense");
        List<Result> results = new ArrayList<>();
        for (Map<String, Object> doc : Json.objects(response.get("docs"))) {
            String id = String.valueOf(doc.get("identifier"));
            Object title = doc.get("title") instanceof List<?> many && !many.isEmpty() ? many.getFirst() : doc.get("title");
            Type type = switch (String.valueOf(doc.get("mediatype"))) {
                case "movies" -> Type.VIDEO;
                case "audio", "etree" -> Type.AUDIO;
                case "texts" -> Type.BOOK;
                case "software" -> Type.SOFTWARE;
                case "data" -> Type.DATA;
                default -> Type.OTHER;
            };
            String license = String.valueOf(doc.get("licenseurl"));
            license = license.contains("publicdomain") ? "Public domain" : license.contains("creativecommons.org") ? "Creative Commons" : "";
            results.add(new Result(title == null ? id : title.toString(), number(doc.get("item_size")), -1, -1, BUILT_IN.getFirst().name(),
                    "https://archive.org/download/" + id + "/" + id + "_archive.torrent", type, (int) Math.max(0, number(doc.get("year"))), number(doc.get("downloads")), license));
        }
        return results;
    }

    static List<Result> prowlarr(String json) throws IOException {
        List<Result> results = new ArrayList<>();
        for (Map<String, Object> o : Json.objects(parse(json))) {
            if ("usenet".equals(o.get("protocol"))) continue;
            Object link = o.get("magnetUrl") != null ? o.get("magnetUrl") : o.get("downloadUrl");
            if (link == null || o.get("title") == null) continue;
            results.add(new Result(o.get("title").toString(), number(o.get("size")), (int) number(o.get("seeders")), (int) number(o.get("leechers")),
                    o.get("indexer") == null ? "Prowlarr" : o.get("indexer").toString(), link.toString(), guess(o.get("title").toString()), 0, -1, ""));
        }
        return results;
    }

    /** The kind of thing a title from the user's own sources describes. */
    static Type guess(String title) {
        String t = " " + String.join(" ", Ranking.words(title)) + " ";
        if (t.matches(".* (\\d{3,4}p|x26[45]|h26[45]|hevc|bluray|webrip|dvdrip|s\\d\\de\\d\\d|mkv|mp4) .*")) return Type.VIDEO;
        if (t.matches(".* (flac|mp3|aac|ogg|audiobook) .*")) return Type.AUDIO;
        if (t.matches(".* (epub|pdf|mobi|azw3|cbz) .*")) return Type.BOOK;
        if (t.matches(".* (iso|linux|ubuntu|debian|fedora) .*")) return Type.SYSTEM;
        return Type.OTHER;
    }

    private static Object parse(String json) throws IOException {
        try {
            return Json.parse(json);
        } catch (IllegalArgumentException e) {
            throw new IOException("the answer made no sense", e);
        }
    }

    static long number(Object value) {
        if (value instanceof Double d) return d.longValue();
        try {
            return value == null ? -1 : Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
