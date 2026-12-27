package app.bytehole.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class SourcesTest {
    private static List<Rss.Item> rss(String items) throws IOException {
        return Rss.parse(("<?xml version=\"1.0\"?><rss xmlns:torznab=\"http://torznab.com/schemas/2015/feed\"><channel>" + items + "</channel></rss>").getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void readsTorznabAndPlainFeeds() throws IOException {
        Rss.Item item = rss("<item><title>Sintel</title><guid>7</guid><link>http://x/7</link><enclosure url=\"http://x/7.torrent\" length=\"5\" type=\"application/x-bittorrent\"/>"
                + "<size>1000</size><torznab:attr name=\"seeders\" value=\"12\"/><torznab:attr name=\"peers\" value=\"20\"/></item>").getFirst();
        assertEquals(new Rss.Item("Sintel", "http://x/7.torrent", "7", 1000, 12, 20), item);
        assertEquals("magnet:?xt=urn:btih:aa", rss("<item><title>B</title><link>magnet:?xt=urn:btih:aa</link></item>").getFirst().link());
        assertEquals("magnet:?a", rss("<item><title>C</title><link>http://x</link><torznab:attr name=\"magneturl\" value=\"magnet:?a\"/></item>").getFirst().link());

        // Categories, coverurl, pubDate, and image enclosure not clobbering the torrent link
        Rss.Item rich = rss("<item><title>Frieren S01E01</title><guid>9</guid><link>http://x/9.torrent</link>"
                + "<enclosure url=\"https://cdn.example/poster.jpg\" length=\"24000\" type=\"image/jpeg\"/>"
                + "<category>TV/Anime</category><torznab:attr name=\"category\" value=\"5070\"/>"
                + "<pubDate>Fri, 29 Sep 2023 12:00:00 GMT</pubDate><size>420000</size></item>").getFirst();
        assertEquals("http://x/9.torrent", rich.link());
        assertEquals(420000, rich.size());
        assertEquals("https://cdn.example/poster.jpg", rich.image());
        assertEquals(List.of(5070), rich.categoryIds());
        assertEquals(List.of("TV/Anime"), rich.categories());
        assertEquals(2023, rich.year());

        Rss.Item coverAttr = rss("<item><title>Dune</title><link>http://x/dune.torrent</link>"
                + "<torznab:attr name=\"coverurl\" value=\"https://img.example/dune.png\"/></item>").getFirst();
        assertEquals("https://img.example/dune.png", coverAttr.image());
    }

    @Test
    void refusesPagesAndEntityTricks() {
        assertThrows(IOException.class, () -> Rss.parse("<html><p>not a feed".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IOException.class, () -> Rss.parse("<!DOCTYPE r [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><r>&x;</r>".getBytes(StandardCharsets.UTF_8)));
        IOException told = assertThrows(IOException.class, () -> Rss.parse("<error code=\"100\" description=\"Invalid API Key\"/>".getBytes(StandardCharsets.UTF_8)));
        assertTrue(told.getMessage().contains("Invalid API Key"));
    }

    @Test
    void feedWordsMustAllMatch() {
        assertTrue(Feeds.matches("Ubuntu 26.10 Desktop AMD64", "ubuntu desktop -beta"));
        assertFalse(Feeds.matches("Ubuntu 26.10 Desktop beta", "ubuntu desktop -beta"));
        assertFalse(Feeds.matches("Ubuntu 26.10 Server", "ubuntu desktop"));
        assertFalse(Feeds.matches("Anything", " "), "no words means look only");
    }

    @Test
    void readsSearchAnswers() throws IOException {
        var prowlarr = Search.prowlarr("[{\"title\":\"A\",\"size\":9,\"seeders\":3,\"leechers\":1,\"indexer\":\"X\",\"protocol\":\"torrent\",\"downloadUrl\":\"http://p/1\"},{\"title\":\"N\",\"protocol\":\"usenet\",\"downloadUrl\":\"u\"}]");
        assertEquals(List.of(result("A", 9, 3, "X", "http://p/1", Search.Type.OTHER, 0, -1)), prowlarr);

        var rich = Search.prowlarr("[{\"title\":\"Elden Ring\",\"size\":50000,\"seeders\":44,\"leechers\":5,\"grabs\":900,\"indexer\":\"GGn\","
                + "\"protocol\":\"torrent\",\"downloadUrl\":\"http://p/2\",\"publishDate\":\"2022-02-25T00:00:00Z\","
                + "\"posterUrl\":\"https://img.example/elden.jpg\",\"categories\":[{\"id\":4050,\"name\":\"PC/Games\"}]}]");
        assertEquals(1, rich.size());
        Search.Result r = rich.getFirst();
        assertEquals(Search.Type.GAME, r.type());
        assertEquals("PC game", r.label());
        assertEquals("PC", r.sub());
        assertEquals(2022, r.year());
        assertEquals(900, r.popularity());
        assertEquals("https://img.example/elden.jpg", r.image());
        assertThrows(IOException.class, () -> Search.prowlarr("<html>"));
    }

    private static Search.Result result(String title, long size, int seeds, String source, String link, Search.Type type, int year, long popularity) {
        return new Search.Result(title, size, seeds, seeds < 0 ? -1 : 1, source, link, type, "", "", year, popularity, "", "");
    }

    private static List<String> ranked(String query, Search.Result... results) {
        return Ranking.rank(query, List.of(results)).stream().map(Search.Result::title).toList();
    }

    @Test
    void bestMatchBeatsMostSeeds() {
        assertEquals(List.of("Night of the Living Dead", "Living at night with the dead sea"), ranked("night of the living dead",
                result("Living at night with the dead sea", 5, 900, "X", "a", Search.Type.VIDEO, 0, -1), result("Night of the Living Dead", 5, -1, "Y", "b", Search.Type.VIDEO, 1968, 9000)));
        assertEquals(List.of("Ubuntu 26.04 Desktop amd64", "Ubuntu 26.04 Desktop arm64", "Ubuntu 18.04 Desktop amd64", "Kubuntu 26.04 Desktop amd64"), ranked("ubuntu",
                result("Kubuntu 26.04 Desktop amd64", 1, -1, "F", "k", Search.Type.SYSTEM, 2026, -1), result("Ubuntu 18.04 Desktop amd64", 1, -1, "F", "o", Search.Type.SYSTEM, 2018, -1),
                result("Ubuntu 26.04 Desktop arm64", 1, -1, "F", "r", Search.Type.SYSTEM, 2026, -1), result("Ubuntu 26.04 Desktop amd64", 1, -1, "F", "n", Search.Type.SYSTEM, 2026, -1)));
        assertEquals(List.of("Alive", "Alive two"), ranked("alive", result("Alive", 1, 40, "X", "a", Search.Type.OTHER, 0, -1), result("Alive two", 1, 0, "X", "b", Search.Type.OTHER, 0, -1)));
    }

    @Test
    void sameTorrentShowsOnce() {
        assertEquals(1, ranked("sintel", result("Sintel", 7, 3, "X", "magnet:?xt=urn:btih:08ADA5A7A6183AAE1E09D831DF6748D566095A10", Search.Type.VIDEO, 0, -1), result("Sintel film", 7, 90, "Y", "magnet:?dn=s&xt=urn:btih:08ada5a7a6183aae1e09d831df6748d566095a10", Search.Type.VIDEO, 0, -1)).size());
        assertEquals(2, ranked("sintel", result("Sintel", -1, 3, "X", "http://a", Search.Type.VIDEO, 0, -1), result("Sintel", -1, 9, "Y", "http://b", Search.Type.VIDEO, 0, -1)).size());
    }

    private static final String LIST = "<?xml version=\"1.0\"?><rss><channel><title>List</title>"
            + "<item><title>Mint 23 - Cinnamon</title><description>x</description><link>https://f/mint-23.iso.torrent</link><pubDate>Wed, 11 Mar 2026 18:44:05 -0300</pubDate></item>"
            + "<item><title>Audacity 4 &amp; docs</title><link>https://f/audacity.exe.torrent</link></item>"
            + "<item><title>Images</title><category>Dataset</category><infohash>08ADA5A7A6183AAE1E09D831DF6748D566095A10</infohash><link>https://a/details</link><size>123</size></item>"
            + "<item><title>Not a torrent</title><link>https://f/page</link></item></channel></rss>";

    @Test
    void readsPublishedLists() throws IOException {
        List<Search.Result> list = Catalog.read("F", new java.io.ByteArrayInputStream(LIST.getBytes(StandardCharsets.UTF_8)));
        assertEquals(List.of("Mint 23 - Cinnamon", "Audacity 4 & docs", "Images"), list.stream().map(Search.Result::title).toList());
        assertEquals(Search.Type.SYSTEM, list.getFirst().type());
        assertEquals(2026, list.getFirst().year());
        assertTrue(list.get(2).link().startsWith("magnet:?xt=urn:btih:08ada5a7a6183aae1e09d831df6748d566095a10"));
        assertEquals(123, list.get(2).size());
        assertThrows(IOException.class, () -> Catalog.read("F", new java.io.ByteArrayInputStream("<rss><item>".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void searchesAKeptListWithoutTheSite(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Path file = java.nio.file.Files.writeString(dir.resolve("list.txt"), LIST);
        Catalog catalog = new Catalog("F", "http://127.0.0.1:1/", file);
        assertEquals("Mint 23 - Cinnamon", catalog.search("linux mint").getFirst().title());
        assertTrue(catalog.search("nothing like it").isEmpty());
        java.nio.file.Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(0));
        assertEquals(1, new Catalog("F", "http://127.0.0.1:1/", file).search("audacity").size(), "an old list is better than none");
    }

    @Test
    void openFilmsMatchTheirKind() {
        assertEquals(4, OpenFilms.find("open movies").size());
        assertEquals("Sintel", OpenFilms.find("sintel").getFirst().title());
        assertTrue(OpenFilms.find("ubuntu").isEmpty());
    }

    @Test
    void tellsVpnsFromOtherAdapters() throws IOException {
        for (String vpn : new String[] {"wg0 wireguard tunnel", "net7 tap-windows adapter v9", "tun0 tun0", "x nordlynx tunnel", "x proton vpn"}) assertTrue(Vpn.isVpn(vpn), vpn);
        for (String other : new String[] {"eth0 intel(r) ethernet", "net3 teredo tunneling pseudo-interface", "x tailscale tunnel", "wlan0 wi-fi 6 ax201"}) assertFalse(Vpn.isVpn(other), other);
        assertEquals("[fd00:0:0:0:0:0:0:2]:5", Vpn.endpoint(InetAddress.ofLiteral("fd00::2"), 5));
        assertEquals("10.8.0.2:5", Vpn.endpoint(InetAddress.ofLiteral("10.8.0.2"), 5));
        assertEquals(PortCheck.State.OPEN, PortCheck.read("{\"ip\":\"1.2.3.4\",\"port\":5,\"reachable\":true}"));
        assertEquals(PortCheck.State.FAILED, PortCheck.read("[]"));
    }
}
