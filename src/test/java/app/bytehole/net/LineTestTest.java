package app.bytehole.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Runs the speed test against a stand-in for the test servers. */
class LineTestTest {
    private static final LineTest.Timing QUICK = new LineTest.Timing(150, 400, 100, 300);
    private static final int BODY = 300_000;

    private HttpServer server;
    private final AtomicInteger downloads = new AtomicInteger();
    private final AtomicLong uploaded = new AtomicLong();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/refuses", exchange -> {
            exchange.sendResponseHeaders(403, 1);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write('0');
            }
        });
        server.createContext("/down", exchange -> {
            downloads.incrementAndGet();
            exchange.sendResponseHeaders(200, BODY);
            try (OutputStream out = exchange.getResponseBody()) {
                byte[] block = new byte[10_000];
                for (int sent = 0; sent < BODY; sent += block.length) {
                    out.write(block);
                    out.flush();
                    Thread.sleep(2);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.createContext("/up", exchange -> {
            try (InputStream in = exchange.getRequestBody()) {
                byte[] block = new byte[1 << 15];
                for (int n; (n = in.read(block)) > 0; ) uploaded.addAndGet(n);
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    private URI at(String path) { return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path); }

    @Test
    void asksAgainAndAgainAndMeasuresBothWays() throws Exception {
        LineTest test = new LineTest(List.of(new LineTest.Server("local", at("/down"), at("/up"))), QUICK);
        double mbps = test.run();
        assertTrue(mbps > 0, "download speed: " + mbps);
        assertEquals(LineTest.State.DONE, test.state());
        assertEquals("", test.problem());
        // One request is far too small to last the whole measurement.
        assertTrue(downloads.get() > 6, "requests: " + downloads.get());
        assertTrue(test.upMbps() > 0, "upload speed: " + test.upMbps());
        assertTrue(uploaded.get() > 0);
    }

    @Test
    void goesToTheNextServerWhenOneRefuses() throws Exception {
        LineTest test = new LineTest(List.of(new LineTest.Server("strict", at("/refuses"), null), new LineTest.Server("local", at("/down"), null)), QUICK);
        assertTrue(test.run() > 0);
        assertEquals(LineTest.State.DONE, test.state());
        assertEquals(0, test.upMbps());
    }

    @Test
    void saysWhyWhenEveryServerFails() throws Exception {
        LineTest refused = new LineTest(List.of(new LineTest.Server("strict", at("/refuses"), null)), QUICK);
        assertEquals(0, refused.run());
        assertEquals(LineTest.State.FAILED, refused.state());
        assertTrue(refused.problem().contains("refused") && refused.problem().contains("403"), refused.problem());

        int closed;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closed = socket.getLocalPort();
        }
        LineTest unreachable = new LineTest(List.of(new LineTest.Server("gone", URI.create("http://127.0.0.1:" + closed + "/down"), null)), QUICK);
        assertEquals(0, unreachable.run());
        assertTrue(unreachable.problem().contains("could not be reached"), unreachable.problem());
    }

    @Test
    void keepsTheLastGoodResultAfterAFailure() throws Exception {
        LineTest test = new LineTest(List.of(new LineTest.Server("strict", at("/refuses"), null)), QUICK);
        test.restore(940, 38);
        assertEquals(LineTest.State.DONE, test.state());
        test.run();
        assertEquals(LineTest.State.FAILED, test.state());
        assertEquals(940, test.mbps());
        assertEquals(38, test.upMbps());
    }
}
