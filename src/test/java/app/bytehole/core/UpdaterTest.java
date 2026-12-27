package app.bytehole.core;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class UpdaterTest {

    @Test
    void comparesSemverVersionsAccurately() {
        assertTrue(Updater.newer("2.12.0", "2.11.1"));
        assertTrue(Updater.newer("v2.12.1", "2.12.0"));
        assertTrue(Updater.newer("3.0.0", "2.99.99"));
        assertFalse(Updater.newer("2.12.0", "2.12.0"));
        assertFalse(Updater.newer("2.11.9", "2.12.0"));
        assertFalse(Updater.newer("invalid", "2.12.0"));
    }

    @Test
    void checksGithubReleasesDownloadsVerifiesSha256AndRespectsActiveDownloads(@TempDir Path dir) throws Exception {
        byte[] fakeExe = "MZ-fake-bytehole-setup-binary-payload-2.13.0".getBytes(StandardCharsets.UTF_8);
        String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(fakeExe));

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        try {
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/releases", ex -> {
                String json = """
                        [
                          {
                            "tag_name": "v2.14.0",
                            "draft": true,
                            "prerelease": false,
                            "body": "Draft release should be skipped",
                            "assets": [{"name": "ByteHole-Setup.exe", "size": %d, "browser_download_url": "%s/dl/2.14.0/ByteHole-Setup.exe"}]
                          },
                          {
                            "tag_name": "v2.13.0",
                            "draft": false,
                            "prerelease": false,
                            "published_at": "2026-12-26T20:00:00Z",
                            "body": "## Added\\n- Python plugins\\n- In-app updater",
                            "assets": [{
                              "name": "ByteHole-Setup.exe",
                              "size": %d,
                              "digest": "sha256:%s",
                              "browser_download_url": "%s/dl/2.13.0/ByteHole-Setup.exe"
                            }]
                          }
                        ]
                        """.formatted(fakeExe.length, origin, fakeExe.length, sha256, origin);
                byte[] out = json.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            server.createContext("/dl/2.13.0/ByteHole-Setup.exe", ex -> {
                ex.getResponseHeaders().add("Content-Length", String.valueOf(fakeExe.length));
                ex.sendResponseHeaders(200, fakeExe.length);
                ex.getResponseBody().write(fakeExe);
                ex.close();
            });
            server.start();

            AtomicInteger activeDownloads = new AtomicInteger(2);
            AtomicReference<Path> launched = new AtomicReference<>();

            try (Updater updater = new Updater(
                    dir.resolve("update"),
                    true,
                    "2.12.0",
                    origin + "/releases",
                    origin + "/main/pom.xml",
                    origin + "/main/ByteHole-Setup.exe",
                    activeDownloads::get,
                    launched::set)) {

                Updater.Snapshot afterCheck = updater.check();
                assertNotNull(afterCheck.latest());
                assertEquals("2.13.0", afterCheck.latest().version());
                assertEquals("release", afterCheck.latest().source());
                assertTrue(afterCheck.latest().notes().contains("Python plugins"));

                updater.download();
                // Wait briefly for virtual-thread download completion
                long deadline = System.currentTimeMillis() + 5000;
                while (!"ready".equals(updater.status().state()) && System.currentTimeMillis() < deadline) {
                    Thread.sleep(25);
                }
                assertEquals("ready", updater.status().state(), "error=" + updater.status().error());
                assertEquals(fakeExe.length, updater.status().done());

                // With 2 active downloads, non-forced install holds cleanly instead of launching
                Map<String, Object> held = updater.installNow(false);
                assertEquals(false, held.get("restarting"));
                assertEquals(2, held.get("holding"));
                assertNull(launched.get());

                // Forced install launches the verified staged installer after the 500ms response flush delay
                Map<String, Object> forced = updater.installNow(true);
                assertEquals(true, forced.get("restarting"));
                long launchDeadline = System.currentTimeMillis() + 3000;
                while (launched.get() == null && System.currentTimeMillis() < launchDeadline) {
                    Thread.sleep(25);
                }
                assertNotNull(launched.get());
                assertTrue(Files.isRegularFile(launched.get()));
                assertArrayEquals(fakeExe, Files.readAllBytes(launched.get()));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fallsBackToMainBranchWhenNoNewerGithubReleaseExists(@TempDir Path dir) throws Exception {
        byte[] mainExe = "MZ-main-branch-setup-exe".getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        try {
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/releases", ex -> {
                byte[] out = "[]".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            server.createContext("/main/pom.xml", ex -> {
                byte[] out = "<project><version>2.13.5</version></project>".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            server.createContext("/main/ByteHole-Setup.exe", ex -> {
                ex.getResponseHeaders().add("Content-Length", String.valueOf(mainExe.length));
                if ("HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
                    ex.sendResponseHeaders(200, -1);
                } else {
                    ex.sendResponseHeaders(200, mainExe.length);
                    ex.getResponseBody().write(mainExe);
                }
                ex.close();
            });
            server.start();

            try (Updater updater = new Updater(
                    dir.resolve("update"),
                    true,
                    "2.12.0",
                    origin + "/releases",
                    origin + "/main/pom.xml",
                    origin + "/main/ByteHole-Setup.exe",
                    () -> 0,
                    p -> {})) {
                Updater.Snapshot snap = updater.check();
                assertNotNull(snap.latest());
                assertEquals("2.13.5", snap.latest().version());
                assertEquals("main", snap.latest().source());
                assertEquals(mainExe.length, snap.latest().size());
                assertTrue(updater.toJson().contains("\"main\""));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsDownloadWhenSha256Mismatches(@TempDir Path dir) throws Exception {
        byte[] badBytes = "corrupted-payload".getBytes(StandardCharsets.UTF_8);
        String wrongSha = "0".repeat(64);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        try {
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/releases", ex -> {
                String json = """
                        [{"tag_name":"v2.13.0","draft":false,"prerelease":false,"assets":[
                          {"name":"ByteHole-Setup.exe","size":%d,"digest":"sha256:%s","browser_download_url":"%s/bad.exe"}
                        ]}]
                        """.formatted(badBytes.length, wrongSha, origin);
                byte[] out = json.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            server.createContext("/bad.exe", ex -> {
                ex.sendResponseHeaders(200, badBytes.length);
                ex.getResponseBody().write(badBytes);
                ex.close();
            });
            server.start();

            try (Updater updater = new Updater(dir.resolve("update"), true, "2.12.0", origin + "/releases", origin + "/pom.xml", origin + "/main.exe", () -> 0, p -> {})) {
                updater.check();
                updater.download();
                long deadline = System.currentTimeMillis() + 5000;
                while ("downloading".equals(updater.status().state()) && System.currentTimeMillis() < deadline) {
                    Thread.sleep(25);
                }
                assertEquals("idle", updater.status().state());
                assertTrue(updater.status().error().toLowerCase().contains("checksum"), updater.status().error());
            }
        } finally {
            server.stop(0);
        }
    }
}
