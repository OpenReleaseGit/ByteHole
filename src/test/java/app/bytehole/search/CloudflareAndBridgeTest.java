package app.bytehole.search;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Config;
import app.bytehole.core.Json;
import app.bytehole.net.Search.Result;
import app.bytehole.net.Web;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Covers Cloudflare challenge detection, header preservation, Cookie + User-Agent pairing,
 * SiteMaker encoding/Russian/dl.php heuristics, rutracker.yml parsing, and the loopback WebView2 bridge.
 */
class CloudflareAndBridgeTest {
    private static final Charset WIN1251 = Charset.forName("windows-1251");
    private static final Duration LONG = Duration.ofSeconds(20);
    private static final byte[] BINARY_TORRENT = new byte[] {
            'd', '4', ':', 'i', 'n', 'f', 'o', 'd', '4', ':', 'n', 'a', 'm', 'e', '4', ':',
            (byte) 0xD0, (byte) 0xA2, (byte) 0xFF, (byte) 0x80, 'e', 'e'
    };

    @TempDir Path dir;
    private Config config;
    private final List<HttpServer> servers = new CopyOnWriteArrayList<>();

    @BeforeEach
    void init() throws IOException {
        config = new Config(dir.resolve("settings.properties"));
        config.set("providerGapMs", "0");
    }

    @AfterEach
    void tearDown() {
        for (HttpServer s : servers) s.stop(0);
        servers.clear();
    }

    private HttpServer startServer(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        s.createContext("/", handler);
        s.start();
        servers.add(s);
        return s;
    }

    private static String urlOf(HttpServer s) {
        return "http://127.0.0.1:" + s.getAddress().getPort() + "/";
    }

    private static void send(HttpExchange x, int status, String contentType, byte[] body) throws IOException {
        if (contentType != null) x.getResponseHeaders().set("Content-Type", contentType);
        x.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) x.getResponseBody().write(body);
        x.close();
    }

    @Test
    void browserPreservesHeadersDetectsChallengesAndDoesNotRateLimitCloudflare503() throws Exception {
        List<String> seenUA = new CopyOnWriteArrayList<>();
        List<String> seenAccept = new CopyOnWriteArrayList<>();
        List<String> seenLang = new CopyOnWriteArrayList<>();
        AtomicInteger cf503Hits = new AtomicInteger();

        HttpServer site = startServer(x -> {
            seenUA.add(String.valueOf(x.getRequestHeaders().getFirst("User-Agent")));
            seenAccept.add(String.valueOf(x.getRequestHeaders().getFirst("Accept")));
            seenLang.add(String.valueOf(x.getRequestHeaders().getFirst("Accept-Language")));
            switch (x.getRequestURI().getPath()) {
                case "/cf-header" -> {
                    x.getResponseHeaders().set("cf-mitigated", "challenge");
                    x.getResponseHeaders().set("Server", "cloudflare");
                    x.getResponseHeaders().set("Refresh", "5; url=/cf-header");
                    send(x, 403, "text/html; charset=windows-1251", "<html><title>Just a moment...</title></html>".getBytes(WIN1251));
                }
                case "/cf-503" -> {
                    cf503Hits.incrementAndGet();
                    x.getResponseHeaders().set("Server", "cloudflare");
                    send(x, 503, "text/html; charset=utf-8",
                            "<html><title>Just a moment...</title><div id='challenge-error-text'>Enable JavaScript and cookies to continue</div></html>".getBytes(StandardCharsets.UTF_8));
                }
                case "/plain-503" -> send(x, 503, "text/plain", "Service temporarily overloaded".getBytes(StandardCharsets.UTF_8));
                case "/ok" -> send(x, 200, "text/html; charset=utf-8", "<p>hello</p>".getBytes(StandardCharsets.UTF_8));
                default -> send(x, 404, "text/plain", new byte[0]);
            }
        });

        Browser browser = new Browser(new Limits(config), 0, WebBridge.NONE);
        Browser.Page cf403 = browser.send(URI.create(urlOf(site) + "cf-header"), null, Map.of());
        assertEquals(403, cf403.status());
        assertEquals("challenge", cf403.header("cf-mitigated"));
        assertEquals("cloudflare", cf403.header("server"));
        assertEquals("5; url=/cf-header", cf403.header("refresh"));
        assertEquals(WIN1251, cf403.charset());
        assertTrue(Browser.isChallenge(cf403));

        // Realistic desktop UA and browser headers sent by default (never "ByteHole").
        assertEquals(Browser.DEFAULT_USER_AGENT, seenUA.getFirst());
        assertFalse(seenUA.getFirst().contains("ByteHole"));
        assertTrue(seenAccept.getFirst().contains("text/html"), seenAccept.getFirst());
        assertTrue(seenLang.getFirst().contains("en"), seenLang.getFirst());

        // 503 Cloudflare challenge must be detected as a challenge and must NOT trip the 30s rate-limit backoff.
        Browser.Page cf503 = browser.send(URI.create(urlOf(site) + "cf-503"), null, Map.of());
        assertEquals(503, cf503.status());
        assertTrue(Browser.isChallenge(cf503));
        Browser.Page afterCf503 = browser.send(URI.create(urlOf(site) + "ok"), null, Map.of());
        assertEquals(200, afterCf503.status());
        assertFalse(Browser.isChallenge(afterCf503));
        assertEquals(1, cf503Hits.get());

        // Custom per-site User-Agent overrides the default.
        String customUA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) CustomTestBrowser/9.9";
        browser.userAgent(customUA);
        browser.send(URI.create(urlOf(site) + "ok"), null, Map.of());
        assertEquals(customUA, seenUA.getLast());

        // Non-challenge 503 still triggers rate limiting.
        IOException rateLimited = assertThrows(IOException.class,
                () -> browser.send(URI.create(urlOf(site) + "plain-503"), null, Map.of()));
        assertTrue(rateLimited.getMessage().contains("break"), rateLimited.getMessage());
    }

    @Test
    void cookieAndUserAgentPairingWorksEndToEndAndChallengesDoNotWipeCookies() throws Exception {
        String requiredUA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) PairedEdge/134.0";
        String requiredCookie = "bb_session=secret123; cf_clearance=clear999";
        AtomicBoolean challengeMode = new AtomicBoolean(false);
        List<String> observedUAs = new CopyOnWriteArrayList<>();

        HttpServer site = startServer(x -> {
            String ua = String.valueOf(x.getRequestHeaders().getFirst("User-Agent"));
            String cookie = String.valueOf(x.getRequestHeaders().getFirst("Cookie"));
            observedUAs.add(x.getRequestURI().getPath() + "|" + ua);
            if (challengeMode.get()) {
                x.getResponseHeaders().set("cf-mitigated", "challenge");
                send(x, 403, "text/html; charset=utf-8",
                        "<html><title>Just a moment...</title><div id='challenge-error-text'>Enable JavaScript and cookies to continue</div></html>".getBytes(StandardCharsets.UTF_8));
                return;
            }
            boolean ok = ua.equals(requiredUA) && cookie.contains("bb_session=secret123") && cookie.contains("cf_clearance=clear999");
            if (!ok) {
                x.getResponseHeaders().set("cf-mitigated", "challenge");
                send(x, 403, "text/html; charset=utf-8",
                        "<html><title>Just a moment...</title></html>".getBytes(StandardCharsets.UTF_8));
                return;
            }
            switch (x.getRequestURI().getPath()) {
                case "/" -> send(x, 200, "text/html; charset=utf-8",
                        ("<title>Paired Tracker</title><a id='logged-in-username'>alice</a><a href='/logout'>Log out</a>"
                                + "<form action='/browse' method='get'><input name='q'><input type='submit' value='Go'></form>")
                                .getBytes(StandardCharsets.UTF_8));
                case "/browse" -> {
                    String q = String.valueOf(x.getRequestURI().getRawQuery()).toLowerCase();
                    String rows = (q.contains("ubuntu") || q.contains("linux"))
                            ? "<tr><td><a href='/topic?t=7'>Ubuntu Linux 26.04 ISO</a> <a href='/dl.php?t=7'>Download</a></td><td>2.5 GB</td><td>42</td><td>3</td></tr>"
                            : "";
                    send(x, 200, "text/html; charset=utf-8",
                            ("<a id='logged-in-username'>alice</a><table><tr><th>Name</th><th>Size</th><th>S</th><th>L</th></tr>"
                                    + rows + "</table>").getBytes(StandardCharsets.UTF_8));
                }
                case "/dl.php" -> send(x, 200, "application/x-bittorrent", BINARY_TORRENT);
                default -> send(x, 404, "text/plain", new byte[0]);
            }
        });

        Providers providers = new Providers(config, List.of(), urlOf(site), WebBridge.NONE);

        // Without matching cookie+UA, SiteMaker detects a browser check rather than silently failing.
        Providers.Made blocked = providers.make(urlOf(site), "", "", "");
        assertFalse(blocked.added());
        assertTrue(blocked.account(), "Cloudflare challenge should prompt for account/cookie/browser sign-in");

        // Adding with paired cookie + User-Agent succeeds and persists both.
        Providers.Made added = providers.make(urlOf(site), "", "", requiredCookie, requiredUA);
        assertTrue(added.added(), added.said());

        Providers.Listed mine = providers.list().stream().filter(Providers.Listed::own).findFirst().orElseThrow();
        observedUAs.clear();

        Providers.Answer answer = providers.ask(mine.provider(), "ubuntu", LONG);
        assertNull(answer.problem(), String.valueOf(answer.problem()));
        assertEquals(1, answer.found().size());
        Result hit = answer.found().getFirst();
        assertEquals("Ubuntu Linux 26.04 ISO", hit.title());

        Web.Reply downloaded = providers.fetch(hit);
        assertArrayEquals(BINARY_TORRENT, downloaded.body());
        assertTrue(observedUAs.stream().anyMatch(s -> s.equals("/browse|" + requiredUA)), observedUAs.toString());
        assertTrue(observedUAs.stream().anyMatch(s -> s.equals("/dl.php|" + requiredUA)), observedUAs.toString());

        // When Cloudflare later returns a challenge on an uncached query, SiteProvider reports a browser check cleanly
        // and does NOT wipe the saved cookies (once challenge clears, search immediately works again).
        challengeMode.set(true);
        Providers.Answer challenged = providers.ask(mine.provider(), "linux", LONG);
        assertNotNull(challenged.problem());
        assertFalse(challenged.problem().contains("signed you out"), challenged.problem());
        assertTrue(challenged.problem().toLowerCase().contains("browser check"), challenged.problem());

        challengeMode.set(false);
        Providers.Answer recovered = providers.ask(mine.provider(), "linux", LONG);
        assertNull(recovered.problem(), String.valueOf(recovered.problem()));
        assertEquals(1, recovered.found().size());
    }

    @Test
    void siteMakerHandlesWindows1251DlPhpArrowSizeAndRussianSignOut() throws Exception {
        String russianTitle = "Linux Тестовый Фильм 2026";
        HttpServer site = startServer(x -> {
            boolean in = String.valueOf(x.getRequestHeaders().getFirst("Cookie")).contains("bb_session=ru1");
            switch (x.getRequestURI().getPath()) {
                case "/" -> {
                    String html = in
                            ? "<title>РуТрекер Тест</title><a id='logged-in-username'>ivan</a><a href='/forum/login.php?logout=1'>Выход</a>"
                                    + "<form action='/forum/tracker.php' method='get'><input name='nm'><input type='submit' value='Поиск'></form>"
                            : "<title>РуТрекер Тест</title><form action='/forum/login.php' method='post'><input name='login_username'><input type='password' name='login_password'><input type='submit' name='login' value='Вход'></form>";
                    send(x, 200, "text/html; charset=windows-1251", html.getBytes(WIN1251));
                }
                case "/forum/tracker.php" -> {
                    String rawQ = String.valueOf(x.getRequestURI().getRawQuery());
                    boolean hit = rawQ.toLowerCase().contains("linux") || rawQ.toUpperCase().contains("%D2%E5%F1%F2");
                    String row = hit
                            ? "<tr><td>Кино</td><td><a class='tLink' href='/forum/viewtopic.php?t=123'>" + russianTitle + "</a></td>"
                                    + "<td><a href='/forum/dl.php?t=123'>1.45 GB &#8595;</a></td><td>98</td><td>12</td></tr>"
                            : "";
                    String html = in
                            ? "<a id='logged-in-username'>ivan</a><a href='/forum/login.php?logout=1'>Выход</a>"
                                    + "<table id='tor-tbl'><thead><tr><th>Форум</th><th>Тема</th><th>Размер</th><th>S</th><th>L</th></tr></thead><tbody>"
                                    + row + "</tbody></table>"
                            : "<form action='/forum/login.php' method='post'><input name='login_username'><input type='password' name='login_password'></form>";
                    send(x, 200, "text/html; charset=windows-1251", html.getBytes(WIN1251));
                }
                case "/forum/dl.php" -> send(x, in ? 200 : 403, "application/x-bittorrent", BINARY_TORRENT);
                default -> send(x, 404, "text/plain", new byte[0]);
            }
        });

        Providers providers = new Providers(config, List.of(), urlOf(site), WebBridge.NONE);
        Providers.Made made = providers.make(urlOf(site), "", "", "bb_session=ru1", "");
        assertTrue(made.added(), made.said());

        Providers.Listed mine = providers.list().stream().filter(Providers.Listed::own).findFirst().orElseThrow();
        Providers.Answer answer = providers.ask(mine.provider(), "Тестовый", LONG);
        assertNull(answer.problem(), String.valueOf(answer.problem()));
        assertEquals(1, answer.found().size());
        Result r = answer.found().getFirst();
        assertEquals(russianTitle, r.title());
        assertEquals(Math.round(1.45 * (1L << 30)), r.size());
        assertEquals(98, r.seeds());
        assertEquals(12, r.peers());
        assertTrue(r.link().contains("dl.php?t=123"), r.link());
        assertArrayEquals(BINARY_TORRENT, providers.fetch(r).body());
    }

    @Test
    void rutrackerYamlLoadsParsesWindows1251FixtureAndSupportsMirrorFallback() throws Exception {
        // Verify bundled rutracker.yml is valid and indexed in providers/index.json.
        String bundledYaml;
        try (InputStream in = Definition.class.getResourceAsStream("/providers/rutracker.yml")) {
            assertNotNull(in, "rutracker.yml must be bundled on classpath");
            bundledYaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Definition bundled = Definition.read(bundledYaml);
        assertEquals("rutracker", bundled.id());
        assertEquals("windows-1251", bundled.charset().toLowerCase());
        assertEquals(List.of(URI.create("https://rutracker.org/"), URI.create("https://rutracker.net/")), bundled.links());
        assertTrue(bundled.settings().stream().anyMatch(s -> s.name().equals("cookie") && s.optional()));
        assertTrue(bundled.settings().stream().anyMatch(s -> s.name().equals("user_agent") && s.optional()));

        try (InputStream idx = Definition.class.getResourceAsStream("/providers/index.json")) {
            assertNotNull(idx);
            String indexJson = new String(idx.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(indexJson.contains("\"rutracker.yml\""), "index.json must list rutracker.yml: " + indexJson);
        }

        // First mirror returns 502 (down); second mirror serves realistic windows-1251 RuTracker tracker.php HTML.
        HttpServer brokenMirror = startServer(x -> send(x, 502, "text/plain", "Bad Gateway".getBytes(StandardCharsets.UTF_8)));
        List<String> trackerQueries = new CopyOnWriteArrayList<>();
        String fixtureTitle = "Линукс Убунту 26.04 LTS [2026, ISO]";
        String fixtureHtml = "<!doctype html><html><head><meta charset='windows-1251'></head><body>"
                + "<a id='logged-in-username' href='profile.php?mode=viewprofile&u=42'>user42</a>"
                + "<table id='tor-tbl'><thead><tr><th></th><th>Форум</th><th>Тема</th><th>Автор</th><th>Размер</th><th>S</th><th>L</th><th>C</th><th>Добавлен</th></tr></thead><tbody>"
                + "<tr class='tCenter hl-tr' data-topic_id='654321'>"
                + "<td></td>"
                + "<td class='f-name-col'><div class='f-name'><a href='tracker.php?f=1376'>Linux</a></div></td>"
                + "<td class='t-title-col'><div class='t-title'><a class='tLink' href='viewtopic.php?t=654321'>" + fixtureTitle + "</a></div></td>"
                + "<td class='u-name-col'>uploader</td>"
                + "<td class='tor-size' data-ts_text='3221225472'><a class='small tr-dl dl-stub' href='dl.php?t=654321'>3.00&nbsp;GB ↓</a></td>"
                + "<td class='row4 nowrap' data-ts_text='154'><b class='seedmed'>154</b></td>"
                + "<td class='row4 leechmed bold'>9</td>"
                + "<td class='row4 small'>800</td>"
                + "<td class='row4 small nowrap' data-ts_text='1760000000'><p>09-Oct-25</p></td>"
                + "</tr>"
                + "</tbody></table></body></html>";

        HttpServer goodMirror = startServer(x -> {
            String cookie = String.valueOf(x.getRequestHeaders().getFirst("Cookie"));
            boolean in = cookie.contains("bb_session=valid_rt");
            switch (x.getRequestURI().getPath()) {
                case "/forum/index.php" -> send(x, 200, "text/html; charset=windows-1251",
                        (in ? "<a id='logged-in-username'>user42</a>" : "<form action='login.php'></form>").getBytes(WIN1251));
                case "/forum/tracker.php" -> {
                    trackerQueries.add(String.valueOf(x.getRequestURI().getRawQuery()));
                    send(x, 200, "text/html; charset=windows-1251",
                            (in ? fixtureHtml : "<form action='login.php'></form>").getBytes(WIN1251));
                }
                case "/forum/dl.php" -> send(x, in ? 200 : 403, "application/x-bittorrent", BINARY_TORRENT);
                default -> send(x, 404, "text/plain", new byte[0]);
            }
        });

        // Swap only the links to point at [brokenMirror, goodMirror] so all selectors/encoding/rules stay exact.
        String localYaml = bundledYaml
                .replace("https://rutracker.org/", urlOf(brokenMirror))
                .replace("https://rutracker.net/", urlOf(goodMirror));
        Definition localDef = Definition.read(localYaml);

        Vault vault = new Vault(config.beside("providers.state"));
        SiteProvider provider = new SiteProvider(localDef, vault, new Limits(config), WebBridge.NONE);
        provider.configure(Map.of("cookie", "bb_session=valid_rt", "user_agent", "Mozilla/5.0 RuTrackerTest/1.0"));

        List<Result> results = provider.search("Линукс");
        assertEquals(1, results.size());
        Result hit = results.getFirst();
        assertEquals(fixtureTitle, hit.title());
        assertEquals(3L * (1L << 30), hit.size());
        assertEquals(154, hit.seeds());
        assertEquals(9, hit.peers());
        assertEquals(2025, hit.year()); // data-ts_text=1760000000 -> 09-Oct-2025
        assertTrue(hit.link().contains("forum/dl.php?t=654321"), hit.link());

        // Verify Cyrillic query was percent-encoded in windows-1251 (%CB%E8%ED%F3%EA%F1), NOT UTF-8.
        assertFalse(trackerQueries.isEmpty());
        assertTrue(trackerQueries.getFirst().contains("nm=%CB%E8%ED%F3%EA%F1"), trackerQueries.toString());

        Web.Reply torrent = provider.fetch(hit);
        assertArrayEquals(BINARY_TORRENT, torrent.body());
    }

    @Test
    void webBridgeChecksBearerTokenPreservesRawBytesAndSupportsBrowserSignIn() throws Exception {
        // Security invariant: non-loopback bridge URLs are rejected.
        assertFalse(new WebBridge(URI.create("http://example.com:9999"), "deadbeef").available());
        assertFalse(new WebBridge(URI.create("http://127.0.0.1:9999"), "").available());

        String expectedToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String bridgeUA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Edg/134.0.0.0";
        String win1251Page = "<html><title>Защита пройдена</title><a id='logged-in-username'>bridgeuser</a>"
                + "<table id='tor-tbl'><tbody><tr><td><a class='tLink' href='/forum/viewtopic.php?t=9'>Кино 4K</a></td>"
                + "<td class='tor-size'><a class='tr-dl' href='/forum/dl.php?t=9'>4.00 GB &#8595;</a></td>"
                + "<td class='seedmed'>77</td><td class='leechmed'>5</td></tr></tbody></table></html>";
        AtomicInteger bridgeFetchCalls = new AtomicInteger();

        // Mock loopback WebView2 bridge verifying Bearer auth, raw windows-1251 & binary .torrent fidelity, and /signin.
        HttpServer mockBridge = startServer(x -> {
            String auth = x.getRequestHeaders().getFirst("Authorization");
            if (!("Bearer " + expectedToken).equals(auth)) {
                send(x, 403, "application/json", "{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> req = (Map<String, Object>) Json.parse(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            switch (x.getRequestURI().getPath()) {
                case "/fetch" -> {
                    bridgeFetchCalls.incrementAndGet();
                    String target = String.valueOf(req.get("url"));
                    boolean isTorrent = target.contains("dl.php");
                    byte[] payload = isTorrent ? BINARY_TORRENT : win1251Page.getBytes(WIN1251);
                    String ct = isTorrent ? "application/x-bittorrent" : "text/html; charset=windows-1251";
                    String json = new Json().object()
                            .put("status", 200)
                            .put("url", target)
                            .put("bodyBase64", Base64.getEncoder().encodeToString(payload))
                            .key("headers").object().put("content-type", ct).endObject()
                            .key("cookies").array()
                            .object().put("name", "cf_clearance").put("value", "bridge_cf_ok").put("domain", "127.0.0.1").put("path", "/").endObject()
                            .object().put("name", "bb_session").put("value", "bridge_sess").put("domain", "127.0.0.1").put("path", "/").endObject()
                            .endArray()
                            .put("userAgent", bridgeUA)
                            .endObject().toString();
                    send(x, 200, "application/json", json.getBytes(StandardCharsets.UTF_8));
                }
                case "/signin" -> {
                    String target = String.valueOf(req.get("url"));
                    String json = new Json().object()
                            .put("url", target)
                            .put("cookieHeader", "bb_session=interactive_sess; cf_clearance=interactive_cf")
                            .put("userAgent", bridgeUA)
                            .endObject().toString();
                    send(x, 200, "application/json", json.getBytes(StandardCharsets.UTF_8));
                }
                default -> send(x, 404, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            }
        });

        // Wrong token must fail with 403 / unauthorized.
        WebBridge wrongBridge = new WebBridge(URI.create(urlOf(mockBridge)), "wrong-token");
        IOException rejected = assertThrows(IOException.class,
                () -> wrongBridge.fetch(URI.create("http://127.0.0.1:1/test"), null, Map.of(), "", LONG));
        assertTrue(rejected.getMessage().contains("unauthorized") || rejected.getMessage().contains("403"), rejected.getMessage());

        // Direct origin always returns Cloudflare 403 challenge, forcing Browser to automatically route via WebBridge.
        HttpServer challengedSite = startServer(x -> {
            x.getResponseHeaders().set("cf-mitigated", "challenge");
            send(x, 403, "text/html; charset=utf-8",
                    "<html><title>Just a moment...</title><div id='challenge-error-text'>Enable JavaScript and cookies to continue</div></html>".getBytes(StandardCharsets.UTF_8));
        });

        WebBridge bridge = new WebBridge(URI.create(urlOf(mockBridge)), expectedToken);
        assertTrue(bridge.available());
        Browser browser = new Browser(new Limits(config), 0, bridge);

        Browser.Page htmlPage = browser.send(URI.create(urlOf(challengedSite) + "forum/tracker.php"), null, Map.of());
        assertEquals(200, htmlPage.status());
        assertEquals(WIN1251, htmlPage.charset());
        assertEquals(win1251Page, new String(htmlPage.body(), WIN1251));
        assertEquals(bridgeUA, browser.userAgent());
        assertTrue(browser.cookieHeader(URI.create(urlOf(challengedSite))).contains("cf_clearance=bridge_cf_ok"));
        assertTrue(browser.cookieHeader(URI.create(urlOf(challengedSite))).contains("bb_session=bridge_sess"));

        // Second request to the same host stays on the bridge and preserves raw binary .torrent bytes.
        Browser.Page torrentPage = browser.send(URI.create(urlOf(challengedSite) + "forum/dl.php?t=9"), null, Map.of());
        assertEquals(200, torrentPage.status());
        assertArrayEquals(BINARY_TORRENT, torrentPage.body());
        assertEquals(2, bridgeFetchCalls.get());

        // Verify interactive browser sign-in handoff via Providers for both a new address and an existing provider.
        Providers providers = new Providers(config, List.of(), urlOf(challengedSite), bridge);
        assertTrue(providers.browserSignInAvailable());
        Providers.BrowserSignIn addrSignIn = providers.browserSignInForAddress(urlOf(challengedSite));
        assertTrue(addrSignIn.ok(), addrSignIn.said());
        assertEquals("bb_session=interactive_sess; cf_clearance=interactive_cf", addrSignIn.cookie());
        assertEquals(bridgeUA, addrSignIn.userAgent());

        String bundledYaml;
        try (InputStream in = Definition.class.getResourceAsStream("/providers/rutracker.yml")) {
            bundledYaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String localYaml = bundledYaml.replace("https://rutracker.org/", urlOf(challengedSite));
        Vault rtVault = new Vault(config.beside("rt.state"));
        Providers withRt = new Providers(config,
                List.of(new SiteProvider(Definition.read(localYaml), rtVault, new Limits(config), bridge)),
                urlOf(challengedSite), bridge);
        Providers.BrowserSignIn provSignIn = withRt.browserSignInForProvider("rutracker");
        assertTrue(provSignIn.ok(), provSignIn.said());
        assertEquals("bb_session=interactive_sess; cf_clearance=interactive_cf", rtVault.get("rutracker").get("cookie"));
        assertEquals(bridgeUA, provSignIn.userAgent());
        assertEquals(bridgeUA, rtVault.get("rutracker").get("user_agent"));
    }

    @Test
    void wrongDomainGoogleCookiesAndMissingRuTrackerSessionGiveClearFeedback(@TempDir Path dir) throws Exception {
        // Google Translate cookies pasted for rutracker.org must be caught clearly.
        String googleCookies = "OTZ=12345; SID=abc; __Secure-1PSID=g.a000xyz; HSID=def; NID=511";
        assertEquals("Google", Browser.wrongDomainCookieSource(googleCookies, "rutracker.org"));
        assertNull(Browser.wrongDomainCookieSource(googleCookies, "translate.google.com"));
        String googleReason = Browser.cookieRejectionReason(googleCookies, "rutracker.org", false);
        assertTrue(googleReason.contains("Google") && googleReason.contains("rutracker.org"), googleReason);

        // Pre-login RuTracker cookie (cf_clearance only, missing bb_session) explains bb_session clearly.
        String preLoginReason = Browser.cookieRejectionReason("cf_clearance=cf_only_token", "rutracker.org", false);
        assertTrue(preLoginReason.contains("bb_session"), preLoginReason);

        // SiteMaker: when homepage has no inline password form (guest view) and tracker.php redirects
        // to login.php because cookie lacks session, SiteMaker reports a cookie sign-in error instead
        // of "found no torrents it could use in the results".
        HttpServer guestTracker = startServer(x -> {
            String path = x.getRequestURI().getPath();
            if ("/".equals(path) || "/forum/index.php".equals(path)) {
                send(x, 200, "text/html; charset=windows-1251",
                        ("<html><head><title>Tracker</title></head><body>"
                                + "<a href='/forum/login.php'>Вход</a>"
                                + "<form action='/forum/tracker.php' method='get'><input name='nm' type='text'></form>"
                                + "</body></html>").getBytes(WIN1251));
                return;
            }
            if ("/forum/tracker.php".equals(path) || "/forum/login.php".equals(path)) {
                send(x, 200, "text/html; charset=windows-1251",
                        ("<html><head><title>Sign in</title></head><body>"
                                + "<form action='/forum/login.php' method='post'>"
                                + "<input name='login_username' type='text'>"
                                + "<input name='login_password' type='password'>"
                                + "</form></body></html>").getBytes(WIN1251));
                return;
            }
            send(x, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
        });

        Config config = new Config(dir.resolve("c"));
        SiteMaker.AccountNeeded googleErr = assertThrows(SiteMaker.AccountNeeded.class, () ->
                new SiteMaker(new Vault(dir.resolve("v1")), new Limits(config),
                        new SiteMaker.Account("u", "p", googleCookies, "")).make(urlOf(guestTracker)));
        assertTrue(googleErr.getMessage().contains("Google"), googleErr.getMessage());

        SiteMaker.AccountNeeded sessionErr = assertThrows(SiteMaker.AccountNeeded.class, () ->
                new SiteMaker(new Vault(dir.resolve("v2")), new Limits(config),
                        new SiteMaker.Account("u", "p", "cf_clearance=only_cf", "")).make(urlOf(guestTracker)));
        assertTrue(sessionErr.getMessage().contains("sign-in") || sessionErr.getMessage().contains("cookie"),
                sessionErr.getMessage());
    }

    @Test
    void siteMakerFindsDlPhpRowsEvenWhenPageHasStrayDownloadNavLink(@TempDir Path dir) throws Exception {
        String searchResults = "<html><head><title>MyTracker</title></head><body>"
                + "<nav><ul><li><a href='/download-addon'>Get browser extension</a></li></ul></nav>"
                + "<a href='/forum/login.php?logout=1'>Выход</a>"
                + "<table id='tor-tbl'><tbody>"
                + "<tr><td><a class='tLink' href='viewtopic.php?t=10'>Ubuntu Linux 24.04 LTS</a></td>"
                + "<td><a class='tr-dl' href='/forum/dl.php?t=10'>4.5 GB ↓</a></td><td class='seedmed'>42</td><td class='leechmed'>3</td></tr>"
                + "<tr><td><a class='tLink' href='viewtopic.php?t=11'>Linux Mint 22 Cinnamon</a></td>"
                + "<td><a class='tr-dl' href='/forum/dl.php?t=11'>2.8 GB ↓</a></td><td class='seedmed'>19</td><td class='leechmed'>1</td></tr>"
                + "</tbody></table></body></html>";
        String emptyResults = "<html><head><title>MyTracker</title></head><body>"
                + "<nav><ul><li><a href='/download-addon'>Get browser extension</a></li></ul></nav>"
                + "<a href='/forum/login.php?logout=1'>Выход</a>"
                + "<table id='tor-tbl'><tbody></tbody></table></body></html>";

        HttpServer tracker = startServer(x -> {
            String path = x.getRequestURI().getPath();
            String query = x.getRequestURI().getRawQuery();
            String cookie = x.getRequestHeaders().getFirst("Cookie");
            boolean signed = cookie != null && cookie.contains("bb_session=valid_sess");
            if ("/".equals(path)) {
                send(x, 200, "text/html; charset=windows-1251",
                        ("<html><head><title>MyTracker</title></head><body>"
                                + (signed ? "<a href='/forum/login.php?logout=1'>Выход</a>" : "")
                                + "<form action='/forum/tracker.php' method='get'><input name='nm' type='text'></form>"
                                + "</body></html>").getBytes(WIN1251));
                return;
            }
            if ("/forum/tracker.php".equals(path)) {
                if (!signed) {
                    send(x, 200, "text/html; charset=windows-1251",
                            "<html><body><form method='post'><input type='password' name='p'></form></body></html>".getBytes(WIN1251));
                    return;
                }
                boolean hasLinux = query != null && query.toLowerCase().contains("linux");
                send(x, 200, "text/html; charset=windows-1251", (hasLinux ? searchResults : emptyResults).getBytes(WIN1251));
                return;
            }
            if ("/forum/dl.php".equals(path)) {
                send(x, 200, "application/x-bittorrent", BINARY_TORRENT);
                return;
            }
            send(x, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
        });

        Config config = new Config(dir.resolve("c"));
        SiteMaker.Made made = new SiteMaker(new Vault(dir.resolve("v")), new Limits(config),
                new SiteMaker.Account("ignored_user", "ignored_pass", "bb_session=valid_sess; cf_clearance=ok", ""))
                .make(urlOf(tracker));
        assertEquals(2, made.found());
        assertTrue(made.yaml().contains("dl.php"), made.yaml());
    }

    @Test
    void providersMakeConfiguresIncludedProviderWhenHostMatchesAndPreservesCookie(@TempDir Path dir) throws Exception {
        AtomicInteger loginPostCalls = new AtomicInteger();
        HttpServer mockRt = startServer(x -> {
            String path = x.getRequestURI().getPath();
            String cookie = x.getRequestHeaders().getFirst("Cookie");
            if ("POST".equalsIgnoreCase(x.getRequestMethod()) && path.contains("login.php")) {
                loginPostCalls.incrementAndGet();
            }
            if ("/forum/index.php".equals(path)) {
                boolean hasSession = cookie != null && cookie.contains("bb_session=real_sess");
                String body = hasSession
                        ? "<html><body><a id='logged-in-username'>freeuser8082</a></body></html>"
                        : "<html><body><a href='login.php'>Вход</a></body></html>";
                send(x, 200, "text/html; charset=windows-1251", body.getBytes(WIN1251));
                return;
            }
            send(x, 200, "text/html; charset=utf-8", "<html><body>ok</body></html>".getBytes(StandardCharsets.UTF_8));
        });

        String bundledYaml;
        try (InputStream in = Definition.class.getResourceAsStream("/providers/rutracker.yml")) {
            bundledYaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String localYaml = bundledYaml.replace("https://rutracker.org/", urlOf(mockRt));

        Config config = new Config(dir.resolve("c"));
        Vault vault = new Vault(config.beside("providers.state"));
        SiteProvider localRt = new SiteProvider(Definition.read(localYaml), vault, new Limits(config), WebBridge.NONE);
        Providers providers = new Providers(config, List.of(localRt), urlOf(mockRt), WebBridge.NONE);
        providers.turn("rutracker", false);

        // Entering the built-in site's address with Cookie + Username + Password uses the Cookie
        // without POSTing username/password, signs in cleanly, and enables the built-in provider.
        Providers.Made ok = providers.make(urlOf(mockRt), "freeuser8082", "secret",
                "cf_clearance=cf_ok; bb_session=real_sess", "Mozilla/5.0 Test");
        assertTrue(ok.added(), ok.said());
        assertTrue(ok.said().contains("already included"), ok.said());
        assertTrue(providers.on("rutracker"));
        assertEquals(0, loginPostCalls.get(), "supplying a cookie must skip username/password POST");

        // Entering a cookie that lacks bb_session fails with a clear message instead of "no torrents".
        Providers.Made badCookie = providers.make(urlOf(mockRt), "freeuser8082", "secret",
                "cf_clearance=only_cf", "Mozilla/5.0 Test");
        assertFalse(badCookie.added());
        assertTrue(badCookie.account());
        assertTrue(badCookie.said().contains("cookie") || badCookie.said().contains("sign-in"), badCookie.said());

        // Browser sign-in for "rutracker.org" opens the built-in RuTracker login.php URL directly.
        java.util.concurrent.atomic.AtomicReference<String> openedSignInUrl = new java.util.concurrent.atomic.AtomicReference<>();
        HttpServer mockBridge = startServer(x -> {
            if ("/signin".equals(x.getRequestURI().getPath())) {
                String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                @SuppressWarnings("unchecked")
                Map<String, Object> req = (Map<String, Object>) app.bytehole.core.Json.parse(body);
                openedSignInUrl.set(String.valueOf(req.get("url")));
                send(x, 200, "application/json",
                        "{\"url\":\"https://rutracker.org/forum/index.php\",\"cookieHeader\":\"bb_session=s; cf_clearance=c\",\"userAgent\":\"UA\"}"
                                .getBytes(StandardCharsets.UTF_8));
                return;
            }
            send(x, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
        });
        Providers withBridge = new Providers(config, List.of(), urlOf(mockRt), new WebBridge(URI.create(urlOf(mockBridge)), "tok"));
        Providers.BrowserSignIn rtSignIn = withBridge.browserSignInForAddress("rutracker.org");
        assertTrue(rtSignIn.ok(), rtSignIn.said());
        assertEquals("https://rutracker.org/forum/login.php", openedSignInUrl.get());
    }

    @Test
    void ruTrackerPaginationFollowsSearchIdStreamsDeduplicatesCapsAt500AndCancels(@TempDir Path dir) throws Exception {
        String ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Edge/136.0";
        String cookie = "cf_clearance=cf_ok; bb_session=sess_ok";
        String searchId = "DrUmKiT999";
        List<String> requestedQueries = java.util.Collections.synchronizedList(new ArrayList<>());

        // Helper to generate one RuTracker tracker.php HTML page with N rows + pagination bar.
        java.util.function.Function<int[], String> buildPage = spec -> {
            int start = spec[0], count = spec[1], total = spec[2], duplicateTopic = spec[3];
            StringBuilder sb = new StringBuilder("<html><head><title>RuTracker</title></head><body>");
            sb.append("<a id='logged-in-username'>freeuser8082</a>");
            sb.append("<p>Результатов поиска: ").append(total).append(" (max: 500)</p>");
            sb.append("<div class='nav'>");
            if (start > 0) {
                sb.append("<a class='pg' href='tracker.php?search_id=").append(searchId).append("&amp;start=").append(Math.max(0, start - 50)).append("'>Пред.</a> ");
            }
            for (int off = 0; off < total; off += 50) {
                int p = off / 50 + 1;
                if (off == start) sb.append("<b>").append(p).append("</b> ");
                else sb.append("<a class='pg' href='tracker.php?search_id=").append(searchId).append("&amp;start=").append(off).append("'>").append(p).append("</a> ");
            }
            if (start + 50 < total) {
                sb.append("<a class='pg' href='tracker.php?search_id=").append(searchId).append("&amp;start=").append(start + 50).append("'>След.</a>");
            }
            sb.append("</div><table id='tor-tbl'><tbody>");
            if (duplicateTopic > 0) {
                sb.append("<tr><td><a class='f-name'>Samples</a></td><td><a class='tLink' href='viewtopic.php?t=").append(duplicateTopic)
                        .append("'>Drumkit Pack ").append(duplicateTopic).append("</a></td>")
                        .append("<td class='tor-size'><a class='tr-dl' href='dl.php?t=").append(duplicateTopic).append("'>1.2 GB ↓</a></td>")
                        .append("<td class='seedmed'>15</td><td class='leechmed'>2</td></tr>");
            }
            for (int i = 0; i < count; i++) {
                int tid = 1000 + start + i;
                sb.append("<tr><td><a class='f-name'>Samples</a></td><td><a class='tLink' href='viewtopic.php?t=").append(tid)
                        .append("'>Drumkit Pack ").append(tid).append("</a></td>")
                        .append("<td class='tor-size'><a class='tr-dl' href='dl.php?t=").append(tid).append("'>500 MB ↓</a></td>")
                        .append("<td class='seedmed'>").append(10 + (i % 50)).append("</td><td class='leechmed'>1</td></tr>");
            }
            sb.append("</tbody></table></body></html>");
            return sb.toString();
        };

        AtomicInteger totalMode = new AtomicInteger(75);
        HttpServer mockRt = startServer(x -> {
            String path = x.getRequestURI().getPath();
            String query = x.getRequestURI().getRawQuery();
            String reqCookie = x.getRequestHeaders().getFirst("Cookie");
            String reqUa = x.getRequestHeaders().getFirst("User-Agent");
            if (reqCookie == null || !reqCookie.contains("bb_session=sess_ok") || !ua.equals(reqUa)) {
                send(x, 403, "text/plain", "auth mismatch".getBytes(StandardCharsets.UTF_8));
                return;
            }
            if ("/forum/index.php".equals(path)) {
                send(x, 200, "text/html; charset=windows-1251",
                        "<html><body><a id='logged-in-username'>freeuser8082</a></body></html>".getBytes(WIN1251));
                return;
            }
            if ("/forum/tracker.php".equals(path)) {
                requestedQueries.add(query == null ? "" : query);
                int total = totalMode.get();
                int start = 0;
                if (query != null && query.contains("start=")) {
                    for (String part : query.split("&")) {
                        if (part.startsWith("start=")) start = Integer.parseInt(part.substring(6));
                    }
                    assertTrue(query.contains("search_id=" + searchId), "must keep search_id: " + query);
                }
                int count = Math.max(0, Math.min(50, total - start));
                // Inject a duplicate of topic 1000 on page 2 to verify cross-page deduplication.
                int dup = (total == 75 && start == 50) ? 1000 : 0;
                send(x, 200, "text/html; charset=windows-1251",
                        buildPage.apply(new int[] {start, count, total, dup}).getBytes(WIN1251));
                return;
            }
            send(x, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
        });

        String bundledYaml;
        try (InputStream in = Definition.class.getResourceAsStream("/providers/rutracker.yml")) {
            bundledYaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        // Use 0 requestDelay in the test copy so 10-page pagination completes in milliseconds.
        String localYaml = bundledYaml
                .replace("https://rutracker.org/", urlOf(mockRt))
                .replace("requestDelay: 1", "requestDelay: 0");

        Config config = new Config(dir.resolve("c"));
        config.set("providerGapMs", "0");
        config.set("providerCacheMinutes", "0");
        Vault vault = new Vault(dir.resolve("v"));
        SiteProvider rt = new SiteProvider(Definition.read(localYaml), vault, new Limits(config), WebBridge.NONE);
        rt.configure(Map.of("cookie", cookie, "user_agent", ua));

        // 1. 75 results (2 pages) with a duplicate row on page 2: streams page 1 (50) then page 2 (25) = 75 unique.
        List<Integer> batchSizes = new ArrayList<>();
        List<Result> res75 = rt.search("drumkit", "all", batch -> batchSizes.add(batch.size()), () -> false);
        assertEquals(75, res75.size());
        assertEquals(List.of(50, 25), batchSizes);
        assertEquals(2, requestedQueries.size());
        assertTrue(requestedQueries.get(1).contains("search_id=" + searchId) && requestedQueries.get(1).contains("start=50"));

        // 2. 600 total results (12 pages available): stops cleanly at 500 results / 10 pages.
        requestedQueries.clear();
        totalMode.set(600);
        List<Integer> bigBatches = new ArrayList<>();
        List<Result> res500 = rt.search("drumkit", "all", batch -> bigBatches.add(batch.size()), () -> false);
        assertEquals(500, res500.size());
        assertEquals(10, bigBatches.size());
        assertEquals(10, requestedQueries.size());
        assertTrue(requestedQueries.get(9).contains("start=450"));

        // 3. Cancellation after page 1 streams stops immediately without fetching page 2+.
        requestedQueries.clear();
        java.util.concurrent.atomic.AtomicBoolean cancel = new java.util.concurrent.atomic.AtomicBoolean();
        List<Integer> cancelBatches = new ArrayList<>();
        List<Result> cancelled = rt.search("drumkit", "all", batch -> {
            cancelBatches.add(batch.size());
            cancel.set(true);
        }, cancel::get);
        assertEquals(50, cancelled.size());
        assertEquals(List.of(50), cancelBatches);
        assertEquals(1, requestedQueries.size());
    }
}
