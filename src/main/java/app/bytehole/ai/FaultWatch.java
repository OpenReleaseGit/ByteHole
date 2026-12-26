package app.bytehole.ai;

import app.bytehole.ai.Fault.Kind;
import app.bytehole.core.Format;
import app.bytehole.engine.SessionView;
import app.bytehole.engine.TorrentView;
import app.bytehole.engine.TorrentView.Phase;
import app.bytehole.engine.Verdict;
import app.bytehole.net.Link;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The rules that decide when something is wrong. Each looks at the numbers of this second and has to hold for a while
 * before it counts, so a hiccup is not a fault. A fault is reported once, and again only if it went away for a time
 * and enough time has passed. Nothing here runs the assistant on a clock: no fault, no call.
 */
public final class FaultWatch {
    private static final long REPEAT_SECONDS = 1800, CLEAR_SECONDS = 60;
    private static final double SETTLE = 1 / 90.0;
    private static final int WARM_UP = 60;
    private static final double KB = 1000, MB = 1e6;

    /** What the rules look at besides the session. {@code vpnGuard} is the user's setting. */
    public record Around(Link link, double lineMbps, boolean testing, boolean vpnGuard, boolean limited) {}

    /** How one rule stands for one torrent. Times are in seconds; -1 means never. */
    private static final class Rule {
        long since = -1, clearSince = -1, reported = -1;
        boolean active;
    }

    /** A running average of a speed, which holds still while the speed is far below it. */
    private static final class Usual {
        double rate;
        int samples;

        void add(double now) {
            if (samples++ < WARM_UP) rate += (now - rate) / samples;
            else if (now > rate * 0.6) rate += (now - rate) * SETTLE;
        }

        boolean known() { return samples > WARM_UP && rate > 300 * KB; }
    }

    private final Map<String, Rule> rules = new HashMap<>();
    private final Map<String, Usual> usual = new HashMap<>();
    private final Map<String, Phase> phases = new HashMap<>();
    private final Usual usualTotal = new Usual();
    private Link.Kind lastKind = Link.Kind.UNKNOWN;
    private boolean cableGone;
    private List<Fault> found;
    private long now;

    /** Looks once. Call every second; {@code seconds} is any clock that only moves forward. */
    public List<Fault> look(SessionView s, Around around, long seconds) {
        found = new ArrayList<>();
        now = seconds;
        if (around.testing) {       // a connection test holds the downloads back on purpose
            rules.values().forEach(r -> r.since = -1);
            return found;
        }
        forget(s);
        connection(s, around);
        // Everything below would only repeat that the VPN is off.
        if (!s.guarded()) for (TorrentView t : s.torrents()) torrent(t, s, around);
        return found;
    }

    private void connection(SessionView s, Around a) {
        boolean downloading = s.torrents().stream().anyMatch(t -> t.phase() == Phase.DOWNLOADING);
        Link link = a.link;
        double line = a.lineMbps / 8 * MB, live = s.liveRate();

        check(Kind.VPN_OFF, null, s.guarded(), 5, () -> "Your VPN is off, so everything is paused.", Map.of());
        check(Kind.VPN_UNGUARDED, null, downloading && link.vpn() && !a.vpnGuard, 60,
                () -> "You are on a VPN, but downloads would carry on without it if it dropped.", Map.of());

        if (link.kind() != Link.Kind.UNKNOWN) {
            cableGone = link.kind() == Link.Kind.WIFI && (cableGone || lastKind == Link.Kind.ETHERNET);
            lastKind = link.kind();
        }
        check(Kind.CABLE_LOST, null, downloading && cableGone, 40, () -> "This PC switched from its network cable to Wi-Fi.", Map.of());
        check(Kind.WIFI_WEAK, null, downloading && link.kind() == Link.Kind.WIFI && link.signalPercent() > 0 && link.signalPercent() < 40, 60,
                () -> "Your Wi-Fi signal is only " + link.signalPercent() + "%.", Map.of("signal_percent", link.signalPercent()));
        check(Kind.PORT_CLOSED, null, downloading && !s.reachable() && s.connected() < 20, 300,
                () -> "Few people are connected, and nobody can connect to you.", Map.of("connected", s.connected(), "port_mapped", s.portMapped()));
        check(Kind.DISK_SLOW, null, downloading && s.diskQueue() > 0.8, 30,
                () -> "Data arrives faster than your drive can save it.", Map.of("disk_queue_percent", Math.round(s.diskQueue() * 100)));
        check(Kind.BELOW_LINE, null, downloading && line > 0 && !a.limited && s.connected() >= 20 && live < line * 0.15, 300,
                () -> "Downloads are using " + Format.rate(live) + " of a line that can carry " + Format.rate(line) + ".",
                Map.of("live_bytes_per_second", live, "line_bytes_per_second", line));
        check(Kind.UNSTEADY, null, downloading && !a.limited && usualTotal.known() && swing(s.history()) > 0.8, 60,
                () -> "Your download speed keeps jumping up and down.", Map.of("swing", swing(s.history())));

        long missing = s.torrents().stream().filter(t -> t.phase() == Phase.DOWNLOADING || t.phase() == Phase.QUEUED)
                .mapToLong(t -> t.wanted() - t.done()).sum();
        check(Kind.DISK_LOW, null, downloading && s.freeBytes() >= 0 && s.freeBytes() < missing, 20,
                () -> "Your downloads still need " + Format.size(missing) + ", and the drive has " + Format.size(s.freeBytes()) + " free.",
                Map.of("needed_bytes", missing, "free_bytes", s.freeBytes()));
        if (downloading) usualTotal.add(live);
    }

    private void torrent(TorrentView t, SessionView s, Around a) {
        String name = t.name();
        // A download that just started, resumed or changed state begins with a clean slate.
        if (phases.put(t.id(), t.phase()) != t.phase()) usual.remove(t.id());
        boolean downloading = t.phase() == Phase.DOWNLOADING;
        Usual normal = usual.computeIfAbsent(t.id(), id -> new Usual());
        double live = t.liveRate();
        boolean fullCopyMissing = downloading && t.connected() > 0 && t.verdict() != null && t.verdict().level() == Verdict.Level.BLOCKED;

        check(Kind.FAILED, t, t.phase() == Phase.FAILED, 3, () -> name + " stopped: " + t.error(), Map.of("error", String.valueOf(t.error())));
        check(Kind.SUSPICIOUS, t, t.extra().warning() != null && t.phase() != Phase.DONE && t.phase() != Phase.SEEDING, 2,
                () -> name + " looks suspicious. " + t.extra().warning(), Map.of("app_warning", String.valueOf(t.extra().warning())));
        check(Kind.METADATA_STUCK, t, t.phase() == Phase.METADATA, 120, () -> "Nobody has sent the file list of " + name + " yet.", Map.of("connected", t.connected()));
        check(Kind.NO_PEERS, t, downloading && t.connected() == 0, 120, () -> "Nobody sharing " + name + " can be reached.",
                Map.of("known_seeds", t.swarmSeeds()));
        check(Kind.NO_FULL_COPY, t, fullCopyMissing, 120, () -> name + " cannot finish yet: nobody online has all of it.",
                Map.of("connected", t.connected(), "known_seeds", t.swarmSeeds()));
        check(Kind.NOBODY_SENDS, t, downloading && !fullCopyMissing && t.connected() >= 5 && t.offering() == 0, 120,
                () -> t.connected() + " people are connected for " + name + ", but none is sending.", Map.of("connected", t.connected(), "upload_bytes_per_second", t.uploadRate()));
        check(Kind.STALLED, t, downloading && !fullCopyMissing && t.offering() > 0 && live < 2 * KB, 90, () -> name + " has stopped moving.",
                Map.of("offering", t.offering(), "seeds", t.seeds()));
        check(Kind.BAD_DATA, t, downloading && t.wasted() > 50 * MB && t.wasted() > t.done() * 0.05, 10,
                () -> Format.size(t.wasted()) + " of " + name + " arrived damaged or twice.", Map.of("wasted_bytes", t.wasted(), "done_bytes", t.done()));
        // When the total holds up, the others are simply taking a bigger share.
        check(Kind.SPEED_DROP, t, downloading && !a.limited && normal.known() && t.progress() < 0.97 && live >= 2 * KB && live < normal.rate * 0.35
                        && usualTotal.known() && s.liveRate() < usualTotal.rate * 0.6, 45,
                () -> name + " fell from " + Format.rate(normal.rate) + " to " + Format.rate(live) + ".",
                Map.of("usual_bytes_per_second", normal.rate, "live_bytes_per_second", live));
        if (downloading) normal.add(live);
    }

    private void check(Kind kind, TorrentView t, boolean wrong, int holdSeconds, java.util.function.Supplier<String> text, Map<String, Object> evidence) {
        Rule rule = rules.computeIfAbsent(kind + (t == null ? "" : ":" + t.id()), k -> new Rule());
        if (!wrong) {
            rule.since = -1;
            if (rule.clearSince < 0) rule.clearSince = now;
            if (now - rule.clearSince >= CLEAR_SECONDS) rule.active = false;
            return;
        }
        rule.clearSince = -1;
        if (rule.since < 0) rule.since = now;
        if (rule.active || now - rule.since < holdSeconds || rule.reported >= 0 && now - rule.reported < REPEAT_SECONDS) return;
        rule.active = true;
        rule.reported = now;
        Map<String, Object> facts = new LinkedHashMap<>(evidence);
        facts.put("held_for_seconds", now - rule.since);
        found.add(new Fault(kind, t == null ? null : t.id(), text.get(), facts));
    }

    /** How far the speed strays from its average over the last minutes, as a share of that average. */
    static double swing(float[] history) {
        double sum = 0, squares = 0;
        for (float v : history) sum += v;
        double mean = sum / Math.max(1, history.length);
        if (mean < 300 * KB) return 0;
        for (float v : history) squares += (v - mean) * (v - mean);
        return Math.sqrt(squares / history.length) / mean;
    }

    private void forget(SessionView s) {
        Set<String> ids = new HashSet<>();
        s.torrents().forEach(t -> ids.add(t.id()));
        usual.keySet().retainAll(ids);
        phases.keySet().retainAll(ids);
        rules.keySet().removeIf(key -> key.contains(":") && !ids.contains(key.substring(key.indexOf(':') + 1)));
    }
}
