package app.bytehole;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Config;
import app.bytehole.core.Home;
import app.bytehole.core.Json;
import app.bytehole.core.Settings;
import app.bytehole.dht.Indexer;
import app.bytehole.engine.Downloads;
import app.bytehole.engine.SessionView;
import app.bytehole.web.Server;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the interface is told about the DHT index and what it may ask for. The VPN guard is on with an adapter that does
 * not exist, so turning the index on here never reaches the network: it has to stay paused and say why.
 */
class DhtApiTest {
    @TempDir Path dir;
    private final HttpClient client = HttpClient.newHttpClient();
    private final Downloads downloads = (Downloads) Proxy.newProxyInstance(Downloads.class.getClassLoader(), new Class<?>[] {Downloads.class},
            (p, method, args) -> method.getName().equals("view") ? SessionView.EMPTY : null);
    private Config config;
    private Home home;
    private Autopilot autopilot;
    private Indexer indexer;
    private Server server;

    @BeforeEach
    void start() throws Exception {
        // Otherwise the indexer has SQLite unpack into its data folder, which here is gone when the test is over.
        if (System.getProperty("org.sqlite.tmpdir") == null) System.setProperty("org.sqlite.tmpdir", System.getProperty("java.io.tmpdir"));
        home = Home.at(dir.resolve("home"));
        config = new Config(home.config());
        Settings.set(config, "vpnGuard", "true");
        Settings.set(config, "vpnName", "No Such Adapter");
        autopilot = new Autopilot(home, config, null);
    }

    @AfterEach
    void stop() {
        if (server != null) server.close();
        if (indexer != null) indexer.close();
        autopilot.close();
    }

    private int post(String command) throws Exception {
        String url = server.url(), key = url.substring(url.indexOf("?k=") + 3);
        return client.send(HttpRequest.newBuilder(URI.create(url.substring(0, url.indexOf("/?k=")) + "/api/" + command))
                .header("Cookie", "bytehole=" + key).header("X-ByteHole", "1")
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> dht() throws Exception {
        String url = server.url(), key = url.substring(url.indexOf("?k=") + 3);
        HttpResponse<String> state = client.send(HttpRequest.newBuilder(URI.create(url.substring(0, url.indexOf("/?k=")) + "/api/state"))
                .header("Cookie", "bytehole=" + key).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, state.statusCode());
        return (Map<String, Object>) ((Map<String, Object>) Json.parse(state.body())).get("dht");
    }

    private static long number(Map<String, Object> dht, String key) { return ((Number) dht.get(key)).longValue(); }

    @Test
    void tellsTheInterfaceAboutTheIndexAndTakesTheUsersChoice() throws Exception {
        indexer = new Indexer(home, config);
        server = new Server(downloads, config, home, autopilot, indexer);

        Map<String, Object> dht = dht();
        assertEquals(List.of("on", "asked", "running", "paused", "reason", "torrents", "files", "bytes", "capBytes", "queued", "perMinute"), List.copyOf(dht.keySet()));
        assertEquals(Boolean.FALSE, dht.get("on"), "off until the user says otherwise");
        assertEquals(Boolean.FALSE, dht.get("asked"));
        assertEquals(Boolean.FALSE, dht.get("running"));
        assertEquals(Boolean.FALSE, dht.get("paused"));
        assertEquals("", dht.get("reason"));
        assertEquals(0, number(dht, "torrents") + number(dht, "files") + number(dht, "bytes") + number(dht, "queued") + number(dht, "perMinute"));
        assertEquals(512_000_000L, number(dht, "capBytes"));

        assertEquals(200, post("dht-choose?on=1"));
        assertTrue(Settings.on(config, "dhtIndex") && Settings.on(config, "dhtAsked"));
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!Boolean.TRUE.equals(dht().get("paused")) && System.nanoTime() < deadline) Thread.sleep(50);
        dht = dht();
        assertEquals(Boolean.TRUE, dht.get("on"));
        assertEquals(Boolean.TRUE, dht.get("asked"));
        assertEquals(Boolean.TRUE, dht.get("paused"));
        assertEquals(Boolean.FALSE, dht.get("running"), "the VPN guard is on and there is no VPN");
        assertEquals("Paused because your VPN is off. Nothing is sent until it is back.", dht.get("reason"));

        assertEquals(200, post("set?key=dhtIndexMb&value=64"));
        assertEquals(64_000_000L, number(dht(), "capBytes"));
        assertEquals(400, post("set?key=dhtIndexMb&value=12"), "below what is allowed");
        assertEquals(400, post("set?key=dhtFetchPerMinute&value=1000"));
        assertEquals(200, post("set?key=dhtFetchPerMinute&value=240"));
        assertEquals(200, post("dht-clear"));

        assertEquals(200, post("dht-choose?on=0"));
        dht = dht();
        assertEquals(Boolean.FALSE, dht.get("on"));
        assertEquals(Boolean.TRUE, dht.get("asked"), "not asked a second time");
        assertEquals(Boolean.FALSE, dht.get("paused"));
        assertEquals("", dht.get("reason"));
    }

    @Test
    void aCopyWithoutAnIndexSaysSoAndStillRemembersTheAnswer() throws Exception {
        server = new Server(downloads, config, home, autopilot);

        Map<String, Object> dht = dht();
        assertEquals(Boolean.FALSE, dht.get("on"));
        assertEquals(Boolean.FALSE, dht.get("asked"));
        assertEquals(400, post("dht-clear"));
        assertEquals(200, post("dht-choose?on=0"));
        assertEquals(Boolean.TRUE, dht().get("asked"));
        assertFalse(Settings.on(config, "dhtIndex"));
    }
}
