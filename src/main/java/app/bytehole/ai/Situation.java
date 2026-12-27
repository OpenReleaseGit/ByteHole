package app.bytehole.ai;

import app.bytehole.Checks;
import app.bytehole.core.Config;
import app.bytehole.core.Settings;
import app.bytehole.engine.SessionView;
import app.bytehole.engine.TorrentView;
import app.bytehole.net.Link;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Describes the app to the assistant as plain facts with units in their names. Leaves out what it has no use for and
 * the user may not want to share: addresses of peers, folder paths, keys, and the names of adapters.
 */
final class Situation {
    private static final String[] SHOWN = {"maxConnections", "requestQueue", "connectRate", "utp", "activeDownloads", "downLimitKb", "upLimitKb", "guardUplink",
            "gentle", "gentleFrom", "gentleTo", "gentleDownKb", "gentleUpKb", "vpnGuard", "encryption", "dht", "lsd", "portMapping", "extraTrackers", "seedAfter",
            "sequential", "preallocate", "defenderScan", "reviewAdds"};

    private Situation() {}

    static Map<String, Object> session(SessionView s, Link link, Checks checks, Config config, boolean overdrive) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("download_bytes_per_second", s.liveRate());
        out.put("average_last_minute_bytes_per_second", Tuner.mean(s.history(), 60));
        out.put("best_this_session_bytes_per_second", s.linePeak());
        out.put("upload_bytes_per_second", s.uploadRate());
        out.put("peers_connected", s.connected());
        out.put("dht_nodes", s.dhtNodes());
        out.put("others_can_connect_in", s.reachable());
        out.put("router_opened_port", s.portMapped());
        out.put("disk_queue_percent", Math.round(s.diskQueue() * 100));
        out.put("download_drive_free_bytes", s.freeBytes() < 0 ? null : s.freeBytes());
        out.put("slowed_by_schedule", s.gentle());
        out.put("stopped_by_vpn_guard", s.guarded());

        Map<String, Object> net = new LinkedHashMap<>();
        net.put("kind", link.kind().name().toLowerCase());
        net.put("link_mbps", link.mbps() > 0 ? link.mbps() : null);
        if (link.kind() == Link.Kind.WIFI) {
            net.put("signal_percent", link.signalPercent());
            net.put("band_ghz", link.band());
            net.put("radio", link.radio());
        }
        net.put("pc_has_cable_port", link.hasEthernetPort());
        net.put("vpn_active", link.vpn());
        net.put("measured_internet_mbps", checks.line.mbps() > 0 ? checks.line.mbps() : null);
        net.put("measured_upload_mbps", checks.line.upMbps() > 0 ? checks.line.upMbps() : null);
        net.put("port_test", checks.port.state().name().toLowerCase());
        if (!checks.wifi.result().text().isEmpty()) net.put("wifi_test", checks.wifi.result().text());
        out.put("network", net);

        Map<String, Object> settings = new LinkedHashMap<>();
        for (String key : SHOWN) settings.put(key, Settings.get(config, key));
        settings.put("overdrive", overdrive);
        out.put("settings", settings);
        return out;
    }

    static List<Object> torrents(SessionView s) {
        List<Object> out = new ArrayList<>();
        int place = 0;
        for (TorrentView t : s.torrents()) out.add(torrent(t, place++));
        return out;
    }

    static Map<String, Object> torrent(TorrentView t, int place) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", t.id());
        out.put("name", t.name());
        out.put("queue_place", place);
        out.put("state", t.phase().name().toLowerCase());
        out.put("progress_percent", Math.round(t.progress() * 1000) / 10.0);
        out.put("size_bytes", t.wanted());
        if (t.isActiveDownload()) {
            out.put("download_bytes_per_second", t.liveRate());
            out.put("stored_bytes_per_second", t.trueRate() < 0 ? null : t.trueRate());
            out.put("average_bytes_per_second", t.averageRate() < 0 ? null : t.averageRate());
            long left = t.secondsLeft() > 0 ? t.secondsLeft() : t.liveSecondsLeft();
            out.put("seconds_left", left > 0 ? left : null);
            out.put("peers_connected", t.connected());
            out.put("seeds_connected", t.seeds());
            out.put("seeds_known", t.swarmSeeds());
            out.put("peers_willing_to_send", t.offering());
        }
        out.put("upload_bytes_per_second", t.uploadRate());
        out.put("wasted_bytes", t.wasted());
        if (t.verdict() != null) out.put("app_verdict", t.verdict().headline() + ". " + t.verdict().detail());
        if (t.error() != null) out.put("error", t.error());
        if (t.extra().warning() != null) out.put("app_warning", t.extra().warning());
        return out;
    }
}
