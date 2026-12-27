package app.bytehole.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Config;
import app.bytehole.net.Search.Result;
import app.bytehole.net.Search.Type;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/** Runs site files over real HTTP against a small site with a sign-in, sessions, a details page and a JSON answer. */
class ProvidersTest {
    private static final Duration LONG = Duration.ofSeconds(20);
    private static final String HASH = "08ada5a7a6183aae1e09d831df6748d566095a10";

    @TempDir Path dir;
    private HttpServer server;
    private String base;
    private Config config;
    private final List<String> asked = new CopyOnWriteArrayList<>();
    private volatile String session = "one";
    private volatile int errors;

    @BeforeEach
    void start() throws IOException {
        config = new Config(dir.resolve("settings.properties"));
        config.set("providerGapMs", "0");
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        server.createContext("/", this::answer);
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    private void answer(HttpExchange x) throws IOException {
        String path = x.getRequestURI().getPath(), body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        asked.add(x.getRequestMethod() + " " + x.getRequestURI() + (body.isEmpty() ? "" : " " + body));
        String cookie = String.valueOf(x.getRequestHeaders().getFirst("Cookie"));
        boolean in = cookie.contains("id=" + session);
        switch (path) {
            case "/login" -> {
                if (x.getRequestMethod().equals("GET")) send(x, 200, "<form action='/login' method=post><input type=hidden name=token value=t1><input name=user><input name=pass></form>");
                else if (body.contains("token=t1") && body.contains("user=ann") && body.contains("pass=s+%26+p")) {
                    x.getResponseHeaders().add("Set-Cookie", "id=" + session + "; Path=/; HttpOnly");
                    x.getResponseHeaders().add("Location", "/home");
                    send(x, 302, "");
                } else send(x, 200, "<div class=error>Wrong password</div>");
            }
            case "/home" -> send(x, 200, in ? "<a href=/logout>Out</a>" : "Hello");
            case "/browse" -> send(x, 200, in ? "<a href=/logout>Out</a><table>"
                    + "<tr class=t><td><i title='Films'></i></td><td><a href='/item?id=1'>Open Film <b>new</b></a></td><td>1.5 GB</td><td>1,024</td><td>7</td><td>2 days ago</td></tr>"
                    + "<tr class=t><td><i title='Films'></i></td><td><a href='/item?id=2'>Something else</a></td><td>3 MB</td><td>0</td><td>0</td><td>1 week ago</td></tr></table>" : "Please sign in");
            case "/item" -> send(x, 200, in ? "<a href=/logout>Out</a><a class=get href='/file.torrent'>Get</a>" : "Please sign in");
            case "/file.torrent" -> send(x, in ? 200 : 403, "d4:infod4:name1:aee");
            case "/api" -> send(x, 200, "{\"data\":{\"list\":[{\"name\":\"A linux\",\"hash\":\"" + HASH.toUpperCase() + "\",\"n\":5,\"bytes\":2048,\"files\":[{\"q\":\"x\"}]},{\"name\":\"No link\"}]}}");
            case "/broken" -> { errors++; send(x, 500, "oops"); }
            default -> {
                Path file = dir.resolve("site" + path);
                if (Files.exists(file)) send(x, 200, Files.readString(file));
                else send(x, 404, "");
            }
        }
    }

    private static void send(HttpExchange x, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) x.getResponseBody().write(bytes);
        x.close();
    }

    private String members() {
        return """
                id: members
                name: Members
                type: private
                links: [%s]
                caps: {categorymappings: [{id: Films, cat: Movies/HD}]}
                login:
                  path: login
                  method: form
                  form: form[action="/login"]
                  inputs: {user: "{{ .Config.username }}", pass: "{{ .Config.password }}"}
                  error: [{selector: div.error}]
                  test: {path: home, selector: 'a[href="/logout"]'}
                search:
                  paths: [{path: browse}]
                  inputs: {q: "{{ .Keywords }}", empty: ""}
                  rows: {selector: tr.t, filters: [{name: andmatch}]}
                  fields:
                    category: {selector: i, attribute: title}
                    title: {selector: "a[href^=\\"/item\\"]", remove: b}
                    details: {selector: "a[href^=\\"/item\\"]", attribute: href}
                    size: {selector: "td:nth-child(3)"}
                    seeders: {selector: "td:nth-child(4)"}
                    leechers: {selector: "td:nth-child(5)"}
                    date: {selector: "td:nth-child(6)", filters: [{name: timeago}]}
                download:
                  selectors: [{selector: "a:contains(\\"Nope\\")"}, {selector: a.get}]
                """.formatted(base);
    }

    private Provider byId(Providers providers, String id) { return providers.list().stream().map(Providers.Listed::provider).filter(p -> p.id().equals(id)).findFirst().orElseThrow(); }
    private Providers.Health health(Providers providers, String id) { return providers.list().stream().filter(l -> l.provider().id().equals(id)).findFirst().orElseThrow().health(); }

    @Test
    void signsInSearchesAndFetchesThroughTheSession() throws Exception {
        Providers providers = new Providers(config, List.of(), base);
        assertNull(providers.add(members()));
        assertEquals(Providers.State.SIGN_IN, health(providers, "members").state());
        assertTrue(providers.active().stream().noneMatch(p -> p.id().equals("members")), "not asked before the user signed in");

        String refused = providers.configure("members", Map.of("username", "ann", "password", "wrong"));
        assertTrue(refused.contains("Wrong password"), refused);
        assertTrue(providers.active().stream().noneMatch(p -> p.id().equals("members")), "refused details are not tried again and again");
        assertNull(providers.configure("members", Map.of("username", "ann", "password", "s & p")));

        Provider members = byId(providers, "members");
        List<Result> found = providers.ask(members, "open film", LONG).found();
        assertEquals(1, found.size());
        Result film = found.getFirst();
        assertEquals("Open Film", film.title());
        assertEquals(Math.round(1.5 * (1 << 30)), film.size());
        assertEquals(1024, film.seeds());
        assertEquals(Type.VIDEO, film.type());
        assertEquals(java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).minusDays(2).getYear(), film.year());
        assertEquals('d', providers.fetch(film).body()[0]);
        assertTrue(asked.contains("GET /browse?q=open+film"), asked.toString());

        session = "two";      // the site forgets everyone
        assertEquals(1, providers.ask(members, "film open", LONG).found().size(), "signs in again by itself");
        assertEquals("", providers.list().stream().filter(l -> l.provider().id().equals("members")).findFirst().orElseThrow().filled().get("password"), "passwords are never shown");
        if (Files.exists(dir.resolve("providers.state"))) assertFalse(Files.readString(dir.resolve("providers.state"), StandardCharsets.ISO_8859_1).contains("s & p"));
        assertFalse(Files.readString(dir.resolve("settings.properties")).contains("ann"));
    }

    private String json(String id, String path) {
        return """
                id: %s
                name: %s
                links: [%s]
                search:
                  paths: [{path: "%s", response: {type: json}}]
                  rows: {selector: data.list}
                  fields:
                    title: {selector: name}
                    infohash: {selector: hash, optional: true}
                    seeders: {selector: n, default: 0}
                    size: {selector: bytes, optional: true}
                """.formatted(id, id, base, path);
    }

    @Test
    void showsAndChangesASiteTheUserAdded() {
        Providers providers = new Providers(config, List.of(), "");
        assertNull(providers.add(json("api", "api")));
        Providers.Site site = providers.site("api");
        assertTrue(site.own());
        assertEquals(base, site.address());
        assertTrue(site.yaml().contains("id: api"), site.yaml());

        assertNull(providers.edit("api", "My \"own\" site", ""));
        assertEquals("My \"own\" site", providers.site("api").name());
        assertNull(providers.edit("api", "", "example.org/sub"));
        assertEquals("https://example.org/sub/", providers.site("api").address());
        assertNotNull(providers.edit("api", "", "not a site at all://"));

        String yaml = providers.site("api").yaml();
        assertNotNull(providers.save("api", yaml.replace("id: api", "id: other")), "the id has to stay");
        assertNotNull(providers.save("api", "just text"));
        assertEquals(yaml, providers.site("api").yaml(), "a refused file changes nothing");
        assertNull(providers.save("api", yaml.replace("https://example.org/sub/", base)));
        assertNull(providers.test("api", "open film"));
        assertTrue(providers.tested("api").contains("found"), providers.tested("api"));

        Providers.Site included = providers.list().stream().filter(l -> !l.own() && l.provider() instanceof SiteProvider).findFirst()
                .map(l -> providers.site(l.provider().id())).orElse(null);
        if (included != null) {
            assertFalse(included.yaml().isBlank());
            assertNotNull(providers.save(included.id(), included.yaml()), "included sites are not changed");
        }
    }

    @Test
    void readsJsonAndUsesPagesAgain() {
        Providers providers = new Providers(config, List.of(), base);
        assertNull(providers.add(json("api", "api")));
        Provider api = byId(providers, "api");
        List<Result> found = providers.ask(api, "x", LONG).found();
        assertEquals(List.of("magnet:?xt=urn:btih:" + HASH + "&dn=A%20linux"), found.stream().map(Result::link).toList(), "a row without a link is no result");
        assertEquals(5, found.getFirst().seeds());
        assertEquals(2048, found.getFirst().size());
        providers.ask(api, "x", LONG);
        assertEquals(1, asked.size(), "the second answer came from memory");
        config.set("providerCacheMinutes", "0");
        Providers fresh = new Providers(config, List.of(), base);
        fresh.ask(byId(fresh, "api"), "x", LONG);
        fresh.ask(byId(fresh, "api"), "x", LONG);
        assertEquals(3, asked.size(), "the user's file is still there after a restart, and nothing is kept");
    }

    @Test
    void restsAProviderThatKeepsFailing() {
        Providers providers = new Providers(config, List.of(), base);
        assertNull(providers.add(json("bad", "broken")));
        Provider bad = byId(providers, "bad");
        for (int i = 0; i < 5; i++) assertNotNull(providers.ask(bad, "x", LONG).problem());
        assertEquals(3, errors);
        assertEquals(Providers.State.RESTING, health(providers, "bad").state());
        assertNotNull(providers.test("bad"));
        assertEquals(4, errors, "a test asks even while it rests");
        providers.turn("bad", false);
        assertTrue(new Providers(config, List.of(), base).active().stream().noneMatch(p -> p.id().equals("bad")), "off stays off");
        providers.remove("bad");
        assertTrue(providers.list().stream().noneMatch(l -> l.provider().id().equals("bad")));
    }

    @Test
    void keepsAPauseAndGivesUpInTime() {
        config.set("providerGapMs", "300");
        config.set("providerCacheMinutes", "0");
        Providers providers = new Providers(config, List.of(), base);
        providers.add(json("api", "api"));
        long start = System.nanoTime();
        for (int i = 0; i < 3; i++) providers.ask(byId(providers, "api"), "x", LONG);
        assertTrue(System.nanoTime() - start >= 590_000_000L);
        config.set("providerGapMs", "5000");
        providers.ask(byId(providers, "api"), "x", LONG);
        assertTrue(providers.ask(byId(providers, "api"), "x", Duration.ofMillis(200)).problem().contains("too long"));
    }

    @Test
    void updatesSitesOnlyWhenWhole() throws IOException {
        Providers providers = new Providers(config, List.of(), base);
        int before = providers.version();
        Path site = Files.createDirectories(dir.resolve("site"));
        String file = json("newcomer", "api");
        Files.writeString(site.resolve("newcomer.yml"), file + "# damaged");
        Files.writeString(site.resolve("index.json"), "{\"version\": 9999, \"files\": {\"newcomer.yml\": \"" + Providers.sha256(file) + "\"}}");
        assertTrue(providers.update().contains("damaged"));
        assertEquals(before, providers.version());
        Files.writeString(site.resolve("newcomer.yml"), file);
        assertEquals("Search sites updated.", providers.update());
        assertEquals("newcomer", byId(new Providers(config, List.of(), base), "newcomer").id(), "kept for the next start");
        assertEquals("Your search sites are up to date.", providers.update());
        assertThrows(IOException.class, () -> Providers.index("{\"version\":1,\"files\":{\"../x.yml\":\"a\"}}"));
    }

    @Test
    void refusesFilesItCannotRun() {
        Providers providers = new Providers(config, List.of(), base);
        assertNotNull(providers.add("just text"));
        assertNotNull(providers.add("id: a\nname: A\nlinks: [ftp://x]\nsearch: {rows: {selector: a}, fields: {title: {selector: a}}}"));
        assertTrue(providers.add(members().replace("  method: form", "  method: form\n  captcha: {type: image}")).contains("captcha"));
        assertNotNull(providers.add(json("ubuntu", "api")), "a bundled site cannot be replaced by a file of the same id");
    }

    @Test
    void bundledSitesMatchTheirIndex() throws IOException {
        Path folder = Path.of("src/main/resources/providers");
        Providers.Index index = Providers.index(Files.readString(folder.resolve("index.json")));
        List<String> files = new ArrayList<>();
        try (var list = Files.newDirectoryStream(folder, "*.yml")) {
            for (Path file : list) {
                files.add(file.getFileName().toString());
                assertEquals(Providers.sha256(Files.readString(file)), index.files().get(file.getFileName().toString()), "run providers-index.sh after changing " + file);
                Definition.read(Files.readString(file));
            }
        }
        assertEquals(java.util.Set.copyOf(files), index.files().keySet());
    }

    @Test
    void archiveAsksForPlainWordsAndReadsTheAnswer() throws Exception {
        Files.createDirectories(dir.resolve("site"));
        Files.writeString(dir.resolve("site/advancedsearch.php"), "{\"response\":{\"docs\":[{\"identifier\":\"notld\",\"title\":\"Night of the Living Dead\",\"item_size\":42,\"mediatype\":\"movies\",\"collection\":[\"feature_films\"],\"year\":1968,"
                + "\"downloads\":900,\"licenseurl\":\"http://creativecommons.org/publicdomain/mark/1.0/\"},{\"identifier\":\"b\",\"mediatype\":\"audio\",\"collection\":[\"librivoxaudio\"],\"year\":\"2001\"}]}}");
        String yaml = Files.readString(Path.of("src/main/resources/providers/internet-archive.yml")).replace("https://archive.org/", base);
        List<Result> found = new SiteProvider(Definition.read(yaml), new Vault(dir.resolve("v")), new Limits(config)).search("Night\" OR *:* (Dead");
        assertEquals(new Result("Night of the Living Dead", 42, -1, -1, "Internet Archive", base + "download/notld/notld_archive.torrent",
                Type.VIDEO, "Movie", "Movie", 1968, 900, "Public domain", base + "services/img/notld", base + "details/notld"), found.getFirst());
        assertEquals("b", found.get(1).title());
        assertEquals(Type.AUDIO, found.get(1).type());
        assertEquals("Audiobook", found.get(1).label());
        assertEquals(base + "services/img/b", found.get(1).image());
        assertEquals(2, asked.size());
        String query = URI.create(asked.getFirst().substring(4)).getQuery();
        assertTrue(query.startsWith("q=title:(night AND or AND dead) AND format:\"Archive+BitTorrent\"") || query.contains("night+AND+or+AND+dead"), query);
        assertFalse(query.contains("*"));
    }

    @Test
    void templatesFollowGo() {
        Map<String, Object> v = Map.of("Keywords", "a b", "Config.free", "", "Categories", List.of("1", "2"));
        assertEquals("a+b", Template.fill("{{ re_replace .Keywords \" \" \"+\" }}", v));
        assertEquals("all", Template.fill("{{ if .Config.free }}free{{ else }}all{{ end }}", v));
        assertEquals("c1=1&c2=1&", Template.fill("{{ range .Categories }}c{{ . }}=1&{{ end }}", v).replace("c.", "c"));
        assertEquals("0:1 1:2 ", Template.fill("{{ range $i, $c := .Categories }}{{ $i }}:{{ $c }} {{ end }}", v));
        assertEquals("yes", Template.fill("{{ if and .Keywords (eq .Keywords \"a b\") }}yes{{ else if .Config.free }}no{{ end }}", v));
        assertEquals("1,2", Template.fill("{{ join .Categories \",\" }}", v));
        assertThrows(IllegalArgumentException.class, () -> Template.fill("{{ if .Keywords }}never closed", v));
    }

    @Test
    void readsHashesSizesAndDates() {
        assertEquals(HASH, InfoHash.of("magnet:?dn=x&xt=urn:btih:" + HASH.toUpperCase()));
        assertEquals("0000000000000000000000000000000000000001", InfoHash.normal("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAB"));
        assertNull(InfoHash.normal("nothing"));
        assertEquals(1_610_612_736L, SiteProvider.size("1.5 GiB"));
        assertEquals(1_234_567L, SiteProvider.size("1,234,567"));
        assertEquals("Sat, 26 Dec 2026 14:05:00 GMT", Filters.date("2026-12-26 14:05", "yyyy-MM-dd HH:mm"));
        assertEquals("Sat, 26 Dec 2026 14:05:00 GMT", Filters.date("26 Dec 2026 02:05 PM", "02 Jan 2006 03:04 PM"));
        assertEquals("Sat, 26 Dec 2026 12:05:00 GMT", Filters.date("2026-12-26 14:05 +02:00", "yyyy-MM-dd HH:mm zzz"));
    }

    /** Asks the real site: mvn test -Dtest=ProvidersTest -Dlive=true */
    @Test
    @EnabledIfSystemProperty(named = "live", matches = "true")
    void liveUbuntu() throws Exception {
        Providers providers = new Providers(config, List.of(), base);
        Providers.Answer answer = providers.ask(byId(providers, "ubuntu"), "ubuntu desktop", Duration.ofSeconds(60));
        assertNull(answer.problem());
        assertTrue(answer.found().size() >= 3, answer.found().toString());
        assertTrue(answer.found().stream().allMatch(r -> r.type() == Type.SYSTEM && r.year() >= 2022));
        assertNotNull(providers.fetch(answer.found().getFirst()).body());
        System.out.println("LIVE " + answer.found().stream().map(Result::title).toList() + " " + health(providers, "ubuntu"));
    }
}
