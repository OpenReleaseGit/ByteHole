package app.bytehole.engine;

import app.bytehole.core.Format;
import app.bytehole.net.Link;

/** Says in plain words what is limiting a download right now. */
public record Verdict(Level level, String headline, String detail) {
    public enum Level { GOOD, WAITING, LIMITED, BLOCKED }

    /** Everything the diagnosis looks at, for one downloading torrent. */
    public record Facts(boolean hasMetadata, int connected, int seeds, int offering, int sending, int trackedSeeds,
                        float copies, double liveRate, double lineRate, double linePeak, double diskQueueFill,
                        boolean reachable, long uptimeSeconds, Line line) {}

    /** What the data travels through. {@code limit} is the user's own cap in bytes per second, 0 for none. */
    public record Line(Link link, double lineMbps, int limit, boolean gentle) {
        public static final Line UNKNOWN = new Line(Link.UNKNOWN, 0, 0, false);
    }

    public static Verdict of(Facts f) {
        if (f.connected == 0) {
            return f.uptimeSeconds < 60
                    ? new Verdict(Level.WAITING, "Finding peers", "Asking trackers, DHT and your local network.")
                    : new Verdict(Level.BLOCKED, "No peers reachable",
                            "Nobody sharing this is online, or a firewall or VPN is blocking torrent traffic.");
        }
        if (!f.hasMetadata) {
            return new Verdict(Level.WAITING, "Fetching file list", "Magnet links get this from other peers first.");
        }
        if (f.diskQueueFill > 0.8) {
            return new Verdict(Level.LIMITED, "Your drive is the bottleneck",
                    "Data arrives faster than it can be written. Download to an SSD to go faster.");
        }
        if (f.seeds == 0 && f.copies >= 0 && f.copies < 1) {
            return new Verdict(Level.BLOCKED, "No complete copy online",
                    "The connected peers hold " + Math.round(Math.floor(f.copies * 100)) + "% between them. It cannot finish until a seed returns.");
        }
        Line line = f.line;
        Link link = line.link;
        double mbps = f.lineRate * 8 / 1e6;
        if (line.limit > 0 && f.lineRate > line.limit * 0.85) {
            return new Verdict(Level.LIMITED, "Your own speed limit is the bottleneck", "Downloads are held to " + Format.rate(line.limit)
                    + (line.gentle ? " by your schedule. Full speed returns when it ends." : ". Raise or remove the limit in Settings."));
        }
        // Wi-Fi carries at most about two thirds of the speed it advertises.
        if (link.kind() == Link.Kind.WIFI && link.mbps() > 0 && mbps > link.mbps() * 0.5) {
            return new Verdict(Level.LIMITED, "Your Wi-Fi is the bottleneck",
                    "This is about all a " + link.mbps() + " Mbps Wi-Fi link can carry. A network cable would be faster.");
        }
        if (link.kind() == Link.Kind.ETHERNET && link.mbps() > 0 && mbps > link.mbps() * 0.85) {
            return new Verdict(Level.GOOD, "Your network cable is full", "The link runs at " + link.mbps() + " Mbps, and downloads are using all of it.");
        }
        if (line.lineMbps > 0 && mbps > line.lineMbps * 0.85) {
            return new Verdict(Level.GOOD, "Your internet line is full", link.vpn()
                    ? "You are using all your VPN can carry. Another VPN server may be faster." : "You are using everything your internet plan gives you.");
        }
        if (link.kind() == Link.Kind.WIFI && link.signalPercent() > 0 && link.signalPercent() < 40) {
            return new Verdict(Level.LIMITED, "Your Wi-Fi signal is weak",
                    "At " + link.signalPercent() + "% signal, data gets lost and sent again. Move closer to the router or use a cable.");
        }
        if (f.linePeak > 1_000_000 && f.lineRate > f.linePeak * 0.9) {
            return new Verdict(Level.GOOD, "At full pull",
                    "Within 10% of the fastest this connection has gone this session.");
        }
        if (f.offering == 0) {
            return new Verdict(Level.WAITING, "Waiting in line at " + count(f.connected, "peer"),
                    "Connected, but none has given you an upload slot yet." + portHint(f));
        }
        if (!f.reachable && link.vpn()) {
            return new Verdict(Level.LIMITED, "Your VPN keeps peers out",
                    "Peers can only connect to you if the VPN forwards a port. Turn that on in the VPN app, and set the same port in Settings, Advanced.");
        }
        if (!f.reachable) {
            return new Verdict(Level.LIMITED, "Nobody can connect to you",
                    "No incoming connection yet, so peers behind firewalls are out of reach. Allow the app in Windows Firewall and turn on UPnP in your router.");
        }
        double each = f.sending > 0 ? f.liveRate / f.sending : 0;
        return new Verdict(Level.LIMITED, "The swarm is the bottleneck",
                f.offering + " of " + count(f.connected, "peer") + " will send to you, averaging " + Format.rate(each)
                        + " each. More seeds are the only thing that raises this.");
    }

    private static String portHint(Facts f) {
        return f.reachable ? "" : " An open port would let more peers reach you.";
    }

    private static String count(int n, String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }
}
