package app.bytehole;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Config;
import app.bytehole.core.Home;
import app.bytehole.core.Json;
import app.bytehole.web.Server;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises Server's /api/providers, /api/provider-make (with userAgent), and /api/provider-browser-signin endpoints. */
class ProvidersApiTest {
    @TempDir Path dir;
    private HttpServer mockBridge;
    private HttpServer mockSite;
    private Server server;
    private Autopilot autopilot;

    @AfterEach
    void cleanUp() {
        System.clearProperty("bytehole.bridge.url");
        System.clearProperty("bytehole.bridge.token");
        if (server != null) {
            try { server.close(); } catch (NullPointerException ignored) { /* Downloads is null in this unit test. */ }
        }
        if (autopilot != null) autopilot.close();
        if (mockBridge != null) mockBridge.stop(0);
        if (mockSite != null) mockSite.stop(0);
    }

    @Test
    void providerEndpointsExposeBridgeFlagAcceptUserAgentAndRunBrowserSignIn() throws Exception {
        String token = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
        String expectedUA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) EdgeBridge/134.0";

        mockBridge = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        mockBridge.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        mockBridge.createContext("/", x -> {
            if (!("Bearer " + token).equals(x.getRequestHeaders().getFirst("Authorization"))) {
                x.sendResponseHeaders(403, -1);
                x.close();
                return;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> req = (Map<String, Object>) Json.parse(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out;
            if ("/fetch".equals(x.getRequestURI().getPath())) {
                String target = String.valueOf(req.get("url"));
                URI targetUri = URI.create(target);
                String bodyText;
                String ct = "text/html; charset=utf-8";
                if ("/dl.php".equals(targetUri.getPath())) {
                    bodyText = "d4:infod4:name1:aee";
                    ct = "application/x-bittorrent";
                } else if ("/search".equals(targetUri.getPath())) {
                    String row = String.valueOf(targetUri.getRawQuery()).toLowerCase().contains("linux")
                            ? "<tr><td><a href='/t/1'>Linux Debian ISO</a> <a href='/dl.php?t=1'>DL</a></td><td>1.0 GB</td><td>10</td><td>1</td></tr>"
                            : "";
                    bodyText = "<a href='/logout'>Log out</a><table><tr><th>Name</th><th>Size</th><th>S</th><th>L</th></tr>" + row + "</table>";
                } else {
                    bodyText = "<head><meta property='og:site_name' content='BridgeSite'><title>BridgeSite</title></head><a href='/logout'>Log out</a><form action='/search' method='get'><input name='q'><input type='submit' value='Go'></form>";
                }
                out = new Json().object()
                        .put("status", 200)
                        .put("url", target)
                        .put("bodyBase64", java.util.Base64.getEncoder().encodeToString(bodyText.getBytes(StandardCharsets.UTF_8)))
                        .key("headers").object().put("content-type", ct).endObject()
                        .key("cookies").array()
                        .object().put("name", "sid").put("value", "from_bridge").put("domain", "127.0.0.1").put("path", "/").endObject()
                        .endArray()
                        .put("userAgent", expectedUA)
                        .endObject().toString().getBytes(StandardCharsets.UTF_8);
            } else {
                out = new Json().object()
                        .put("url", "http://127.0.0.1/")
                        .put("cookieHeader", "sid=from_bridge; cf_clearance=cf_ok")
                        .put("userAgent", expectedUA)
                        .endObject().toString().getBytes(StandardCharsets.UTF_8);
            }
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(200, out.length);
            x.getResponseBody().write(out);
            x.close();
        });
        mockBridge.start();

        mockSite = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        mockSite.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        mockSite.createContext("/", x -> {
            boolean ok = expectedUA.equals(x.getRequestHeaders().getFirst("User-Agent"))
                    && String.valueOf(x.getRequestHeaders().getFirst("Cookie")).contains("sid=from_bridge");
            String body = switch (x.getRequestURI().getPath()) {
                case "/" -> ok
                        ? "<head><meta property='og:site_name' content='BridgeSite'><title>BridgeSite</title></head><a href='/logout'>Log out</a><form action='/search' method='get'><input name='q'><input type='submit' value='Go'></form>"
                        : "<html><title>Just a moment...</title></html>";
                case "/search" -> ok
                        ? "<a href='/logout'>Log out</a><table><tr><th>Name</th><th>Size</th><th>S</th><th>L</th></tr>"
                                + (String.valueOf(x.getRequestURI().getRawQuery()).toLowerCase().contains("linux")
                                        ? "<tr><td><a href='/t/1'>Linux Debian ISO</a> <a href='/dl.php?t=1'>DL</a></td><td>1.0 GB</td><td>10</td><td>1</td></tr>"
                                        : "")
                                + "</table>"
                        : "<html><title>Just a moment...</title></html>";
                case "/dl.php" -> ok ? "d4:infod4:name1:aee" : "<html><title>Just a moment...</title></html>";
                default -> "";
            };
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            if (!ok) x.getResponseHeaders().set("cf-mitigated", "challenge");
            x.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            x.sendResponseHeaders(ok ? 200 : 403, bytes.length);
            x.getResponseBody().write(bytes);
            x.close();
        });
        mockSite.start();

        System.setProperty("bytehole.bridge.url", "http://127.0.0.1:" + mockBridge.getAddress().getPort());
        System.setProperty("bytehole.bridge.token", token);

        Home home = Home.at(dir.resolve("home"));
        Config config = new Config(home.config());
        config.set("providerGapMs", "0");
        autopilot = new Autopilot(home, config, null);
        server = new Server(null, config, home, autopilot);

        String url = server.url();
        String key = url.substring(url.indexOf("?k=") + 3);
        String origin = url.substring(0, url.indexOf("/?k="));
        HttpClient client = HttpClient.newHttpClient();

        // 1. /api/providers exposes browserSignIn=true and includes rutracker.
        HttpResponse<String> listed = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/providers"))
                .header("Cookie", "bytehole=" + key)
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, listed.statusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> listedJson = (Map<String, Object>) Json.parse(listed.body());
        assertEquals(Boolean.TRUE, listedJson.get("browserSignIn"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> provs = (List<Map<String, Object>>) listedJson.get("providers");
        assertTrue(provs.stream().anyMatch(p -> "rutracker".equals(p.get("id"))), "rutracker should appear in /api/providers");

        // 2. /api/provider-browser-signin rejects requests without X-ByteHole header.
        String siteUrl = "http://127.0.0.1:" + mockSite.getAddress().getPort() + "/";
        HttpResponse<String> missingHeader = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/provider-browser-signin"))
                .header("Cookie", "bytehole=" + key)
                .POST(HttpRequest.BodyPublishers.ofString(new Json().object().put("address", siteUrl).endObject().toString()))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(404, missingHeader.statusCode());

        // 3. /api/provider-browser-signin returns captured cookie + userAgent.
        HttpResponse<String> signIn = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/provider-browser-signin"))
                .header("Cookie", "bytehole=" + key)
                .header("X-ByteHole", "1")
                .POST(HttpRequest.BodyPublishers.ofString(new Json().object().put("address", siteUrl).endObject().toString()))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, signIn.statusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> signInJson = (Map<String, Object>) Json.parse(signIn.body());
        assertEquals(Boolean.TRUE, signInJson.get("ok"), signIn.body());
        assertEquals("sid=from_bridge; cf_clearance=cf_ok", signInJson.get("cookie"));
        assertEquals(expectedUA, signInJson.get("userAgent"));
        assertEquals("Signed in with browser for 127.0.0.1.", autopilot.pollNotice());

        // 4. /api/provider-make accepts cookie + userAgent and adds the site cleanly.
        HttpResponse<String> made = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/provider-make"))
                .header("Cookie", "bytehole=" + key)
                .header("X-ByteHole", "1")
                .POST(HttpRequest.BodyPublishers.ofString(new Json().object()
                        .put("address", siteUrl)
                        .put("cookie", String.valueOf(signInJson.get("cookie")))
                        .put("userAgent", String.valueOf(signInJson.get("userAgent")))
                        .endObject().toString()))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, made.statusCode(), made.body());
        String notice = autopilot.pollNotice();
        assertTrue(notice != null && notice.contains("BridgeSite"), String.valueOf(notice));

        HttpResponse<String> listedAfter = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/providers"))
                .header("Cookie", "bytehole=" + key)
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, listedAfter.statusCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> afterJson = (Map<String, Object>) Json.parse(listedAfter.body());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> provsAfter = (List<Map<String, Object>>) afterJson.get("providers");
        assertTrue(provsAfter.stream().anyMatch(p -> Boolean.TRUE.equals(p.get("own")) && "BridgeSite".equals(p.get("name"))),
                listedAfter.body());
        assertFalse(provsAfter.isEmpty());

        // 5. /api/thumb rejects unauthenticated requests and out-of-range search/n indices safely (no SSRF).
        HttpResponse<byte[]> thumbNoCookie = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/thumb?search=0&n=0"))
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(403, thumbNoCookie.statusCode());

        HttpResponse<byte[]> thumbBadIndex = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/thumb?search=999&n=0"))
                .header("Cookie", "bytehole=" + key)
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(404, thumbBadIndex.statusCode());

        HttpResponse<byte[]> thumbNegative = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/thumb?search=0&n=-1"))
                .header("Cookie", "bytehole=" + key)
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(404, thumbNegative.statusCode());

        for (String place : new String[] {"search=0&n=0&i=0", "search=999&n=0&i=x"}) {
            HttpRequest.Builder picture = HttpRequest.newBuilder(URI.create(origin + "/api/post-image?" + place));
            assertEquals(403, client.send(picture.build(), HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(404, client.send(picture.header("Cookie", "bytehole=" + key).build(), HttpResponse.BodyHandlers.discarding()).statusCode());
        }

        // 6. /api/providers exposes Python runtime info and /api/plugin-install-file installs + lists + removes a plugin.
        @SuppressWarnings("unchecked")
        Map<String, Object> py = (Map<String, Object>) afterJson.get("python");
        assertEquals(Boolean.TRUE, py.get("available"), listedAfter.body());
        String pyPlugin = """
                from novaprinter import prettyPrinter
                class api_plug(object):
                    url = 'https://example.org'
                    name = 'API Plug'
                    supported_categories = {'all': '0', 'movies': '1'}
                    def search(self, what, cat='all'):
                        prettyPrinter({'link': 'magnet:?xt=urn:btih:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb', 'name': what, 'size': '50 MB', 'seeds': 4, 'leech': 1, 'engine_url': self.url})
                """;
        HttpResponse<String> plugInstalled = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/plugin-install-file?name=api_plug.py"))
                .header("Cookie", "bytehole=" + key)
                .header("X-ByteHole", "1")
                .POST(HttpRequest.BodyPublishers.ofString(pyPlugin))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, plugInstalled.statusCode(), plugInstalled.body());

        HttpResponse<String> withPlug = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/providers"))
                .header("Cookie", "bytehole=" + key)
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(withPlug.body().contains("API Plug"), withPlug.body());

        HttpResponse<String> plugRemoved = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/plugin-remove?id=api_plug"))
                .header("Cookie", "bytehole=" + key)
                .header("X-ByteHole", "1")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, plugRemoved.statusCode());

        // 7. /api/update returns current version and status JSON.
        HttpResponse<String> updateResp = client.send(HttpRequest.newBuilder(URI.create(origin + "/api/update"))
                .header("Cookie", "bytehole=" + key)
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, updateResp.statusCode());
        assertTrue(updateResp.body().contains("\"version\""), updateResp.body());
        assertTrue(updateResp.body().contains("\"state\":\"idle\""), updateResp.body());
    }
}
