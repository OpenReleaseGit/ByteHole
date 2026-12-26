package app.bytehole.net;

import app.bytehole.core.Config;
import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.search.Provider;
import app.bytehole.search.Providers;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Asks every {@link Provider} that is switched on, and any Prowlarr, Jackett or Torznab source the user has added, all at once. */
public final class Search {
    /** Search servers that the user already runs elsewhere. */
    public enum Kind { PROWLARR, JACKETT, TORZNAB }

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

    private static final String STORE = "searchSources";
    private static final int MAX_RESULTS = 200;
    private static final Duration PATIENCE = Duration.ofMinutes(2), SHORT_PATIENCE = Duration.ofSeconds(25);

    private final Config config;
    private final Providers providers;
    private volatile Status status = new Status(0, "", false, List.of(), List.of(), List.of(), List.of());

    public Search(Config config) {
        this.config = config;
        providers = new Providers(config, List.of(
                new ListProvider("fosstorrents", "FOSS Torrents", "Linux systems and open-source apps", "https://fosstorrents.com/feed/torrents.xml", config.beside("catalog-foss.txt")),
                new ListProvider("academictorrents", "Academic Torrents", "Datasets, courses and papers", "https://academictorrents.com/database.xml", config.beside("catalog-academic.txt")),
                new OpenFilms()));
    }

    public Status status() { return status; }

    public Providers providers() { return providers; }

    // ---- Sources ----

    /** The search servers the user added. */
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
            String address = url.strip().replaceAll("/+$", "");
            Source source = new Source(type, type == Kind.TORZNAB ? java.net.URI.create(address).getHost()
                    : type.name().charAt(0) + type.name().substring(1).toLowerCase(), address, key.strip());
            new Server(source).search("ubuntu");
            synchronized (this) {
                List<Source> all = sources();
                all.removeIf(s -> s.url().equals(address));
                all.add(source);
                store(all);
            }
            return null;
        } catch (IOException | IllegalArgumentException e) {
            Log.info("Search source refused: " + e);
            return "That source could not be added: " + Providers.reason(e) + ".";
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

    private List<Provider> searched() {
        List<Provider> all = new ArrayList<>(providers.active());
        for (Source source : sources()) all.add(new Server(source));
        return all;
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
        List<Provider> all = searched();
        providers.keepUpdated();
        int id = status.id() + 1;
        status = new Status(id, text, !all.isEmpty(), List.of(), all.isEmpty() ? List.of("Every place to search is turned off.") : List.of(),
                List.of(), all.stream().map(Provider::name).toList());
        for (Provider provider : all) {
            Thread.ofVirtual().name("search").start(() -> merge(id, provider, providers.ask(provider, text, PATIENCE)));
        }
    }

    /** Searches everywhere and waits for the answers, best first, leaving {@link #status()} alone. Slow sources are left out. */
    public List<Result> find(String query) throws InterruptedException { return best(query.strip(), everything(query)); }

    /** The same, as the sources gave it: in no order, and with every copy of a result. */
    public List<Result> everything(String query) throws InterruptedException {
        String text = query.strip();
        List<Result> found = Collections.synchronizedList(new ArrayList<>());
        List<Thread> asking = searched().stream().map(provider -> Thread.ofVirtual().name("search").start(() -> found.addAll(providers.ask(provider, text, SHORT_PATIENCE).found()))).toList();
        for (Thread thread : asking) thread.join();
        return List.copyOf(found);
    }

    /** Fetches a result as a torrent file or magnet link, through the site it came from. */
    public Web.Reply fetch(Result result) throws IOException, InterruptedException { return providers.fetch(result); }

    private static List<Result> best(String query, List<Result> found) {
        List<Result> ranked = Ranking.rank(query, found);
        return ranked.subList(0, Math.min(MAX_RESULTS, ranked.size()));
    }

    private synchronized void merge(int id, Provider provider, Providers.Answer answer) {
        if (status.id() != id) return;     // a newer search has started
        List<Result> arrivals = new ArrayList<>(status.arrivals());
        arrivals.addAll(answer.found());
        List<String> problems = new ArrayList<>(status.problems()), waiting = new ArrayList<>(status.waiting());
        if (answer.problem() != null) problems.add(answer.problem());
        waiting.remove(provider.name());
        status = new Status(id, status.query(), !waiting.isEmpty(), best(status.query(), arrivals), problems, List.copyOf(arrivals), List.copyOf(waiting));
    }

    /** A search server the user runs, asked like any other provider. */
    private record Server(Source source) implements Provider {
        @Override public String id() { return source.kind() + " " + source.url(); }
        @Override public String name() { return source.name(); }
        @Override public String about() { return source.url(); }

        @Override
        public List<Result> search(String query) throws IOException, InterruptedException {
            if (source.kind() == Kind.PROWLARR) {
                return prowlarr(Web.get(source.url() + "/api/v1/search?type=search&limit=100&query=" + Web.encode(query), "X-Api-Key", source.key()).text());
            }
            String base = source.kind() == Kind.JACKETT && !source.url().contains("/api/") ? source.url() + "/api/v2.0/indexers/all/results/torznab/api" : source.url();
            String address = base + (base.contains("?") ? "&" : "?") + "t=search&apikey=" + Web.encode(source.key()) + "&q=" + Web.encode(query);
            return Rss.parse(Web.get(address).body()).stream()
                    .map(i -> new Result(i.title(), i.size(), i.seeds(), i.peers(), source.name(), i.link(), guess(i.title()), 0, -1, "")).toList();
        }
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

    /** The kind of thing a title describes, for sources that do not say. */
    public static Type guess(String title) {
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
