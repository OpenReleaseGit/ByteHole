package app.bytehole.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class AdviceTest {
    @Test
    void weakWifiIsFlaggedAndPointsToTheCable() {
        Link link = Link.parse(Map.of("media", "Native 802.11", "type", "71", "speed", "72000000", "signal", "41",
                "radio", "802.11n", "band", "2,4", "port", "True", "description", "Intel Wi-Fi 6 AX201"));
        Advice advice = Advice.of(link, 0, 0);
        assertEquals(Link.Kind.WIFI, link.kind());
        assertEquals(Advice.Level.BAD, advice.level());
        assertEquals("Wi-Fi · 2.4 GHz · 72 Mbps", advice.label());
        assertTrue(advice.tips().get(0).contains("this PC has a port"));
        assertTrue(advice.tips().stream().anyMatch(tip -> tip.contains("41%")));
        assertTrue(advice.tips().stream().anyMatch(tip -> tip.contains("2.4 GHz band")));
    }

    @Test
    void gigabitCableIsGood() {
        Advice advice = Advice.of(Link.parse(Map.of("media", "802.3", "type", "6", "speed", "1000000000")), 0, 0);
        assertEquals(Advice.Level.GOOD, advice.level());
        assertEquals("Ethernet · 1 Gbps", advice.label());
    }

    @Test
    void slowCableLinkIsExplained() {
        Advice advice = Advice.of(Link.parse(Map.of("media", "802.3", "speed", "100000000")), 0, 0);
        assertEquals(Advice.Level.WARN, advice.level());
        assertTrue(advice.tips().get(0).contains("100 Mbps"));
    }

    @Test
    void vpnAndFullLineAreMentioned() {
        Link vpn = Link.parse(Map.of("type", "53", "description", "WireGuard Tunnel", "speed", "0"));
        assertTrue(vpn.vpn());
        assertTrue(Advice.of(vpn, 0, 0).tips().stream().anyMatch(tip -> tip.contains("VPN")));
        Link cable = Link.parse(Map.of("media", "802.3", "speed", "1000000000"));
        assertTrue(Advice.of(cable, 100, 12_000_000).tips().stream().anyMatch(tip -> tip.contains("all of your internet line")));
        assertTrue(Advice.of(cable, 0, 110_000_000).tips().stream().anyMatch(tip -> tip.contains("filling this link")));
    }

    @Test
    void nothingKnownStillGivesALabel() {
        assertEquals("Connection", Advice.of(Link.parse(Map.of()), 0, 0).label());
        assertEquals("2.5 Gbps", Advice.speed(2500));
    }
}
