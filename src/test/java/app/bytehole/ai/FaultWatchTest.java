package app.bytehole.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.ai.Fault.Kind;
import app.bytehole.engine.SessionView;
import app.bytehole.engine.TorrentView;
import app.bytehole.engine.TorrentView.Phase;
import app.bytehole.net.Link;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FaultWatchTest {
    private static final Link CABLE = Link.parse(Map.of("media", "802.3", "speed", "1000000000"));
    private static final FaultWatch.Around CALM = new FaultWatch.Around(CABLE, 0, false, false, false);

    static TorrentView torrent(String id, Phase phase, double live, int connected, int offering) {
        return new TorrentView(id, "Ubuntu", phase, 0.4f, 400_000_000, 1_000_000_000, live, live, live, 0, 100, 100, 100, 0,
                connected, 3, offering, 10, null, phase == Phase.FAILED ? "disk error" : null, "/downloads", List.of(), List.of(),
                new TorrentView.Extra(false, -1, null, null, 5, new float[0], 0, 0, 0, null, false, new TorrentView.Merge(false, 0, 0, 0)));
    }

    static SessionView session(boolean guarded, TorrentView... torrents) {
        double live = List.of(torrents).stream().mapToDouble(TorrentView::liveRate).sum();
        float[] history = new float[180];
        java.util.Arrays.fill(history, (float) live);
        return new SessionView(List.of(torrents), live, live, 0, 50, 100, true, true, 1, 0, 0, live, history, 1L << 40, false, guarded, 0);
    }

    private final FaultWatch watch = new FaultWatch();
    private long now;

    private List<Kind> run(int seconds, SessionView s, FaultWatch.Around around) {
        List<Kind> found = new ArrayList<>();
        for (int i = 0; i < seconds; i++) watch.look(s, around, now++).forEach(f -> found.add(f.kind()));
        return found;
    }

    @Test
    void staysSilentWhileAllIsWell() {
        assertEquals(List.of(), run(4000, session(false, torrent("a", Phase.DOWNLOADING, 5e6, 40, 10)), CALM));
    }

    @Test
    void reportsAStallOnceAndAgainOnlyAfterItCleared() {
        SessionView stalled = session(false, torrent("a", Phase.DOWNLOADING, 0, 40, 10)), fine = session(false, torrent("a", Phase.DOWNLOADING, 5e6, 40, 10));
        assertEquals(List.of(), run(60, stalled, CALM));
        assertEquals(List.of(Kind.STALLED), run(4000, stalled, CALM));
        run(100, fine, CALM);
        assertEquals(List.of(Kind.STALLED), run(200, stalled, CALM));
        run(100, fine, CALM);
        assertEquals(List.of(), run(200, stalled, CALM), "too soon after the last report");
    }

    @Test
    void noticesADropButNotAnotherDownloadTakingItsShare() {
        run(300, session(false, torrent("a", Phase.DOWNLOADING, 8e6, 40, 10)), CALM);
        assertEquals(List.of(), run(200, session(false, torrent("a", Phase.DOWNLOADING, 1e6, 40, 10), torrent("b", Phase.DOWNLOADING, 7e6, 40, 10)), CALM));
        assertEquals(List.of(Kind.SPEED_DROP), run(200, session(false, torrent("a", Phase.DOWNLOADING, 1e6, 40, 10)), CALM));
    }

    @Test
    void ignoresSlownessTheUserAskedForAndConnectionTests() {
        run(300, session(false, torrent("a", Phase.DOWNLOADING, 8e6, 40, 10)), CALM);
        SessionView slow = session(false, torrent("a", Phase.DOWNLOADING, 1e6, 40, 10));
        assertEquals(List.of(), run(400, slow, new FaultWatch.Around(CABLE, 900, false, false, true)));
        assertEquals(List.of(), run(400, slow, new FaultWatch.Around(CABLE, 900, true, false, false)));
    }

    @Test
    void knowsConnectionTroubles() {
        SessionView busy = session(false, torrent("a", Phase.DOWNLOADING, 5e6, 40, 10));
        run(10, busy, CALM);
        Link weak = Link.parse(Map.of("media", "Native 802.11", "speed", "72000000", "signal", "31"));
        List<Kind> found = run(400, busy, new FaultWatch.Around(weak, 900, false, false, false));
        assertTrue(found.containsAll(List.of(Kind.CABLE_LOST, Kind.WIFI_WEAK, Kind.BELOW_LINE)), found.toString());
        assertEquals(List.of(Kind.VPN_OFF), run(100, session(true, torrent("a", Phase.DOWNLOADING, 0, 0, 0)), CALM));
    }

    @Test
    void reportsErrorsAtOnce() {
        assertEquals(List.of(Kind.FAILED), run(10, session(false, torrent("a", Phase.FAILED, 0, 0, 0)), CALM));
    }
}
