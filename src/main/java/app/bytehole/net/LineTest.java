package app.bytehole.net;

import app.bytehole.core.Log;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Measures how fast the internet line itself is, by pulling from Cloudflare's speed test over several connections at
 * once. Torrent speed can then be judged against it.
 */
public final class LineTest {
    public enum State { IDLE, RUNNING, DONE, FAILED }

    private static final URI SOURCE = URI.create("https://speed.cloudflare.com/__down?bytes=250000000");
    private static final int STREAMS = 6;
    private static final long WARM_UP_MILLIS = 1500, MEASURE_MILLIS = 5000;

    private volatile State state = State.IDLE;
    private volatile double mbps;

    public State state() { return state; }

    /** The last result, or 0. */
    public double mbps() { return mbps; }

    public void restore(double saved) {
        if (saved > 0) {
            mbps = saved;
            state = State.DONE;
        }
    }

    /** Measures for a few seconds and returns Mbps, or 0 on failure. */
    public double run() throws InterruptedException {
        state = State.RUNNING;
        double result = 0;
        try {
            result = measure();
            if (result > 0) mbps = result;
        } finally {
            state = result > 0 ? State.DONE : State.FAILED;
        }
        return result;
    }

    private static double measure() throws InterruptedException {
        AtomicLong received = new AtomicLong();
        long end = System.currentTimeMillis() + WARM_UP_MILLIS + MEASURE_MILLIS;
        for (int i = 0; i < STREAMS; i++) Thread.ofVirtual().start(() -> pull(received, end));
        Thread.sleep(WARM_UP_MILLIS);
        long before = received.get(), startNanos = System.nanoTime();
        Thread.sleep(MEASURE_MILLIS);
        double seconds = (System.nanoTime() - startNanos) / 1e9;
        return (received.get() - before) * 8 / 1e6 / seconds;
    }

    private static void pull(AtomicLong received, long end) {
        try {
            HttpURLConnection connection = (HttpURLConnection) SOURCE.toURL().openConnection();
            connection.setConnectTimeout(4000);
            connection.setReadTimeout(4000);
            try (InputStream in = connection.getInputStream()) {
                byte[] buffer = new byte[1 << 16];
                for (int n; System.currentTimeMillis() < end && (n = in.read(buffer)) > 0; ) received.addAndGet(n);
            } finally {
                connection.disconnect();
            }
        } catch (IOException e) {
            Log.info("Line test stream failed: " + e.getMessage());
        }
    }
}
