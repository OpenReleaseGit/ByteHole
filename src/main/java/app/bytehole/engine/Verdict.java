package app.bytehole.engine;

import app.bytehole.core.Format;

/** Says in plain words what is limiting a download right now. */
public record Verdict(Level level, String headline, String detail) {
    public enum Level { GOOD, WAITING, LIMITED, BLOCKED }

    /** Everything the diagnosis looks at, for one downloading torrent. */
    public record Facts(boolean hasMetadata, int connected, int seeds, int offering, int sending, int trackedSeeds,
                        float copies, double liveRate, double lineRate, double linePeak, double diskQueueFill,
                        boolean reachable, long uptimeSeconds) {}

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
        if (f.linePeak > 1_000_000 && f.lineRate > f.linePeak * 0.9) {
            return new Verdict(Level.GOOD, "At full pull",
                    "Within 10% of the fastest this connection has gone this session.");
        }
        if (f.offering == 0) {
            return new Verdict(Level.WAITING, "Waiting in line at " + count(f.connected, "peer"),
                    "Connected, but none has given you an upload slot yet." + portHint(f));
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
