package app.bytehole.dht;

import app.bytehole.core.Config;
import app.bytehole.core.Home;
import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.core.Schedule;
import app.bytehole.core.Settings;
import app.bytehole.net.Vpn;
import app.bytehole.search.Provider;
import app.bytehole.win.Windows;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * ByteHole's own search index: a {@link Crawler} that listens to the DHT while the app runs, and the {@link Index} it
 * fills. This is the part that decides whether the crawler may run. It is off until the user turns it on, holds still
 * while gentle mode slows the app down, and sends nothing while the VPN guard has stopped the downloads.
 */
public final class Indexer implements AutoCloseable {
    /** The part that uses the network, so that the rules around it can be tried without one. */
    interface Net {
        boolean isOpen();

        void open(Pause.Bound bound);

        /** Called once a second while open. {@code perMinute} is how many descriptions may be fetched in a minute. */
        void tick(int perMinute);

        /** Leaves the network and gives its port back. */
        void close();
    }

    interface NetMaker {
        Net make(Path dir, int port, Harvest harvest, Consumer<Index.Torrent> found);
    }

    /**
     * What the interface shows. {@code paused} means it is on but holding still, and {@code reason} says why in plain
     * words. {@code bytes} is the room the index takes of the {@code capBytes} it may, {@code queued} how many torrents
     * wait for their description, and {@code perMinute} how many were added in the last minute.
     */
    public record State(boolean on, boolean asked, boolean running, boolean paused, String reason,
                        long torrents, long files, long bytes, long capBytes, int queued, int perMinute) {
        /** For when there is no indexer at all. */
        public static State none(Config config) {
            return new State(false, Settings.on(config, "dhtAsked"), false, false, "", 0, 0, 0, Settings.number(config, "dhtIndexMb") * 1_000_000L, 0, 0);
        }

        public void write(Json j) {
            j.key("dht").object().put("on", on).put("asked", asked).put("running", running).put("paused", paused).put("reason", reason)
                    .put("torrents", torrents).put("files", files).put("bytes", bytes).put("capBytes", capBytes)
                    .put("queued", queued).put("perMinute", perMinute).endObject();
        }
    }

    private static final String BROKEN = "The index file could not be opened. Details are in bytehole.log.";

    private final Config config;
    private final Supplier<Pause.Around> around;
    private final Path file;
    private final Harvest harvest;
    private final Net net;
    private final int port;
    private final Deque<Long> added = new ArrayDeque<>();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "dht-crawler");
        thread.setDaemon(true);
        return thread;
    });
    private Pause.Bound bound;
    /** Opened when it is first needed, so a copy that never builds an index never loads SQLite either. */
    private volatile Index index;
    private volatile String reason = "";
    private volatile boolean running, closed, broken;

    public Indexer(Home home, Config config) {
        this(unpackingInto(home.data().resolve("dht")), config, () -> {
            boolean guard = Settings.on(config, "vpnGuard");
            return new Pause.Around(Schedule.isGentle(config, LocalTime.now(), Windows.idleSeconds()), guard, guard ? Vpn.addresses(Settings.get(config, "vpnName")) : List.of());
        }, (dir, port, harvest, found) -> new Crawler(dir, config, port, harvest, found));
        worker.scheduleWithFixedDelay(this::tick, 1, 1, TimeUnit.SECONDS);
    }

    /** Does nothing by itself: a test calls {@link #tick} when it wants the rules looked at. */
    Indexer(Path dir, Config config, Supplier<Pause.Around> around, NetMaker maker) {
        this.config = config;
        this.around = around;
        this.file = dir.resolve("index.db");
        if (Settings.on(config, "dhtIndex") || Files.exists(file)) open();
        this.harvest = new Harvest(System::currentTimeMillis, this::known);
        this.port = port(config);
        this.net = maker.make(dir, port, harvest, this::found);
    }

    /**
     * SQLite unpacks its Windows library before it can load it, by default into the temporary folder, where antivirus
     * programs and company rules are most likely to refuse a new DLL. The app's own data folder is always writable.
     */
    private static Path unpackingInto(Path dir) {
        if (System.getProperty("org.sqlite.tmpdir") == null && System.getProperty("org.sqlite.lib.path") == null) {
            try {
                System.setProperty("org.sqlite.tmpdir", Files.createDirectories(dir.resolve("native")).toString());
            } catch (IOException e) {
                Log.error("SQLite will unpack into the temporary folder, as " + dir + " cannot be used", e);
            }
        }
        return dir;
    }

    private void open() {
        try {
            index = new Index(file);
        } catch (IOException e) {
            broken = true;
            Log.error("The DHT index is unavailable", e);
        }
    }

    /** A port of its own, kept between runs like the one for downloads, so a router mapping stays valid. */
    private static int port(Config config) {
        int saved = config.number("dhtPort", 0);
        if (saved >= 1024 && saved <= 65535 && saved != config.listenPort()) return saved;
        int port = config.listenPort();
        while (port == config.listenPort()) port = ThreadLocalRandom.current().nextInt(20_000, 49_000);
        config.set("dhtPort", Integer.toString(port));
        return port;
    }

    private boolean known(String hash) {
        Index index = this.index;
        if (index == null || !index.knows(hash)) return false;
        index.seen(hash);
        return true;
    }

    private void found(Index.Torrent torrent) {
        Index index = this.index;
        if (index == null) return;
        index.add(torrent);
        synchronized (added) {
            added.add(System.currentTimeMillis());
        }
    }

    // ---- What the rest of the app asks ----

    public State state() {
        boolean on = Settings.on(config, "dhtIndex");
        Index index = this.index;
        Index.Stats stats = index == null ? new Index.Stats(0, 0, 0) : index.stats();
        String why = on ? reason : "";
        int lately;
        synchronized (added) {
            long minuteAgo = System.currentTimeMillis() - 60_000;
            while (!added.isEmpty() && added.peekFirst() < minuteAgo) added.removeFirst();
            lately = added.size();
        }
        return new State(on, Settings.on(config, "dhtAsked"), on && running, on && !why.isEmpty(), why,
                stats.torrents(), stats.files(), stats.bytes(), Settings.number(config, "dhtIndexMb") * 1_000_000L, harvest.queued(), lately);
    }

    /** The index as a place to search. It answers nothing while the index is off. */
    public Provider provider() { return new DhtProvider(() -> Settings.on(config, "dhtIndex") ? index : null); }

    /** Looks at the settings now rather than at the next tick, so a switch shows its effect at once. */
    public void settingsChanged() {
        if (!closed) worker.execute(this::tick);
    }

    /** Forgets every torrent found so far. */
    public void clear() {
        harvest.forget();
        Index index = this.index;
        if (index != null) index.clear();
        synchronized (added) {
            added.clear();
        }
    }

    @Override
    public void close() {
        closed = true;
        worker.shutdown();
        try {
            if (!worker.awaitTermination(10, TimeUnit.SECONDS)) worker.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        stop();
        Index index = this.index;
        if (index != null) index.close();
    }

    // ---- Once a second ----

    synchronized void tick() {
        try {
            look();
        } catch (RuntimeException e) {
            Log.error("The DHT crawler failed", e);
        }
    }

    private void look() {
        if (closed) return;
        boolean on = Settings.on(config, "dhtIndex");
        if (on && index == null && !broken) open();
        if (index != null) index.cap(Settings.number(config, "dhtIndexMb") * 1_000_000L);
        Pause.Around now = on ? around.get() : null;
        String why = !on ? "" : index == null ? BROKEN : Pause.reason(now);
        if (!on || !why.isEmpty()) {
            stop();
        } else {
            Pause.Bound wanted = Pause.bound(now, port);
            // A VPN that came back with another address, or a guard switched on or off, needs the session tied anew.
            if (net.isOpen() && !wanted.equals(bound)) stop();
            if (!net.isOpen()) net.open(bound = wanted);
            net.tick(Settings.number(config, "dhtFetchPerMinute"));
        }
        running = net.isOpen();
        reason = why;
    }

    private synchronized void stop() {
        if (net.isOpen()) net.close();
        running = false;
    }
}
