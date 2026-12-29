package app.bytehole.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import app.bytehole.core.Json;
import app.bytehole.win.Windows;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TunnelTest {
    @TempDir Path dir;

    @Test
    void readsTheAddressAndNothingElse() {
        assertEquals("https://two-calm-words-here.trycloudflare.com",
                Tunnel.address("2026-12-29T20:00:00Z INF |  https://two-calm-words-here.trycloudflare.com          |"));
        assertNull(Tunnel.address("ERR failed to request quick Tunnel: Post \"https://api.trycloudflare.com/tunnel\": EOF"));
        assertNull(Tunnel.address("INF https://bad.trycloudflare.com.example.org"));
    }

    @Test
    void onlyTakesCloudflaresOwnFileWithAChecksum() throws IOException {
        String sum = "ab".repeat(32), url = "https://github.com/cloudflare/cloudflared/releases/download/2026.12.2/cloudflared-windows-amd64.exe";
        String form = "{\"assets\":[{\"name\":\"cloudflared-linux-amd64\"},{\"name\":\"cloudflared-windows-amd64.exe\",\"browser_download_url\":\"%s\",\"digest\":%s}]}";
        assertEquals(new Tunnel.Release(url, sum), Tunnel.release(Json.parse(form.formatted(url, "\"sha256:" + sum + "\""))));
        assertThrows(IOException.class, () -> Tunnel.release(Json.parse(form.formatted(url, "null"))));
        assertThrows(IOException.class, () -> Tunnel.release(Json.parse(form.formatted("https://example.org/x.exe", "\"sha256:" + sum + "\""))));
    }

    /** A stand-in program that prints what cloudflared prints. */
    @Test
    void givesTheAddressOnlyOnceConnectedAndEndsTheProgram() throws Exception {
        assumeFalse(Windows.PRESENT);
        AtomicInteger ready = new AtomicInteger(503);
        HttpServer metrics = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        metrics.createContext("/ready", x -> { x.sendResponseHeaders(ready.get(), -1); x.close(); });
        metrics.start();
        Path script = dir.resolve("cloudflared.sh");
        Files.writeString(script, "echo 'INF |  https://a-b-c.trycloudflare.com  |'\necho 'INF Starting metrics server on 127.0.0.1:%d/metrics'\nexec sleep 60\n"
                .formatted(metrics.getAddress().getPort()));
        Tunnel tunnel = new Tunnel(dir.resolve("tunnel"), List.of("sh", script.toString()));
        try {
            tunnel.start(1);
            Path note = dir.resolve("tunnel/tunnel.pid");
            await(() -> Files.exists(note) && size(note) > 0);
            ProcessHandle program = ProcessHandle.of(Long.parseLong(Files.readString(note))).orElseThrow();
            Thread.sleep(1200);
            assertNull(tunnel.address());
            ready.set(200);
            await(() -> tunnel.address() != null);
            assertEquals("https://a-b-c.trycloudflare.com", tunnel.address());
            assertFalse(tunnel.isFailing());
            tunnel.stop();
            assertNull(tunnel.address());
            assertFalse(program.isAlive());
        } finally {
            tunnel.stop();
            metrics.stop(0);
        }
    }

    @Test
    void saysSoWhenTheProgramDoesNotRun() throws Exception {
        Tunnel tunnel = new Tunnel(dir, List.of(dir.resolve("missing").toString()));
        tunnel.start(1);
        await(tunnel::isFailing);
        assertNull(tunnel.address());
        tunnel.stop();
        assertFalse(tunnel.isFailing());
    }

    private static long size(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0;
        }
    }

    private static void await(BooleanSupplier done) throws InterruptedException {
        for (int i = 0; i < 200 && !done.getAsBoolean(); i++) Thread.sleep(50);
        assertTrue(done.getAsBoolean());
    }
}
