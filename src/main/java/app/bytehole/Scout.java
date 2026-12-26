package app.bytehole;

import app.bytehole.core.Config;
import app.bytehole.core.Log;
import app.bytehole.core.Settings;
import app.bytehole.engine.Downloads;
import app.bytehole.engine.SessionView;
import app.bytehole.engine.TorrentView;
import app.bytehole.engine.TorrentView.FileView;
import app.bytehole.engine.TorrentView.Phase;
import app.bytehole.net.Search.Result;
import app.bytehole.net.Web;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Looks for other torrents with the same files when a download is slow or stuck, by searching the user's sites for its
 * name. What it finds is offered to the engine, which decides whether the files really are the same.
 */
public final class Scout {
    private static final int LOOK_EVERY = 10;       // in ticks of half a second
    private static final long SLOW_MILLIS = 60_000, AGAIN_MILLIS = 3 * 3_600_000L, ANSWER_MILLIS = 100_000;
    private static final long WORTH_IT = 16 << 20, SLOW_LEAST = 250_000, SLOW_MOST = 3_000_000;
    private static final int MAX_OFFERS = 8, QUERY_WORDS = 4;

    /** The part of the search it needs. */
    public interface Sites {
        List<Result> everything(String query) throws InterruptedException;
        Web.Reply fetch(Result result) throws IOException, InterruptedException;
    }

    private final Downloads downloads;
    private final Config config;
    private final Sites sites;
    private final Consumer<String> say;
    private final Map<String, Long> slowSince = new HashMap<>(), looked = new HashMap<>();
    private final AtomicBoolean busy = new AtomicBoolean();
    private long ticks;

    public Scout(Downloads downloads, Config config, Sites sites, Consumer<String> say) {
        this.downloads = downloads;
        this.config = config;
        this.sites = sites;
        this.say = say;
    }

    /** Called every half second. */
    public void tick() {
        if (++ticks % LOOK_EVERY != 0) return;
        if (Settings.on(config, "swarmMerge")) look(downloads.view(), System.currentTimeMillis());
        else slowSince.clear();
    }

    void look(SessionView view, long now) {
        for (TorrentView t : view.torrents()) {
            if (!isSlow(t, view, Settings.number(config, "downLimitKb") * 1024L)) {
                slowSince.remove(t.id());
                continue;
            }
            if (now - slowSince.computeIfAbsent(t.id(), id -> now) < SLOW_MILLIS || now - looked.getOrDefault(t.id(), 0L) < AGAIN_MILLIS) continue;
            if (!busy.compareAndSet(false, true)) return;
            looked.put(t.id(), now);
            Thread.ofVirtual().name("scout").start(() -> {
                try {
                    int offered = offer(t);
                    Log.info("Merging: offered " + offered + " torrents for " + t.id());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException e) {
                    Log.error("Looking for matching torrents failed", e);
                } finally {
                    busy.set(false);
                }
            });
        }
    }

    /** Whether more sources would help: far below what this line has shown it can do, and not because the user or the drive holds it back. */
    static boolean isSlow(TorrentView t, SessionView view, long limit) {
        if (t.phase() != Phase.DOWNLOADING || !t.extra().merge().able() || t.extra().merge().helping() > 0 || t.wanted() - t.done() < WORTH_IT) return false;
        if (view.gentle() || view.guarded() || view.diskQueue() > 0.8) return false;
        double slow = Math.clamp(view.linePeak() * 0.1, SLOW_LEAST, SLOW_MOST);
        // Several downloads share the line, so one of them being slow says little while together they fill it.
        if (view.liveRate() > Math.max(slow, view.linePeak() * 0.7)) return false;
        return t.liveRate() < (limit > 0 ? Math.min(slow, limit / 2.0) : slow);
    }

    /** Looks right away because the user asked, and says how it went. */
    public void lookNow(String id) {
        TorrentView t = find(id);
        if (t == null) return;
        if (!Settings.on(config, "swarmMerge")) {
            say.accept("Swarm merging is off. You can turn it on in Settings, Speed.");
            return;
        }
        if (!t.extra().merge().able() || t.phase() != Phase.DOWNLOADING) {
            say.accept("This works for a public torrent while it is downloading.");
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            say.accept("ByteHole is already looking for matching torrents.");
            return;
        }
        looked.put(id, System.currentTimeMillis());
        say.accept("Searching your sites for other torrents with the same files.");
        Thread.ofVirtual().name("scout").start(() -> {
            try {
                boolean any = offer(t) > 0;
                for (long end = System.currentTimeMillis() + ANSWER_MILLIS; any && System.currentTimeMillis() < end; ) {
                    Thread.sleep(2000);
                    TorrentView after = find(id);
                    if (after == null || after.extra().merge().helping() > t.extra().merge().helping()) return;        // the engine says so itself
                    if (after.extra().merge().checking() == 0) break;
                }
                say.accept("No new torrent with the same files was found.");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                Log.error("Looking for matching torrents failed", e);
                say.accept("The search for matching torrents failed.");
            } finally {
                busy.set(false);
            }
        });
    }

    private TorrentView find(String id) { return downloads.view().torrents().stream().filter(t -> t.id().equals(id)).findFirst().orElse(null); }

    private int offer(TorrentView t) throws InterruptedException {
        List<FileView> files = downloads.files(t.id()).stream().filter(FileView::wanted).toList();
        FileView largest = files.stream().max(Comparator.comparingLong(FileView::size)).orElse(null);
        if (largest == null) return 0;
        Set<String> queries = new LinkedHashSet<>(List.of(query(t.name()), query(largest.name().replaceFirst("^.*[/\\\\]", ""))));
        long total = files.stream().mapToLong(FileView::size).sum();
        Set<Result> found = new LinkedHashSet<>();
        for (String query : queries) if (!query.isEmpty()) found.addAll(likely(sites.everything(query), query, largest.size(), total));
        int offered = 0;
        for (Result r : found.stream().limit(MAX_OFFERS).toList()) {
            try {
                Web.Reply reply = sites.fetch(r);
                boolean magnet = reply.magnet() != null;
                downloads.merge(t.id(), magnet ? reply.magnet().getBytes(StandardCharsets.UTF_8) : reply.body(), magnet);
                offered++;
            } catch (IOException | RuntimeException e) {
                Log.info("Merging: could not fetch " + r.title() + ": " + e);
            }
        }
        return offered;
    }

    /** Results that are large enough to hold the largest file and carry most of the name, those closest in size first. */
    static List<Result> likely(List<Result> results, String query, long largest, long total) {
        List<String> words = List.of(query.split(" "));
        List<Result> likely = new ArrayList<>();
        for (Result r : results) {
            // Sites round sizes, some of them to a tenth of a gigabyte.
            if (r.seeds() == 0 || r.size() > 0 && r.size() < largest * 0.95 - (60 << 20)) continue;
            String title = " " + String.join(" ", words(r.title())) + " ";
            if (words.stream().filter(w -> title.contains(" " + w + " ")).count() * 2 >= words.size()) likely.add(r);
        }
        likely.sort(Comparator.<Result>comparingInt(r -> r.size() <= 0 ? 2 : Math.abs(r.size() - total) < total * 0.02 ? 0 : 1).thenComparing(Comparator.comparingInt(Result::seeds).reversed()));
        return likely;
    }

    /** The first words of a name, without its extension. Sites want every word to match, so a few find more than all. */
    static String query(String name) {
        return String.join(" ", words(name.replaceFirst("\\.[A-Za-z][A-Za-z0-9]{1,4}$", "")).stream().limit(QUERY_WORDS).toList());
    }

    private static List<String> words(String text) { return Arrays.stream(text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")).filter(w -> !w.isEmpty()).toList(); }
}
