package app.bytehole;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Config;
import app.bytehole.engine.Downloads;
import app.bytehole.engine.SessionView;
import app.bytehole.engine.TorrentView;
import app.bytehole.engine.TorrentView.Phase;
import app.bytehole.net.Search.Result;
import app.bytehole.net.Search.Type;
import app.bytehole.net.Web;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScoutTest {
    private static final long GB = 1L << 30;

    private static TorrentView torrent(double rate, boolean able, int helping) {
        return new TorrentView("a", "Film", Phase.DOWNLOADING, 0.1f, GB, 10 * GB, rate, rate, rate, 0, 0, 0, 100, 0, 5, 1, 1, 1, null, null, "/", List.of(), List.of(),
                new TorrentView.Extra(false, -1, null, null, 5, new float[0], 0, 0, 0, null, false, new TorrentView.Merge(able, helping, 0, 0)));
    }

    private static SessionView session(double rate, double peak, boolean gentle) {
        return new SessionView(List.of(), rate, rate, 0, 5, 0, true, true, 1, 0, 0, peak, new float[0], -1, gentle, false, 0);
    }

    @Test
    void looksOnlyWhenMoreSourcesWouldHelp() {
        assertTrue(Scout.isSlow(torrent(100_000, true, 0), session(100_000, 50e6, false), 0));
        assertTrue(Scout.isSlow(torrent(2e6, true, 0), session(2e6, 50e6, false), 0));
        assertFalse(Scout.isSlow(torrent(10e6, true, 0), session(10e6, 50e6, false), 0));
        assertFalse(Scout.isSlow(torrent(100_000, true, 0), session(45e6, 50e6, false), 0), "the line is full with other downloads");
        assertFalse(Scout.isSlow(torrent(100_000, true, 0), session(100_000, 50e6, true), 0), "slowed on purpose");
        assertFalse(Scout.isSlow(torrent(190_000, true, 0), session(190_000, 50e6, false), 200_000), "at the user's limit");
        assertFalse(Scout.isSlow(torrent(0, false, 0), session(0, 50e6, false), 0), "a private torrent");
        assertFalse(Scout.isSlow(torrent(0, true, 1), session(0, 50e6, false), 0), "already helped");
    }

    @Test
    void picksResultsThatCanHoldTheFile() {
        assertEquals("sintel 2010 4k", Scout.query("Sintel.2010.4K.mkv"));
        assertEquals("debian 13 amd64 netinst", Scout.query("debian-13-amd64-netinst-extra.iso"));
        List<Result> found = List.of(result("Sintel 2010 trailer", GB / 10, 90), result("Films pack with Sintel (2010)", 30 * GB, 50), result("Sintel 2010 4K", 5 * GB, 3),
                result("Sintel 2010 4K dead", 5 * GB, 0), result("Something else", 5 * GB, 99), result("Sintel 4K", -1, 7));
        assertEquals(List.of("Sintel 2010 4K", "Films pack with Sintel (2010)", "Sintel 4K"), Scout.likely(found, "sintel 2010 4k", 5 * GB, 5 * GB).stream().map(Result::title).toList());
    }

    @Test
    void searchesOnceForASlowDownloadAndOffersWhatItFinds(@TempDir Path dir) throws Exception {
        BlockingQueue<String> events = new LinkedBlockingQueue<>();
        TorrentView slow = torrent(0, true, 0);
        SessionView view = new SessionView(List.of(slow), 0, 0, 0, 5, 0, true, true, 1, 0, 0, 50e6, new float[0], -1, false, false, 0);
        Downloads downloads = (Downloads) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Downloads.class}, (self, method, args) -> switch (method.getName()) {
            case "view" -> view;
            case "files" -> List.of(new TorrentView.FileView(0, "Film/Film 2020.mkv", 9 * GB, 0, true, false));
            case "merge" -> events.add(args[0] + " " + new String((byte[]) args[1]) + " " + args[2]) ? null : null;
            default -> throw new UnsupportedOperationException(method.getName());
        });
        Scout scout = new Scout(downloads, new Config(dir.resolve("settings")), new Scout.Sites() {
            @Override public List<Result> everything(String query) { events.add("search " + query); return List.of(result("Film", 9 * GB, 3), result("Film", GB, 9)); }
            @Override public Web.Reply fetch(Result result) { return new Web.Reply(null, result.link()); }
        }, events::add);
        long now = System.currentTimeMillis();
        scout.look(view, now);
        assertNull(events.poll(200, TimeUnit.MILLISECONDS), "it has only just become slow");
        scout.look(view, now + 61_000);
        assertEquals(List.of("search film", "search film 2020", "a magnet:?Film true"), List.of(take(events), take(events), take(events)));
        scout.look(view, now + 120_000);
        assertNull(events.poll(200, TimeUnit.MILLISECONDS), "it has just looked");
    }

    private static String take(BlockingQueue<String> events) throws InterruptedException { return String.valueOf(events.poll(5, TimeUnit.SECONDS)); }

    private static Result result(String title, long size, int seeds) { return new Result(title, size, seeds, 0, "x", "magnet:?" + title, Type.VIDEO, "Movie", "Movie", 0, -1, "", ""); }
}
