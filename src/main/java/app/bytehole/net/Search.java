package app.bytehole.net;

import app.bytehole.core.Config;
import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.core.Settings;
import app.bytehole.search.Provider;
import app.bytehole.search.Providers;
import app.bytehole.search.PythonPlugins;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Asks every {@link Provider} that is switched on, and any Prowlarr, Jackett or Torznab source the user has added, all at once. */
public final class Search {
    /** Search servers that the user already runs elsewhere. */
    public enum Kind { PROWLARR, JACKETT, TORZNAB }

    /** What a result is, as far as its source or title tells. */
    public enum Type { VIDEO, AUDIO, GAME, SOFTWARE, SYSTEM, BOOK, DATA, OTHER }

    public record Source(Kind kind, String name, String url, String key) {}

    /**
     * {@code link} is a magnet link or the address of a torrent file. Negative seeds, peers or popularity mean the source
     * does not say, and so do year 0 and an empty license. Popularity counts downloads. {@code label} is a short human
     * subtype/platform badge (e.g. "Linux OS", "TV Series"), {@code sub} is the secondary sub-filter bucket, and
     * {@code image} is a provider-supplied poster/cover URL (never sent directly to the browser).
     */
    public record Result(String title, long size, int seeds, int peers, String source, String link, Type type,
                         String label, String sub, int year, long popularity, String license, String image, String page) {
        public Result {
            label = label == null ? "" : label;
            sub = sub == null ? "" : sub;
            license = license == null ? "" : license;
            image = image == null ? "" : image;
            page = page == null ? "" : page;
        }

        public Result(String title, long size, int seeds, int peers, String source, String link, Type type,
                      String label, String sub, int year, long popularity, String license, String image) {
            this(title, size, seeds, peers, source, link, type, label, sub, year, popularity, license, image, "");
        }
    }

    /**
     * One search as it stands. {@code id} grows with every new search. {@code results} are best first and change order as
     * sources answer; a result's place in {@code arrivals} never changes. {@code waiting} names the sources still searching.
     */
    public record Status(int id, String query, String category, boolean running, List<Result> results, List<String> problems, List<Result> arrivals, List<String> waiting) {
        public Status(int id, String query, boolean running, List<Result> results, List<String> problems, List<Result> arrivals, List<String> waiting) {
            this(id, query, "all", running, results, problems, arrivals, waiting);
        }
    }

    private static final String STORE = "searchSources";
    // RuTracker can return up to 2000 rows across later pages; 2100 leaves room for those extras plus other sources after ranking.
    private static final int MAX_RESULTS = 2100;
    private static final Duration PATIENCE = Duration.ofMinutes(2), SHORT_PATIENCE = Duration.ofSeconds(25);

    private final Config config;
    private final Providers providers;
    private final PythonPlugins plugins;
    private final Thumbs thumbs;
    private final PostDetails details;
    private final Translate translate;
    private final Map<String, List<Result>> byProvider = new LinkedHashMap<>();
    private final AtomicBoolean translating = new AtomicBoolean();
    private volatile Status status = new Status(0, "", "all", false, List.of(), List.of(), List.of(), List.of());

    public Search(Config config) {
        this(config, new Translate(() -> Settings.get(config, "language")));
    }

    Search(Config config, Translate translate) {
        this.config = config;
        this.plugins = new PythonPlugins(config);
        this.translate = translate;
        providers = new Providers(config, List.of(
                new ListProvider("fosstorrents", "FOSS Torrents", "Linux systems and open-source apps", "https://fosstorrents.com/feed/torrents.xml", config.beside("catalog-foss.txt")),
                new ListProvider("academictorrents", "Academic Torrents", "Datasets, courses and papers", "https://academictorrents.com/database.xml", config.beside("catalog-academic.txt")),
                new OpenFilms(), PublicDomainFilms.provider(), OpenModels.aitorrent(), OpenModels.llamator()));
        thumbs = new Thumbs(providers::fetchImage);
        details = new PostDetails(providers::fetchPage);
    }

    public Status status() { return status; }

    /** Title shown in search results: the System Language translation when Google has answered, otherwise the original. */
    public String displayTitle(String title) { return translate.shown(title); }

    public boolean translating() { return translating.get(); }

    /** Translates the current result titles in the background so the search poll is never blocked. */
    public void translateTitles() {
        List<String> titles = status.results().stream().map(Result::title).toList();
        if (!translate.pending(titles) || !translating.compareAndSet(false, true)) return;
        Thread.ofVirtual().name("translate").start(() -> {
            try {
                translate.translateNow(titles);
            } finally {
                translating.set(false);
                if (translate.pending(status.results().stream().map(Result::title).toList())) translateTitles();
            }
        });
    }

    /** Called when System Language changes so the next poll asks for titles in the new language. */
    public void languageChanged() {
        translating.set(false);
        translateTitles();
    }

    public Providers providers() { return providers; }

    public PythonPlugins plugins() { return plugins; }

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
        all.addAll(plugins.activeProviders());
        for (Source source : sources()) all.add(new Server(source));
        return all;
    }

    private void store(List<Source> all) {
        Json j = new Json().array();
        for (Source s : all) j.object().put("kind", s.kind().name()).put("name", s.name()).put("url", s.url()).put("key", s.key()).endObject();
        config.set(STORE, j.endArray().toString());
    }

    // ---- Searching ----

    /** Starts a search across all categories. */
    public synchronized void start(String query) { start(query, "all"); }

    /** Starts a category-aware search (e.g. qBittorrent categories). Results appear in {@link #status()} as each source answers. */
    public synchronized void start(String query, String category) {
        String text = query.strip();
        String cat = category == null || category.isBlank() ? "all" : category.strip().toLowerCase(java.util.Locale.ROOT);
        List<Provider> all = searched();
        providers.keepUpdated();
        int id = status.id() + 1;
        byProvider.clear();
        translating.set(false);
        status = new Status(id, text, cat, !all.isEmpty(), List.of(), all.isEmpty() ? List.of("Every place to search is turned off.") : List.of(),
                List.of(), all.stream().map(Provider::name).toList());
        for (Provider provider : all) {
            Thread.ofVirtual().name("search").start(() -> merge(id, provider, providers.ask(provider, text, cat, providers.waitFor(provider, PATIENCE),
                    rows -> mergePartial(id, provider, rows))));
        }
    }

    /** Searches everywhere and waits for the answers, best first, leaving {@link #status()} alone. Slow sources are left out. */
    public List<Result> find(String query) throws InterruptedException { return best(query.strip(), everything(query)); }

    /** The same, as the sources gave it: in no order, and with every copy of a result. */
    public List<Result> everything(String query) throws InterruptedException {
        String text = query.strip();
        List<Result> found = Collections.synchronizedList(new ArrayList<>());
        List<Thread> asking = searched().stream().map(provider -> Thread.ofVirtual().name("search").start(() -> found.addAll(providers.ask(provider, text, providers.waitFor(provider, SHORT_PATIENCE)).found()))).toList();
        for (Thread thread : asking) thread.join();
        return List.copyOf(found);
    }

    /** Fetches a result as a torrent file or magnet link, through the site or Python plugin it came from. */
    public Web.Reply fetch(Result result) throws IOException, InterruptedException {
        for (Provider p : plugins.allProviders()) if (p.name().equals(result.source())) return p.fetch(result);
        return providers.fetch(result);
    }

    /** Fetches and validates a thumbnail for a search result (provider image or external artwork fallback). */
    public Thumbs.Image fetchThumb(Result result) throws InterruptedException { return thumbs.get(result); }

    /** Fetches one of the pictures in a result's post, by its place in {@link PostDetails.Details#images()}. */
    public Thumbs.Image fetchPostImage(Result result, int place) throws InterruptedException {
        List<String> images = details.get(result).images();
        return place < 0 || place >= images.size() ? null : thumbs.picture(result, images.get(place));
    }

    /** Fetches and parses structured forum/source post details for an expanded search result. */
    public PostDetails.Details fetchDetails(Result result) throws InterruptedException {
        PostDetails.Details loaded = details.get(result);
        try {
            return translate.details(loaded);
        } catch (RuntimeException e) {
            Log.info("Could not translate torrent details: " + e.getMessage());
            return loaded;
        }
    }

    private static List<Result> best(String query, List<Result> found) {
        List<Result> ranked = Ranking.rank(query, found);
        return ranked.subList(0, Math.min(MAX_RESULTS, ranked.size()));
    }

    private synchronized void mergePartial(int id, Provider provider, List<Result> found) {
        if (status.id() != id || found == null || found.isEmpty()) return;
        byProvider.put(provider.name(), List.copyOf(found));
        publish(id, status.problems(), status.waiting(), true);
        translateTitles();
    }

    private synchronized void merge(int id, Provider provider, Providers.Answer answer) {
        if (status.id() != id) return;     // a newer search has started
        byProvider.put(provider.name(), List.copyOf(answer.found()));
        List<String> problems = new ArrayList<>(status.problems()), waiting = new ArrayList<>(status.waiting());
        if (answer.problem() != null) problems.add(answer.problem());
        waiting.remove(provider.name());
        publish(id, problems, waiting, !waiting.isEmpty());
        translateTitles();
    }

    private void publish(int id, List<String> problems, List<String> waiting, boolean running) {
        List<Result> arrivals = new ArrayList<>();
        for (List<Result> rows : byProvider.values()) arrivals.addAll(rows);
        status = new Status(id, status.query(), status.category(), running, best(status.query(), arrivals), problems, List.copyOf(arrivals), List.copyOf(waiting));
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
                    .map(i -> {
                        Classifier.Classification c = Classifier.classify(new Classifier.Hints(
                                i.title(), i.categoryIds(), i.categories(), i.link(), source.kind().name().toLowerCase(), i.year()));
                        return new Result(i.title(), i.size(), i.seeds(), i.peers(), source.name(), i.link(),
                                c.type(), c.label(), c.sub(), c.year(), -1, "", i.image());
                    }).toList();
        }
    }

    static List<Result> prowlarr(String json) throws IOException {
        List<Result> results = new ArrayList<>();
        for (Map<String, Object> o : Json.objects(parse(json))) {
            if ("usenet".equals(o.get("protocol"))) continue;
            Object link = o.get("magnetUrl") != null ? o.get("magnetUrl") : o.get("downloadUrl");
            if (link == null || o.get("title") == null) continue;
            String title = o.get("title").toString();
            List<Integer> catIds = new ArrayList<>();
            List<String> catNames = new ArrayList<>();
            if (o.get("categories") instanceof List<?> cats) {
                for (Object each : cats) {
                    if (each instanceof Map<?, ?> m) {
                        long id = number(m.get("id"));
                        if (id > 0) catIds.add((int) id);
                        if (m.get("name") != null) catNames.add(m.get("name").toString());
                    } else if (each instanceof Number n) {
                        catIds.add(n.intValue());
                    } else if (each != null) {
                        catNames.add(each.toString());
                    }
                }
            }
            int year = 0;
            if (o.get("publishDate") != null) {
                String pub = o.get("publishDate").toString().strip();
                if (pub.length() >= 4 && pub.substring(0, 4).matches("(19|20)\\d{2}")) year = Integer.parseInt(pub.substring(0, 4));
            }
            String image = "";
            for (String imgKey : new String[] {"posterUrl", "poster", "image"}) {
                if (o.get(imgKey) instanceof String s && (s.startsWith("https://") || s.startsWith("http://"))) {
                    image = s.strip();
                    break;
                }
            }
            String page = "";
            for (String pageKey : new String[] {"infoUrl", "guid"}) {
                if (o.get(pageKey) instanceof String s && (s.startsWith("https://") || s.startsWith("http://"))) {
                    page = s.strip();
                    break;
                }
            }
            Classifier.Classification c = Classifier.classify(new Classifier.Hints(title, catIds, catNames, link.toString(), "prowlarr", year));
            results.add(new Result(title, number(o.get("size")), (int) number(o.get("seeders")), (int) number(o.get("leechers")),
                    o.get("indexer") == null ? "Prowlarr" : o.get("indexer").toString(), link.toString(),
                    c.type(), c.label(), c.sub(), c.year(), number(o.get("grabs")), "", image, page));
        }
        return results;
    }

    /** The kind of thing a title describes, for sources that do not say. */
    public static Type guess(String title) {
        return Classifier.classify(title).type();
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
