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
        var archive = Search.archive("{\"response\":{\"docs\":[{\"identifier\":\"notld\",\"title\":\"Night\",\"item_size\":42},{\"identifier\":\"b\",\"title\":[\"One\",\"Two\"]}]}}");
        assertEquals("https://archive.org/download/notld/notld_archive.torrent", archive.getFirst().link());
        assertEquals("One", archive.get(1).title());
        var prowlarr = Search.prowlarr("[{\"title\":\"A\",\"size\":9,\"seeders\":3,\"leechers\":1,\"indexer\":\"X\",\"protocol\":\"torrent\",\"downloadUrl\":\"http://p/1\"},{\"title\":\"N\",\"protocol\":\"usenet\",\"downloadUrl\":\"u\"}]");
        assertEquals(List.of(new Search.Result("A", 9, 3, 1, "X", "http://p/1")), prowlarr);
        assertThrows(IOException.class, () -> Search.prowlarr("<html>"));
        assertFalse(Search.archiveAddress("a\" OR *:* (").contains("*"));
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
