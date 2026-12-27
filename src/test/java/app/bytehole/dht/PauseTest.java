package app.bytehole.dht;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Config;
import app.bytehole.core.Settings;
import app.bytehole.dht.Pause.Around;
import app.bytehole.dht.Pause.Bound;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The rules for when the crawler may use the network, tried with a network that only takes notes. */
class PauseTest {
    @TempDir Path dir;
    private final List<String> calls = new ArrayList<>();
    private final AtomicReference<Around> around = new AtomicReference<>(new Around(false, false, List.of()));
    private Config config;
    private Indexer indexer;

    private final class FakeNet implements Indexer.Net {
        private boolean open;

        @Override public boolean isOpen() { return open; }
        @Override public void open(Bound bound) { open = true; calls.add("open " + bound.listen() + " via " + bound.outgoing()); }
        @Override public void tick(int perMinute) { calls.add("tick " + perMinute); }
        @Override public void close() { open = false; calls.add("close"); }
    }

    @AfterEach
    void close() {
        if (indexer != null) indexer.close();
    }

    private Indexer start() {
        config = new Config(dir.resolve("settings.properties"));
        Settings.set(config, "listenPort", "40000");
        config.set("dhtPort", "41000");
        return indexer = new Indexer(dir.resolve("dht"), config, around::get, (folder, port, harvest, found) -> new FakeNet());
    }

    private static InetAddress address(String text) { return InetAddress.ofLiteral(text); }

    @Test
    void saysWhyInPlainWordsAndPutsTheVpnFirst() {
        assertEquals("", Pause.reason(new Around(false, false, List.of())));
        assertEquals("", Pause.reason(new Around(false, true, List.of(address("10.8.0.2")))));
        assertEquals("Paused while gentle mode keeps the PC usable.", Pause.reason(new Around(true, false, List.of())));
        assertEquals("Paused because your VPN is off. Nothing is sent until it is back.", Pause.reason(new Around(false, true, List.of())));
        assertEquals("Paused because your VPN is off. Nothing is sent until it is back.", Pause.reason(new Around(true, true, List.of())));
    }

    @Test
    void tiesTheSessionToTheVpnAdapterLikeTheDownloads() {
        assertEquals(new Bound("0.0.0.0:41000,[::]:41000", ""), Pause.bound(new Around(false, false, List.of()), 41000));
        assertEquals(new Bound("10.8.0.2:41000", "10.8.0.2"), Pause.bound(new Around(false, true, List.of(address("10.8.0.2"))), 41000));
        assertEquals(new Bound("10.8.0.2:41000,[fd00:0:0:0:0:0:0:2]:41000", "10.8.0.2,fd00:0:0:0:0:0:0:2"),
                Pause.bound(new Around(false, true, List.of(address("10.8.0.2"), address("fd00::2"))), 41000));
    }

    @Test
    void staysOffUntilTheUserTurnsItOn() {
        start().tick();
        assertEquals(List.of(), calls);
        Indexer.State state = indexer.state();
        assertFalse(state.on() || state.asked() || state.running() || state.paused());
        assertEquals("", state.reason());
        assertEquals(512_000_000L, state.capBytes());
        assertFalse(Files.exists(dir.resolve("dht/index.db")), "nothing is set up for an index nobody asked for");

        Settings.set(config, "dhtIndex", "true");
        Settings.set(config, "dhtFetchPerMinute", "45");
        indexer.tick();
        assertEquals(List.of("open 0.0.0.0:41000,[::]:41000 via ", "tick 45"), calls);
        assertTrue(indexer.state().on() && indexer.state().running() && !indexer.state().paused());
        assertTrue(Files.exists(dir.resolve("dht/index.db")));

        Settings.set(config, "dhtIndex", "false");
        indexer.tick();
        assertEquals("close", calls.getLast(), "turning it off gives the port back");
        assertFalse(indexer.state().running());
    }

    @Test
    void holdsStillInGentleMode() {
        start();
        Settings.set(config, "dhtIndex", "true");
        indexer.tick();
        around.set(new Around(true, false, List.of()));
        indexer.tick();

        assertEquals("close", calls.getLast());
        Indexer.State state = indexer.state();
        assertTrue(state.on() && state.paused() && !state.running());
        assertEquals("Paused while gentle mode keeps the PC usable.", state.reason());

        indexer.tick();
        assertEquals(1, calls.stream().filter("close"::equals).count(), "closed once, not every second");

        around.set(new Around(false, false, List.of()));
        indexer.tick();
        assertEquals(2, calls.stream().filter(c -> c.startsWith("open")).count());
        assertTrue(indexer.state().running() && indexer.state().reason().isEmpty());
    }

    @Test
    void sendsNothingWhileTheVpnGuardHasNoVpn() {
        around.set(new Around(false, true, List.of()));
        start();
        Settings.set(config, "dhtIndex", "true");
        indexer.tick();
        assertEquals(List.of(), calls, "never opened without the VPN");
        assertEquals("Paused because your VPN is off. Nothing is sent until it is back.", indexer.state().reason());
        assertTrue(indexer.state().paused());

        around.set(new Around(false, true, List.of(address("10.8.0.2"))));
        indexer.tick();
        assertEquals(List.of("open 10.8.0.2:41000 via 10.8.0.2", "tick 30"), calls, "only through the VPN's own address");

        around.set(new Around(false, true, List.of(address("10.8.0.7"))));
        indexer.tick();
        assertEquals(List.of("close", "open 10.8.0.7:41000 via 10.8.0.7", "tick 30"), calls.subList(2, 5), "a new VPN address needs a new tie");

        around.set(new Around(false, true, List.of()));
        indexer.tick();
        assertEquals("close", calls.getLast(), "the VPN dropped");
        assertFalse(indexer.state().running());

        around.set(new Around(false, false, List.of()));
        indexer.tick();
        assertEquals("open 0.0.0.0:41000,[::]:41000 via ", calls.get(calls.size() - 2), "the guard was switched off");
    }

    @Test
    void closingStopsTheNetwork() {
        start();
        Settings.set(config, "dhtIndex", "true");
        indexer.tick();
        indexer.close();
        indexer = null;
        assertEquals("close", calls.getLast());
    }
}
