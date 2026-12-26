package app.bytehole.engine;

import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.swig.settings_pack.bandwidth_mixed_algo_t;
import org.libtorrent4j.swig.settings_pack.bool_types;
import org.libtorrent4j.swig.settings_pack.enc_level;
import org.libtorrent4j.swig.settings_pack.enc_policy;
import org.libtorrent4j.swig.settings_pack.int_types;
import org.libtorrent4j.swig.settings_pack.string_types;

/**
 * libtorrent tuned for download throughput on a desktop PC.
 *
 * <p>Socket buffer sizes are deliberately left at the OS default: setting them explicitly switches off Windows
 * receive-window auto-tuning, which makes distant peers slower. That is a popular "tweak" that backfires.
 */
public final class SpeedProfile {
    public static final int UPLOAD_SLOTS = 16;

    private SpeedProfile() {}

    /** Bytes that may wait for the disk before the engine stops reading from the network. */
    public static int diskQueueBytes(long physicalMemory) {
        long share = physicalMemory / 32;
        return (int) Math.clamp(share, 128L << 20, 768L << 20);
    }

    public static SettingsPack create(int cores, long physicalMemory, int listenPort) {
        SettingsPack s = SettingsPack.defaultSettings();
        s.listenInterfaces("0.0.0.0:" + listenPort + ",[::]:" + listenPort);

        // Find as many peers as possible, quickly.
        on(s, bool_types.enable_dht, bool_types.enable_lsd, bool_types.enable_upnp, bool_types.enable_natpmp,
                bool_types.announce_to_all_trackers, bool_types.announce_to_all_tiers,
                bool_types.dht_aggressive_lookups, bool_types.enable_outgoing_tcp, bool_types.enable_incoming_tcp, bool_types.enable_incoming_utp);
        // Outgoing connections start as TCP only; TorrentEngine adds uTP when peers are scarce.
        s.setBoolean(bool_types.enable_outgoing_utp.swigValue(), false);
        set(s, int_types.num_want, 1000);
        set(s, int_types.max_concurrent_http_announces, 100);
        set(s, int_types.dht_announce_interval, 300);
        set(s, int_types.dht_upload_rate_limit, 64_000);
        set(s, int_types.max_peerlist_size, 20_000);
        set(s, int_types.max_pex_peers, 200);

        // Connect to them fast, drop dead ones sooner, and keep rotating out the slowest.
        set(s, int_types.connections_limit, 1500);
        set(s, int_types.connection_speed, 150);
        set(s, int_types.torrent_connect_boost, 255);
        set(s, int_types.peer_connect_timeout, 8);
        set(s, int_types.handshake_timeout, 8);
        set(s, int_types.min_reconnect_time, 20);
        set(s, int_types.max_failcount, 5);
        set(s, int_types.listen_queue_size, 200);
        set(s, int_types.peer_turnover, 8);
        set(s, int_types.peer_turnover_interval, 120);
        s.setBoolean(bool_types.smooth_connects.swigValue(), false);

        // Deep request pipelines so fast or distant peers are never left waiting for the next request.
        set(s, int_types.max_out_request_queue, 2000);
        set(s, int_types.request_queue_time, 5);
        set(s, int_types.piece_timeout, 10);
        set(s, int_types.request_timeout, 30);
        set(s, int_types.max_web_seed_connections, 16);
        set(s, int_types.urlseed_pipeline_size, 16);
        s.setBoolean(bool_types.strict_end_game_mode.swigValue(), false);

        // Bandwidth. Uploading is what makes other clients send to us, so concentrate it on few enough peers to count.
        set(s, int_types.unchoke_slots_limit, UPLOAD_SLOTS);
        set(s, int_types.num_optimistic_unchoke_slots, 4);
        set(s, int_types.mixed_mode_algorithm, bandwidth_mixed_algo_t.prefer_tcp.swigValue());
        set(s, int_types.download_rate_limit, 0);
        set(s, int_types.upload_rate_limit, 0);
        s.setBoolean(bool_types.rate_limit_ip_overhead.swigValue(), false);
        set(s, int_types.send_buffer_watermark, 3 << 20);
        set(s, int_types.send_buffer_low_watermark, 64 << 10);
        set(s, int_types.send_buffer_watermark_factor, 150);

        // Accept encrypted and plain peers alike; encryption also gets past ISPs that slow recognisable torrents.
        set(s, int_types.out_enc_policy, enc_policy.pe_enabled.swigValue());
        set(s, int_types.in_enc_policy, enc_policy.pe_enabled.swigValue());
        set(s, int_types.allowed_enc_level, enc_level.pe_both.swigValue());

        // Stop waiting on the dead: silent peers and trackers are dropped sooner, and the DHT asks more nodes at once.
        set(s, int_types.peer_timeout, 60);
        set(s, int_types.inactivity_timeout, 120);
        set(s, int_types.tracker_completion_timeout, 20);
        set(s, int_types.tracker_receive_timeout, 8);
        set(s, int_types.stop_tracker_timeout, 2);
        set(s, int_types.dht_search_branching, 10);
        set(s, int_types.connect_seed_every_n_download, 4);
        s.setString(string_types.dht_bootstrap_nodes.swigValue(), "router.bittorrent.com:6881,dht.transmissionbt.com:6881,"
                + "router.utorrent.com:6881,dht.libtorrent.org:25401,dht.aelitis.com:6881");
        // Seedboxes and shared networks put several good peers behind one address.
        on(s, bool_types.allow_multiple_connections_per_ip, bool_types.piece_extent_affinity);

        // Never let disk or hashing be the bottleneck.
        set(s, int_types.aio_threads, Math.clamp(cores, 4, 16));
        set(s, int_types.hashing_threads, Math.clamp(cores / 2, 2, 8));
        set(s, int_types.file_pool_size, 500);
        set(s, int_types.max_queued_disk_bytes, diskQueueBytes(physicalMemory));

        // No queueing: everything the user starts runs now.
        for (int_types limit : new int_types[] {int_types.active_downloads, int_types.active_seeds, int_types.active_limit,
                int_types.active_dht_limit, int_types.active_tracker_limit, int_types.active_lsd_limit}) {
            set(s, limit, -1);
        }
        s.alertQueueSize(10_000);
        return s;
    }

    private static void set(SettingsPack s, int_types key, int value) {
        s.setInteger(key.swigValue(), value);
    }

    private static void on(SettingsPack s, bool_types... keys) {
        for (bool_types key : keys) s.setBoolean(key.swigValue(), true);
    }
}
