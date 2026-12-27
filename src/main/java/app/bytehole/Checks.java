package app.bytehole;

import app.bytehole.core.Config;
import app.bytehole.core.Log;
import app.bytehole.engine.Downloads;
import app.bytehole.net.Link;
import app.bytehole.net.LineTest;
import app.bytehole.net.PortCheck;
import app.bytehole.net.WifiTest;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Runs the connection tests, one at a time. Tests that need a quiet connection first hold the downloads: they slow to
 * a trickle, keep every peer, and get their speed back when the test ends, however it ends.
 */
public final class Checks {
    public enum Kind { LINE, WIFI, PORT }

    private static final long SETTLE_MILLIS = 5000;
    private static final double QUIET_BYTES_PER_SECOND = 100_000;

    public final LineTest line = new LineTest();
    public final WifiTest wifi = new WifiTest();
    public final PortCheck port = new PortCheck();

    private final Downloads downloads;
    private final Config config;
    private final Supplier<Link> link;
    private final Consumer<String> say;
    private volatile Kind running;

    public Checks(Downloads downloads, Config config, Supplier<Link> link, Consumer<String> say) {
        this.downloads = downloads;
        this.config = config;
        this.link = link;
        this.say = say;
        line.restore(config.number("lineMbps", 0), config.number("lineUpMbps", 0));
    }

    /** The test that is running now, or null. */
    public Kind running() { return running; }

    /** Starts a test, unless one is running already. */
    public synchronized void start(Kind kind) {
        if (running != null) return;
        running = kind;
        Thread.ofVirtual().name("check").start(() -> {
            try {
                run(kind);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                Log.error("Connection test failed", e);
            } finally {
                running = null;
            }
        });
    }

    private void run(Kind kind) throws InterruptedException {
        // One knock on the port gets in nobody's way, and closing connections for it would only cost peers.
        if (kind == Kind.PORT) {
            port.run(downloads.view().port());
            return;
        }
        downloads.quiet(true);
        try {
            settle();
            if (kind == Kind.WIFI) wifi.run(link.get());
            else measureLine();
        } finally {
            downloads.quiet(false);
        }
    }

    private void settle() throws InterruptedException {
        long deadline = System.nanoTime() + SETTLE_MILLIS * 1_000_000;
        while (System.nanoTime() < deadline
                && downloads.view().liveRate() + downloads.view().uploadRate() > QUIET_BYTES_PER_SECOND) Thread.sleep(100);
    }

    private void measureLine() throws InterruptedException {
        double mbps = line.run();
        if (mbps > 0) {
            config.set("lineMbps", Long.toString(Math.round(mbps)));
            config.set("lineUpMbps", Long.toString(Math.round(line.upMbps())));
        } else {
            say.accept(line.problem());
        }
    }
}
