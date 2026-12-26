package app.bytehole.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Config;
import app.bytehole.net.Search.Result;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/** Gives the site maker nothing but the address of small sites that are laid out in the ways real ones are. */
class SiteMakerTest {
    private static final List<String> THINGS = List.of("Debian 13 amd64 netinst", "Fedora Workstation 43", "Linux Mint 22 Cinnamon", "Arch Linux 2026.12.01", "Big Buck Bunny 4K", "Sintel, the open film");
    private static final String TORRENT = "d4:infod4:name1:aee";

    @TempDir Path dir;
    private HttpServer server;
    private String base;
    private Providers providers;
    private Config config;
    /** From a path and its query or form to a page, or null for "not found". */
    private volatile BiFunction<String, String, String> site;

    private static final String SIGN_IN = "<form method=get action='/s'><input name=x></form><form method=post action='/takelogin'><input type=hidden name=token value=9><input name=user><input type=password name=pw><input type=submit name=go value=Enter></form>";
    private volatile boolean members;
    private volatile int signIns;

    @BeforeEach
    void start() throws IOException {
        config = new Config(dir.resolve("settings.properties"));
        config.set("providerGapMs", "0");
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", x -> {
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String page = site.apply(x.getRequestURI().getPath(), body.isEmpty() ? String.valueOf(x.getRequestURI().getRawQuery()) : "POST " + body);
            // A small site for members: signing in with the right words gives a cookie.
            if (members) {
                boolean in = String.valueOf(x.getRequestHeaders().getFirst("Cookie")).contains("sid=secret");
                String path = x.getRequestURI().getPath();
                if (path.equals("/takelogin")) {
                    signIns++;
                    in = body.contains("token=9") && body.contains("user=ann") && body.contains("pw=p%26ss") && body.contains("go=Enter");
                    if (in) x.getResponseHeaders().add("Set-Cookie", "sid=secret; Path=/");
                    page = in ? "<p>Hello ann" : "<div class=error>Wrong password.</div>" + SIGN_IN;
                } else if (path.equals("/login")) page = SIGN_IN;
                else if (!in) page = path.equals("/") ? "<title>Members</title><a href='/login'>Log in</a><p>For members" : SIGN_IN;
                else page = page + (path.endsWith(".torrent") ? "" : "<a href='/logout'>Log out</a>");
            }
            byte[] bytes = (page == null ? "gone" : page).getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(page == null ? 404 : 200, bytes.length);
            x.getResponseBody().write(bytes);
            x.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        providers = new Providers(config, List.of(), base);
    }

    @AfterEach
    void stop() { server.stop(0); }

    /** The things a search for {@code name} in this query is after, by their number. */
    private static List<Integer> wanted(String query, String name) {
        String word = List.of(query.replace("POST ", "").split("&")).stream().filter(p -> p.startsWith(name + "=")).map(p -> URLDecoder.decode(p.substring(name.length() + 1), StandardCharsets.UTF_8)).findFirst().orElse("").toLowerCase();
        return IntStream.range(0, THINGS.size()).filter(i -> THINGS.get(i).toLowerCase().contains(word)).boxed().toList();
    }

    private Providers.Made make(String address) { return providers.make(address, "", "", ""); }

    private static String magnet(int i) { return "magnet:?xt=urn:btih:" + ("" + i).repeat(40) + "&amp;dn=x"; }

    private List<Result> search(String query) {
        Providers.Listed mine = providers.list().stream().filter(Providers.Listed::own).findFirst().orElseThrow();
        Providers.Answer answer = providers.ask(mine.provider(), query, Duration.ofSeconds(20));
        assertNull(answer.problem());
        return answer.found();
    }

    @Test
    void readsATableInsideALayoutTable() throws Exception {
        site = (path, query) -> switch (path) {
            case "/" -> "<title>Welcome</title><form action='/login' method=post><input name=user><input type=password name=p></form>"
                    + "<form action='/browse.php'><select name=cat><option value=0>All</select><input name=q><input type=submit name=go value=Go></form>";
            case "/browse.php" -> "<table><tr><td><a href='/rules'>Rules of this site and more</a></td><td><table id=list><tr><th>Type</th><th>Name</th><th>Size</th><th title='Seeders'>S</th><th>L</th></tr>"
                    + wanted(query, "q").stream().map(i -> "<tr><td><a href='/browse.php?cat=1'>OS</a></td><td><a href='/details.php?id=" + i + "'>" + THINGS.get(i) + "</a> <a href='" + magnet(i)
                            + "'>Magnet</a> <a href='/get/" + i + ".torrent'>Download</a></td><td>" + (i + 1) + ".5&nbsp;GB</td><td>1,00" + i + "</td><td>" + i + "</td></tr>").collect(Collectors.joining())
                    + "</table></td></tr></table>";
            default -> null;
        };
        Providers.Made made = make(base);
        assertTrue(made.added(), made.said());
        List<Result> found = search("fedora");
        assertEquals(1, found.size(), found.toString());
        Result r = found.getFirst();
        assertEquals("Fedora Workstation 43", r.title());
        assertEquals(Math.round(2.5 * (1L << 30)), r.size());
        assertEquals(1001, r.seeds());
        assertTrue(r.link().startsWith("magnet:?xt=urn:btih:1111"));
        assertEquals(6, search("").size());
    }

    @Test
    void followsResultsToTheirOwnPages() throws Exception {
        site = (path, query) -> {
            if (path.equals("/")) return "<title>Free films | Open Shelf</title><meta property='og:site_name' content='Open Shelf'><a href='/search'>Advanced search</a>";
            if (path.equals("/search")) return "<form method=post><input type=hidden name=token value=7><input type=search name=words></form>"
                    + (query.startsWith("POST") && query.contains("token=7") ? "<div class=results>" + wanted(query, "words").stream().map(i -> "<div class='card c" + i + "'><a href='/item/" + i + "/x'><img src=a></a><h3><a href='/item/" + i + "/x'>"
                            + THINGS.get(i) + "</a></h3><p>" + (300 + i) + " MB, seeders: " + (20 + i) + "</p></div>").collect(Collectors.joining()) + "</div>" : "");
            if (path.startsWith("/item/")) return "<h1>It</h1><a class=btn href='/files/a" + path.charAt(6) + ".torrent?key=1'>Get it</a>";
            return path.startsWith("/files/") ? TORRENT : null;
        };
        Providers.Made made = make(base);
        assertTrue(made.added(), made.said());
        assertTrue(made.said().startsWith("Open Shelf is added"), made.said());
        List<Result> found = search("bunny");
        assertEquals(List.of("Big Buck Bunny 4K"), found.stream().map(Result::title).toList());
        assertEquals(304L << 20, found.getFirst().size());
        assertEquals(24, found.getFirst().seeds());
        assertNotNull(providers.fetch(found.getFirst()).body());
    }

    @Test
    void looksThroughAPlainListWhenThereIsNoSearch() throws Exception {
        site = (path, query) -> path.equals("/pub/") ? "<h1>Index of /pub</h1><pre>" + IntStream.range(0, 6).mapToObj(i -> "<a href='disk-" + "abcdef".charAt(i) + "nna-" + i + ".iso.torrent'>disk-" + "abcdef".charAt(i) + "nna-" + i + ".iso.torrent</a> 2026-01-01 40K\n").collect(Collectors.joining()) + "</pre>"
                : path.endsWith(".torrent") ? TORRENT : null;
        Providers.Made made = make(base + "pub/");
        assertTrue(made.added(), made.said());
        assertTrue(made.said().contains("looks through its list"), made.said());
        assertEquals(List.of("disk-bnna-1.iso"), search("bnna").stream().map(Result::title).toList());
    }

    @Test
    void takesTheAddressOfAResultsPage() throws Exception {
        site = (path, query) -> path.equals("/find") ? "<ul>" + wanted(query, "query").stream().map(i -> "<li><b>" + THINGS.get(i) + "</b> <a href='" + magnet(i) + "'>Magnet link</a></li>").collect(Collectors.joining()) + "</ul>" : null;
        Providers.Made made = make(base + "find?sort=1&query=linux");
        assertTrue(made.added(), made.said());
        assertEquals(List.of("Debian 13 amd64 netinst"), search("debian").stream().map(Result::title).toList());
    }

    private void openForMembers() {
        members = true;
        site = (path, query) -> path.equals("/") ? "<title>Members</title><form action='/find'><input name=q></form>"
                : path.equals("/find") ? "<ul>" + wanted(query, "q").stream().map(i -> "<li><b>" + THINGS.get(i) + "</b> <a href='/t" + i + ".torrent'>Get</a></li>").collect(Collectors.joining()) + "</ul>" : TORRENT;
    }

    @Test
    void signsInWithANameAndPassword() throws Exception {
        openForMembers();
        Providers.Made made = make(base);
        assertTrue(made.account(), made.said());
        made = providers.make(base, "ann", "wrong", "");
        assertFalse(made.added());
        assertTrue(made.said().contains("did not accept the user name and password, saying: Wrong password"), made.said());
        made = providers.make(base, "ann", "p&ss", "");
        assertTrue(made.added(), made.said());
        int before = signIns;
        List<Result> found = search("fedora");
        assertEquals(List.of("Fedora Workstation 43"), found.stream().map(Result::title).toList());
        assertNotNull(providers.fetch(found.getFirst()).body());
        assertEquals(before, signIns, "it is still signed in");
        Providers.Listed mine = providers.list().stream().filter(Providers.Listed::own).findFirst().orElseThrow();
        assertTrue(mine.login());
        assertFalse(mine.filled().containsValue("p&ss"));
        // The user can change it later in the usual place, and is told when it is wrong.
        assertNotNull(providers.configure(mine.provider().id(), java.util.Map.of("username", "ann", "password", "old")));
        assertNull(providers.configure(mine.provider().id(), java.util.Map.of("username", "ann", "password", "p&ss")));
        assertEquals(1, search("sintel").size());
    }

    @Test
    void signsInWithACookie() throws Exception {
        openForMembers();
        assertFalse(providers.make(base, "", "", "sid=stale").added());
        Providers.Made made = providers.make(base, "", "", "Cookie: lang=en; sid=secret");
        assertTrue(made.added(), made.said());
        assertEquals(1, search("mint").size());
        assertEquals(0, signIns);
    }

    @Test
    void sendsPuzzlesToTheBrowser() {
        site = (path, query) -> "<form method=post action='/in'><input name=u><input type=password name=p><div class=g-recaptcha></div></form>";
        assertTrue(providers.make(base, "a", "b", "").said().contains("puzzle"));
        site = (path, query) -> "<form method=post action='https://elsewhere.example/in'><input name=u><input type=password name=p></form>";
        assertTrue(providers.make(base, "a", "b", "").said().contains("somewhere else"));
    }

    @Test
    void detectsPerRowPostersAndSkipsIcons() throws Exception {
        site = (path, query) -> switch (path) {
            case "/" -> "<title>PosterShelf</title><form action='/search'><input name=q></form>";
            case "/search" -> "<table id=list><tr><th>Cover</th><th>Name</th><th>Size</th><th>S</th></tr>"
                    + wanted(query, "q").stream().map(i -> "<tr><td><img class='cat-icon' src='/icons/cat.png' width='16' height='16'>"
                            + "<img class='cover' data-src='/posters/item-" + i + ".jpg' width='80' height='120'></td>"
                            + "<td><a href='/t/" + i + "'>" + THINGS.get(i) + "</a> <a href='" + magnet(i) + "'>Magnet</a></td>"
                            + "<td>" + (i + 1) + ".2 GB</td><td>" + (10 + i) + "</td></tr>").collect(Collectors.joining())
                    + "</table>";
            default -> null;
        };
        Providers.Made made = make(base);
        assertTrue(made.added(), made.said());
        List<Result> found = search("fedora");
        assertEquals(1, found.size());
        assertEquals(base + "posters/item-1.jpg", found.getFirst().image());
    }

    @Test
    void saysPlainlyWhenItCannot() {
        site = (path, query) -> "<p>Hello</p>";
        assertTrue(make(base).said().contains("no search box"));
        site = (path, query) -> "<form action='/in' method=post><input name=u><input type=password name=p></form>";
        assertTrue(make(base).account());
        // Results that lead to no torrent are not good enough.
        site = (path, query) -> path.equals("/") ? "<form><input name=q></form><ul>" + wanted(query, "q").stream().map(i -> "<li>" + THINGS.get(i) + " <a href='/t" + i + ".torrent'>Get</a></li>").collect(Collectors.joining()) + "</ul>" : null;
        Providers.Made made = make(base);
        assertFalse(made.added());
        assertTrue(made.said().contains("no torrents it could use"), made.said());
        assertTrue(make("not an address").said().contains("not a web address"));
        assertTrue(providers.list().stream().noneMatch(Providers.Listed::own));
    }

    /** Works on the real site: mvn test -Dtest=SiteMakerTest -Dlive=true */
    @Test
    @EnabledIfSystemProperty(named = "live", matches = "true")
    void liveUbuntu() throws Exception {
        SiteMaker.Made made = new SiteMaker(new Vault(dir.resolve("v")), new Limits(config), SiteMaker.Account.NONE).make("releases.ubuntu.com/26.04");
        System.out.println("LIVE " + made.found() + " for " + made.word() + "\n" + made.yaml());
        assertTrue(made.found() >= 2);
    }
}
