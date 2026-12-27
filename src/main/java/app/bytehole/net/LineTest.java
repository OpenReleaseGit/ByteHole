package app.bytehole.net;

import app.bytehole.core.Log;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLException;

/**
 * Measures how fast the internet line itself is, by pulling from a speed test server over several connections at
 * once, and then pushing to it. Torrent speed can then be judged against it.
 *
 * <p>Every request is small and repeated until the time is up: servers refuse large ones, and a fast line empties
 * any single request long before the measurement ends.
 */
public final class LineTest {
    public enum State { IDLE, RUNNING, DONE, FAILED }

    /** Where to pull from and, when the server takes uploads, where to push to. */
    public record Server(String name, URI down, URI up) {}

    /** How long to let connections get up to speed, and how long to count after that. */
    public record Timing(long warmUpMillis, long measureMillis, long upWarmUpMillis, long upMeasureMillis) {}

    private static final List<Server> SERVERS = List.of(
            new Server("Cloudflare", URI.create("https://speed.cloudflare.com/__down?bytes=25000000"), URI.create("https://speed.cloudflare.com/__up")),
            new Server("Hetzner", URI.create("https://ash-speed.hetzner.com/100MB.bin"), null),
            new Server("OVH", URI.create("https://proof.ovh.net/files/100Mb.dat"), null));
    private static final Timing TIMING = new Timing(1500, 5000, 1000, 3000);
    private static final int STREAMS = 6, UP_STREAMS = 4, UP_BYTES = 8_000_000;
    /** A server that has sent nothing by now will not: the next one gets its turn. */
    private static final long GIVE_UP_MILLIS = 6000;

    private final List<Server> servers;
    private final Timing timing;
    private volatile State state = State.IDLE;
    private volatile double mbps, upMbps;
    private volatile String problem = "";

    public LineTest() { this(SERVERS, TIMING); }

    LineTest(List<Server> servers, Timing timing) {
        this.servers = servers;
        this.timing = timing;
    }

    public State state() { return state; }

    /** The last download result, or 0. */
    public double mbps() { return mbps; }

    /** The last upload result, or 0 when it was not measured. */
    public double upMbps() { return upMbps; }

    /** Why the last run failed, in words for the user, or empty. */
    public String problem() { return problem; }

    public void restore(double saved, double savedUp) {
        if (saved > 0) {
            mbps = saved;
            upMbps = Math.max(0, savedUp);
            state = State.DONE;
        }
    }

    /** Measures for a few seconds and returns the download speed in Mbps, or 0 on failure. */
    public double run() throws InterruptedException {
        state = State.RUNNING;
        problem = "";
        double result = 0;
        try {
            String why = "";
            for (Server server : servers) {
                Run down = new Run();
                result = measure(down, timing.warmUpMillis(), timing.measureMillis(), STREAMS, end -> pull(server.down(), down, end));
                if (result > 0) {
                    mbps = result;
                    upMbps = 0;
                    if (server.up() != null) {
                        Run up = new Run();
                        upMbps = measure(up, timing.upWarmUpMillis(), timing.upMeasureMillis(), UP_STREAMS, end -> push(server.up(), up, end));
                    }
                    break;
                }
                Log.info("Speed test at " + server.name() + " failed: " + down.why.get());
                // The first server is the one that matters to the user: its reason is the one to show.
                if (why.isEmpty() && down.why.get() != null) why = down.why.get();
            }
            if (result <= 0) problem = why.isEmpty() ? NO_ANSWER : why;
        } finally {
            state = result > 0 ? State.DONE : State.FAILED;
        }
        return result;
    }

    private static final String NO_ANSWER = "The speed test servers did not answer. Try again in a minute.";

    /** What the streams of one measurement share. */
    private static final class Run {
        final AtomicLong bytes = new AtomicLong();
        final AtomicInteger finished = new AtomicInteger();
        final AtomicReference<String> why = new AtomicReference<>();
    }

    @FunctionalInterface
    private interface Stream { void run(long endMillis); }

    /** Mbps over the measuring time, after the warm-up. 0 when nothing moved. */
    private static double measure(Run run, long warmUpMillis, long measureMillis, int streams, Stream stream) throws InterruptedException {
        long start = System.currentTimeMillis(), end = start + warmUpMillis + measureMillis;
        for (int i = 0; i < streams; i++) {
            Thread.ofVirtual().start(() -> {
                try {
                    stream.run(end);
                } finally {
                    run.finished.incrementAndGet();
                }
            });
        }
        // Waits for the first bytes rather than the clock alone, so that a refusal is noticed at once.
        while (System.currentTimeMillis() < start + warmUpMillis || run.bytes.get() == 0) {
            if (run.finished.get() == streams && run.bytes.get() == 0) return 0;
            if (System.currentTimeMillis() > start + Math.min(GIVE_UP_MILLIS, warmUpMillis + measureMillis)) return 0;
            Thread.sleep(20);
        }
        long before = run.bytes.get(), startNanos = System.nanoTime();
        while (System.currentTimeMillis() < end && run.finished.get() < streams) Thread.sleep(20);
        double seconds = (System.nanoTime() - startNanos) / 1e9;
        return seconds < 0.05 ? 0 : (run.bytes.get() - before) * 8 / 1e6 / seconds;
    }

    private static void pull(URI source, Run run, long end) {
        byte[] buffer = new byte[1 << 16];
        try {
            while (System.currentTimeMillis() < end) {
                HttpURLConnection connection = open(source);
                try {
                    int status = connection.getResponseCode();
                    if (status != 200) {
                        run.why.compareAndSet(null, refused(status));
                        return;
                    }
                    try (InputStream in = connection.getInputStream()) {
                        long got = 0;
                        for (int n; System.currentTimeMillis() < end && (n = in.read(buffer)) > 0; got += n) run.bytes.addAndGet(n);
                        if (got == 0) {
                            run.why.compareAndSet(null, "The speed test server sent nothing. Try again in a minute.");
                            return;
                        }
                    }
                } finally {
                    connection.disconnect();
                }
            }
        } catch (IOException e) {
            run.why.compareAndSet(null, worded(e));
        }
    }

    private static void push(URI target, Run run, long end) {
        byte[] block = new byte[1 << 15];
        try {
            while (System.currentTimeMillis() < end) {
                HttpURLConnection connection = open(target);
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(UP_BYTES);
                connection.setRequestProperty("Content-Type", "application/octet-stream");
                try {
                    boolean whole = true;
                    try (OutputStream out = connection.getOutputStream()) {
                        for (int sent = 0; sent < UP_BYTES; sent += block.length) {
                            if (System.currentTimeMillis() >= end) {
                                whole = false;
                                break;
                            }
                            int n = Math.min(block.length, UP_BYTES - sent);
                            out.write(block, 0, n);
                            run.bytes.addAndGet(n);
                        }
                    } catch (IOException e) {
                        // Closing a request that was cut short on purpose always complains.
                        if (whole) throw e;
                    }
                    if (!whole) return;
                    if (connection.getResponseCode() / 100 != 2) return;
                } finally {
                    connection.disconnect();
                }
            }
        } catch (IOException e) {
            Log.info("Upload test stream failed: " + e);
        }
    }

    private static HttpURLConnection open(URI address) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) address.toURL().openConnection();
        connection.setConnectTimeout(4000);
        connection.setReadTimeout(4000);
        connection.setUseCaches(false);
        connection.setRequestProperty("User-Agent", "ByteHole");
        connection.setRequestProperty("Accept-Encoding", "identity");
        return connection;
    }

    private static String refused(int status) {
        return "The speed test server refused the request (error " + status + "). Try again in a minute.";
    }

    /** Why a stream broke, in words that say where to look. */
    static String worded(IOException e) {
        if (e instanceof UnknownHostException || e instanceof NoRouteToHostException) {
            return "This PC could not find the speed test server. Check that the internet works.";
        }
        if (e instanceof ConnectException) return "The speed test server could not be reached. A firewall or VPN may be in the way.";
        if (e instanceof SocketTimeoutException) return "The speed test server took too long to answer. Try again in a minute.";
        if (e instanceof SSLException) return "The secure connection to the speed test server failed. Check this PC's date and time.";
        return NO_ANSWER;
    }
}
