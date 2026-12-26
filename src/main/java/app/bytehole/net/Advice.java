package app.bytehole.net;

import java.util.ArrayList;
import java.util.List;

/** What the connection means for download speed, in plain words. */
public record Advice(Level level, String label, List<String> tips) {
    public enum Level { GOOD, WARN, BAD }

    /**
     * @param lineMbps the internet line's measured speed, or 0 if it was never tested
     * @param liveBytesPerSecond the current download rate
     */
    public static Advice of(Link link, double lineMbps, double liveBytesPerSecond) {
        List<String> tips = new ArrayList<>();
        Level level = Level.GOOD;
        String label;
        switch (link.kind()) {
            case WIFI -> {
                level = Level.WARN;
                label = join("Wi-Fi", link.band().isEmpty() ? "" : link.band() + " GHz", speed(link.mbps()));
                tips.add("Wi-Fi shares the air and resends lost packets, which costs speed. A network cable is faster and steadier"
                        + (link.hasEthernetPort() ? ", and this PC has a port for one." : "."));
                if (link.signalPercent() > 0 && link.signalPercent() < 50) {
                    level = Level.BAD;
                    tips.add("The signal is only " + link.signalPercent() + "%. Move closer to the router.");
                }
                if (link.band().equals("2.4")) tips.add("You are on the crowded 2.4 GHz band. Join the 5 GHz network if your router has one.");
            }
            case ETHERNET -> {
                label = join("Ethernet", speed(link.mbps()));
                if (link.mbps() > 0 && link.mbps() <= 100) {
                    level = Level.WARN;
                    tips.add("The cable link runs at " + link.mbps() + " Mbps, about " + link.mbps() / 8 + " MB/s at most. "
                            + "A Cat 5e or better cable in a gigabit port gives ten times that.");
                } else {
                    tips.add("Wired is the best case for downloads.");
                }
            }
            case MOBILE -> {
                level = Level.WARN;
                label = join("Mobile data", speed(link.mbps()));
                tips.add("Mobile data is usually metered and blocks incoming peers. Use a cable or Wi-Fi for large downloads.");
            }
            default -> label = link.vpn() ? "VPN" : "Connection";
        }
        if (link.vpn()) {
            tips.add("A VPN is carrying your traffic. Its speed is your ceiling, and peers can only reach you if it forwards a port.");
        }
        double liveMbps = liveBytesPerSecond * 8 / 1e6;
        if (link.mbps() > 0 && liveMbps > link.mbps() * 0.8) {
            tips.add("Downloads are filling this link. Only a faster link raises the speed now.");
        } else if (lineMbps > 0 && liveMbps > lineMbps * 0.85) {
            tips.add("You are using all of your internet line, measured at " + speed(Math.round(lineMbps)) + ".");
        }
        return new Advice(level, label, List.copyOf(tips));
    }

    static String speed(long mbps) {
        if (mbps <= 0) return "";
        if (mbps < 1000) return mbps + " Mbps";
        return (mbps % 1000 == 0 ? Long.toString(mbps / 1000) : Double.toString(Math.round(mbps / 100.0) / 10.0)) + " Gbps";
    }

    private static String join(String... parts) {
        return String.join(" · ", java.util.Arrays.stream(parts).filter(p -> !p.isEmpty()).toList());
    }
}
