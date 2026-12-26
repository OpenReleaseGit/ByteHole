package app.bytehole.net;

import app.bytehole.core.Config;
import app.bytehole.core.Json;
import app.bytehole.core.Log;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Searches the Internet Archive and any Prowlarr, Jackett or Torznab source the user has added, all at once. */
public final class Search {
    public enum Kind { ARCHIVE, PROWLARR, JACKETT, TORZNAB }

    public record Source(Kind kind, String name, String url, String key) {}

    /** {@code link} is a magnet link or the address of a torrent file. Negative seeds mean the source does not say. */
    public record Result(String title, long size, int seeds, int peers, String source, String link) {}

    /** One search as it stands. {@code id} grows with every new search. */
    public record Status(int id, String query, boolean running, List<Result> results, List<String> problems) {}

    private static final Source ARCHIVE = new Source(Kind.ARCHIVE, "Internet Archive", "https://archive.org", "");
    private static final String STORE = "searchSources";
    private static final int MAX_RESULTS = 200;

    private final Config config;
    private volatile Status status = new Status(0, "", false, List.of(), List.of());

    public Search(Config config) { this.config = config; }

    public Status status() { return status; }

    // ---- Sources ----

    /** The sources the user added. The Internet Archive is always searched as well. */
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
            if (type == Kind.ARCHIVE) return "The Internet Archive is already included.";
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

    private void store(List<Source> all) {
        Json j = new Json().array();
        for (Source s : all) j.object().put("kind", s.kind().name()).put("name", s.name()).put("url", s.url()).put("key", s.key()).endObject();
        config.set(STORE, j.endArray().toString());
    }

    // ---- Searching ----

    /** Starts a search. Results appear in {@link #status()} as each source answers. */
    public synchronized void start(String query) {
        String text = query.strip();
        List<Source> all = new ArrayList<>(List.of(ARCHIVE));
        all.addAll(sources());
        int id = status.id() + 1;
        status = new Status(id, text, true, List.of(), List.of());
        AtomicInteger waiting = new AtomicInteger(all.size());
        for (Source source : all) {
            Thread.ofVirtual().name("search").start(() -> {
                List<Result> found = List.of();
                String problem = null;
                try {
                    found = ask(source, text);
                } catch (IOException | RuntimeException e) {
                    Log.info("Search at " + source.name() + " failed: " + e);
                    problem = source.name() + " did not work: " + reason(e) + ".";
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                merge(id, found, problem, waiting.decrementAndGet() == 0);
            });
        }
    }

    /** Searches every source and waits for all of them. A source that fails is left out. */
    public List<Result> find(String query) throws InterruptedException {
        List<Source> all = new ArrayList<>(List.of(ARCHIVE));
        all.addAll(sources());
        List<Result> results = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Thread> askers = all.stream().map(source -> Thread.ofVirtual().name("search").start(() -> {
            try {
                results.addAll(ask(source, query.strip()));
            } catch (IOException | RuntimeException e) {
                Log.info("Search at " + source.name() + " failed: " + e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        })).toList();
        for (Thread asker : askers) asker.join();
        synchronized (results) {
            return results.stream().sorted(Comparator.comparingInt(Result::seeds).reversed()).toList();
        }
    }

    private synchronized void merge(int id, List<Result> found, String problem, boolean last) {
        if (status.id() != id) return;     // a newer search has started
        List<Result> results = new ArrayList<>(status.results());
        results.addAll(found);
        results.sort(Comparator.comparingInt(Result::seeds).reversed());
        List<String> problems = new ArrayList<>(status.problems());
        if (problem != null) problems.add(problem);
        status = new Status(id, status.query(), !last, List.copyOf(results.subList(0, Math.min(MAX_RESULTS, results.size()))), problems);
    }

    private static String reason(Exception e) {
        if (e instanceof java.net.ConnectException || e instanceof java.net.http.HttpConnectTimeoutException) return "nothing answered at that address";
        return e.getMessage() == null ? "it did not answer" : e.getMessage();
    }

    private static List<Result> ask(Source source, String query) throws IOException, InterruptedException {
        return switch (source.kind()) {
            case ARCHIVE -> archive(Web.get(archiveAddress(query)).text());
            case PROWLARR -> prowlarr(Web.get(source.url() + "/api/v1/search?type=search&limit=100&query=" + Web.encode(query), "X-Api-Key", source.key()).text());
            case JACKETT, TORZNAB -> {
                String base = source.kind() == Kind.JACKETT && !source.url().contains("/api/")
                        ? source.url() + "/api/v2.0/indexers/all/results/torznab/api" : source.url();
                String address = base + (base.contains("?") ? "&" : "?") + "t=search&apikey=" + Web.encode(source.key()) + "&q=" + Web.encode(query);
                yield Rss.parse(Web.get(address).body()).stream()
                        .map(i -> new Result(i.title(), i.size(), i.seeds(), i.peers(), source.name(), i.link())).toList();
            }
        };
    }

    static String archiveAddress(String query) {
        // The Archive's search has its own syntax; only plain words are passed on.
        String words = query.replaceAll("[^\\p{L}\\p{N}' ]", " ").strip().replaceAll("\\s+", " AND ");
        return "https://archive.org/advancedsearch.php?q=" + Web.encode("(" + words + ") AND format:\"Archive BitTorrent\"")
                + "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=item_size&sort%5B%5D=downloads+desc&rows=60&output=json";
    }

    static List<Result> archive(String json) throws IOException {
        if (!(parse(json) instanceof Map<?, ?> root && root.get("response") instanceof Map<?, ?> response)) throw new IOException("the answer made no sense");
        List<Result> results = new ArrayList<>();
        for (Map<String, Object> doc : Json.objects(response.get("docs"))) {
            String id = String.valueOf(doc.get("identifier"));
            Object title = doc.get("title") instanceof List<?> many && !many.isEmpty() ? many.getFirst() : doc.get("title");
            results.add(new Result(title == null ? id : title.toString(), number(doc.get("item_size")), -1, -1, ARCHIVE.name(),
                    "https://archive.org/download/" + id + "/" + id + "_archive.torrent"));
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
                    o.get("indexer") == null ? "Prowlarr" : o.get("indexer").toString(), link.toString()));
        }
        return results;
    }

    private static Object parse(String json) throws IOException {
        try {
            return Json.parse(json);
        } catch (IllegalArgumentException e) {
            throw new IOException("the answer made no sense", e);
        }
    }

    private static long number(Object value) {
        if (value instanceof Double d) return d.longValue();
        try {
            return value == null ? -1 : Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
