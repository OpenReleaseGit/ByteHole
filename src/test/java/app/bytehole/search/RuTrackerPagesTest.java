package app.bytehole.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Config;
import app.bytehole.net.Search.Result;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** RuTracker search follows later tracker.php pages from fixture HTML, without a live login. */
class RuTrackerPagesTest {
    private static final Charset WIN1251 = Charset.forName("windows-1251");

    @TempDir Path dir;
    private Config config;
    private HttpServer server;
    private final List<String> trackerQueries = new CopyOnWriteArrayList<>();

    @BeforeEach
    void start() throws IOException {
        config = new Config(dir.resolve("settings.properties"));
        config.set("providerGapMs", "0");
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    @Test
    void bundledDefinitionAsksForLaterPages() throws Exception {
        String yaml = bundledYaml();
        Definition site = Definition.read(yaml);
        Map<String, Object> pages = Definition.map(site.search().get("pages"));
        assertEquals("start", Definition.text(pages.get("param")));
        assertEquals("50", Definition.text(pages.get("size")));
        assertEquals("40", Definition.text(pages.get("count")));
        assertEquals("2000", Definition.text(pages.get("cap")));
        assertEquals(1.0, site.requestDelay());
        SiteProvider rutracker = new SiteProvider(site, new Vault(dir.resolve("budget")), new Limits(config), WebBridge.NONE);
        Providers providers = new Providers(config, List.of());
        SiteProvider ubuntu = new SiteProvider(Definition.read(ubuntuYaml()), new Vault(dir.resolve("ubuntu")), new Limits(config), WebBridge.NONE);
        assertTrue(Providers.pagingPatience(rutracker).compareTo(Duration.ofSeconds(45)) > 0,
                "RuTracker needs longer than the default 45 second wait to finish later pages");
        assertEquals(Duration.ofSeconds(180), Providers.pagingPatience(rutracker),
                "40 RuTracker pages need about 180 seconds");
        assertEquals(Duration.ofMinutes(2), Providers.INTERACTIVE_WAIT);
        assertTrue(providers.waitFor(rutracker, Duration.ofMinutes(2)).compareTo(Duration.ofMinutes(2)) > 0,
                "interactive search must wait longer than 2 minutes for RuTracker");
        assertEquals(Duration.ofSeconds(180), providers.allowedWait(rutracker, Duration.ofMinutes(2)),
                "Providers.ask must not cap a 2 minute interactive wait below the RuTracker page ceiling");
        assertEquals(Duration.ofSeconds(45), providers.waitFor(ubuntu, Duration.ofSeconds(45)),
                "sites that stay on the first page keep the ordinary wait");
        assertEquals(Duration.ofSeconds(45), providers.allowedWait(ubuntu, Duration.ofMinutes(2)),
                "other sites keep the ordinary wait");
        assertEquals(Duration.ofSeconds(2), providers.allowedWait(rutracker, Duration.ofSeconds(2)),
                "a short wait still ends early so partial rows can be kept");
        assertFalse(Definition.map(Definition.read(ubuntuYaml()).search().get("pages")).containsKey("param"),
                "sites that do not ask for later pages stay on the first page");
    }

    @Test
    void collectsPageOneAndPageTwoThenStopsOnAnEmptyPage() throws Exception {
        servePages(query -> {
            if (query.contains("start=50")) return fixture("tracker-page2.html");
            if (query.contains("start=100") || query.contains("start=150")) return fixture("tracker-empty.html");
            return fixture("tracker-page1.html");
        });

        List<Result> found = provider().search("Ubuntu");
        assertEquals(List.of(
                "Ubuntu 26.04 Desktop ISO page one",
                "Ubuntu 24.04 Server ISO page one",
                "Ubuntu 22.04 Desktop ISO page two",
                "Ubuntu 20.04 Server ISO page two"), found.stream().map(Result::title).toList());
        assertTrue(trackerQueries.stream().anyMatch(q -> q.contains("start=50")), trackerQueries.toString());
        assertTrue(trackerQueries.stream().anyMatch(q -> q.contains("start=100")), trackerQueries.toString());
        assertFalse(trackerQueries.stream().anyMatch(q -> q.contains("start=150")), "stops after a page with no new rows: " + trackerQueries);
        assertTrue(found.stream().anyMatch(r -> r.link().contains("dl.php?t=1003")), found.get(2).link());
    }

    @Test
    void stopsWhenALaterPageRepeatsTheSameRows() throws Exception {
        servePages(query -> fixture("tracker-page1.html"));
        List<Result> found = provider().search("Ubuntu");
        assertEquals(2, found.size());
        assertEquals(2, trackerQueries.size(), trackerQueries.toString());
        assertTrue(trackerQueries.get(1).contains("start=50"), trackerQueries.toString());
    }

    @Test
    void asksForMoreThanFourPagesThenStopsOnAnEmptyPage() throws Exception {
        servePages(query -> {
            int start = startOf(query);
            return start >= 300 ? fixture("tracker-empty.html") : rowsHtml(start, 50);
        });
        List<Result> found = provider().search("Ubuntu");
        assertEquals(300, found.size());
        assertEquals(7, trackerQueries.size(), trackerQueries.toString());
        assertTrue(trackerQueries.stream().anyMatch(q -> q.contains("start=200")), trackerQueries.toString());
        assertTrue(trackerQueries.stream().anyMatch(q -> q.contains("start=250")), trackerQueries.toString());
        assertTrue(trackerQueries.getLast().contains("start=300"), trackerQueries.toString());
        assertFalse(trackerQueries.stream().anyMatch(q -> q.contains("start=350")), "stops after a page with no new rows: " + trackerQueries);
        assertEquals("Ubuntu ISO 1", found.getFirst().title());
        assertEquals("Ubuntu ISO 300", found.getLast().title());
    }

    @Test
    void stopsAtTheSafetyCeiling() throws Exception {
        servePages(query -> rowsHtml(startOf(query), 50));
        List<Result> found = provider().search("Ubuntu");
        assertEquals(2000, found.size());
        assertEquals(40, trackerQueries.size(), trackerQueries.toString());
        assertTrue(trackerQueries.getLast().contains("start=1950"), trackerQueries.toString());
        assertFalse(trackerQueries.stream().anyMatch(q -> q.contains("start=2000")), trackerQueries.toString());
        assertEquals("Ubuntu ISO 1", found.getFirst().title());
        assertEquals("Ubuntu ISO 2000", found.getLast().title());
    }

    @Test
    void slowSearchKeepsRowsAlreadyFetched() throws Exception {
        servePages(query -> {
            try { Thread.sleep(700); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            int start = startOf(query);
            return start >= 250 ? fixture("tracker-empty.html") : rowsHtml(start, 50);
        });
        SiteProvider rutracker = provider();
        Providers.Answer answer = new Providers(config, List.of()).ask(rutracker, "Ubuntu", Duration.ofSeconds(2));
        assertFalse(answer.found().isEmpty(), "a slow multi-page search must keep rows already fetched: " + answer);
        assertTrue(answer.found().size() < 250, "the short wait should end before every page arrives: " + answer.found().size());
        assertTrue(answer.problem() != null && answer.problem().contains("taking too long"), String.valueOf(answer.problem()));
    }

    @Test
    void otherDefinitionsStillFetchOnlyTheFirstPage() throws Exception {
        List<String> asked = new CopyOnWriteArrayList<>();
        server.createContext("/", x -> {
            asked.add(String.valueOf(x.getRequestURI()));
            send(x, 200, "<table><tr class=t><td><a href='/item?id=1'>Open Film</a></td><td><a href='/file.torrent'>Get</a></td></tr></table>");
        });
        String yaml = """
                id: firstpage
                name: First page
                links: [%s]
                search:
                  paths: [{path: browse}]
                  inputs: {q: "{{ .Keywords }}"}
                  rows: {selector: "tr.t"}
                  fields:
                    title: {selector: "a[href^='/item']"}
                    download: {selector: "a[href$='.torrent']", attribute: href}
                """.formatted(url());
        List<Result> found = new SiteProvider(Definition.read(yaml), new Vault(dir.resolve("plain")), new Limits(config), WebBridge.NONE).search("film");
        assertEquals(1, found.size());
        assertEquals(1, asked.size(), asked.toString());
        assertFalse(asked.getFirst().contains("start="), asked.toString());
    }

    private SiteProvider provider() throws Exception {
        String yaml = bundledYaml()
                .replace("https://rutracker.org/", url())
                .replace("https://rutracker.net/", url())
                .replace("requestDelay: 1", "requestDelay: 0");
        SiteProvider provider = new SiteProvider(Definition.read(yaml), new Vault(dir.resolve("providers.state")), new Limits(config), WebBridge.NONE);
        provider.configure(Map.of("cookie", "bb_session=valid_rt", "user_agent", "Mozilla/5.0 RuTrackerPagesTest/1.0"));
        return provider;
    }

    private void servePages(Page page) {
        server.createContext("/", x -> {
            String cookie = String.valueOf(x.getRequestHeaders().getFirst("Cookie"));
            boolean in = cookie.contains("bb_session=valid_rt");
            switch (x.getRequestURI().getPath()) {
                case "/forum/index.php" -> send(x, 200, in
                        ? "<a id='logged-in-username'>user42</a>"
                        : "<form action='login.php'></form>");
                case "/forum/tracker.php" -> {
                    String query = String.valueOf(x.getRequestURI().getRawQuery());
                    trackerQueries.add(query);
                    send(x, 200, in ? page.html(query) : "<form action='login.php'></form>");
                }
                default -> send(x, 404, "");
            }
        });
    }

    private static int startOf(String query) {
        if (query == null) return 0;
        for (String part : query.split("&")) {
            if (part.startsWith("start=")) return Integer.parseInt(part.substring(6));
        }
        return 0;
    }

    private static String rowsHtml(int start, int count) {
        StringBuilder html = new StringBuilder("<a id='logged-in-username'>user42</a><table id='tor-tbl'><tbody>");
        for (int i = 1; i <= count; i++) {
            int id = start + i;
            html.append("<tr class='tCenter hl-tr'><td class='t-title-col'><a class='tLink' href='viewtopic.php?t=")
                    .append(id).append("'>Ubuntu ISO ").append(id).append("</a></td>")
                    .append("<td class='tor-size'><a class='tr-dl' href='dl.php?t=").append(id).append("'>1 GB</a></td></tr>");
        }
        return html.append("</tbody></table>").toString();
    }

    private String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/"; }

    private static String bundledYaml() throws IOException {
        try (InputStream in = Definition.class.getResourceAsStream("/providers/rutracker.yml")) {
            assertNotNull(in);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String ubuntuYaml() throws IOException {
        try (InputStream in = Definition.class.getResourceAsStream("/providers/ubuntu.yml")) {
            assertNotNull(in);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String fixture(String name) throws IOException {
        try (InputStream in = RuTrackerPagesTest.class.getResourceAsStream("/rutracker/" + name)) {
            assertNotNull(in, name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void send(HttpExchange x, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(WIN1251);
        x.getResponseHeaders().set("Content-Type", "text/html; charset=windows-1251");
        x.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) x.getResponseBody().write(bytes);
        x.close();
    }

    @FunctionalInterface
    private interface Page {
        String html(String query) throws IOException;
    }
}
