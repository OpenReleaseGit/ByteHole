package app.bytehole.dht;

import app.bytehole.core.Config;
import app.bytehole.core.Log;
import app.bytehole.core.Settings;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.libtorrent4j.AlertListener;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.LibTorrent;
import org.libtorrent4j.Pair;
import org.libtorrent4j.SessionHandle;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.Sha1Hash;
import org.libtorrent4j.TcpEndpoint;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.UdpEndpoint;
import org.libtorrent4j.alerts.Alert;
import org.libtorrent4j.alerts.AlertType;
import org.libtorrent4j.alerts.DhtAnnounceAlert;
import org.libtorrent4j.alerts.DhtGetPeersAlert;
import org.libtorrent4j.alerts.DhtGetPeersReplyAlert;
import org.libtorrent4j.alerts.DhtLiveNodesAlert;
import org.libtorrent4j.alerts.DhtSampleInfohashesAlert;
import org.libtorrent4j.alerts.DhtStatsAlert;
import org.libtorrent4j.alerts.SessionStatsAlert;
import org.libtorrent4j.alerts.TorrentAlert;
import org.libtorrent4j.swig.add_torrent_params;
import org.libtorrent4j.swig.alert;
import org.libtorrent4j.swig.error_code;
import org.libtorrent4j.swig.libtorrent;
import org.libtorrent4j.swig.session;
import org.libtorrent4j.swig.session_handle;
import org.libtorrent4j.swig.settings_pack.bool_types;
import org.libtorrent4j.swig.settings_pack.enc_policy;
import org.libtorrent4j.swig.settings_pack.int_types;
import org.libtorrent4j.swig.settings_pack.string_types;
import org.libtorrent4j.swig.torrent_flags_t;
import org.libtorrent4j.swig.torrent_handle;

/**
 * A second libtorrent session, apart from the one that downloads, which only takes part in the DHT. It learns of
 * torrents in three ways: other nodes announce a torrent to it, other nodes ask it who has a torrent, and it asks
 * nodes itself for a sample of the torrents they hold (BEP 51), going from each node to the ones that node names.
 *
 * <p>For a torrent it has not seen before it fetches the description only: the name and the list of files, which peers
 * hand out before anything else. The torrent is added so that it takes no file and downloads no piece, and is removed
 * the moment the description is in. Peers are looked up without announcing, so this PC is never listed as having it.
 */
final class Crawler implements Indexer.Net {
    /** A torrent nobody turns out to have is given up early, so that it does not hold a place the others could use. */
    private static final int FETCH_SECONDS = 45, NO_PEER_SECONDS = 15, PEERS_TRIED = 24;
    private static final int NODES_KEPT = 3000, ASKED_KEPT = 30_000, MOST_FILES = 50_000, ENOUGH_WAITING = 500;
    private static final String ROUTERS = "router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,"
            + "dht.libtorrent.org:25401,dht.aelitis.com:6881";
    private static final int SEED_EVERY_SECONDS = 20, SAVE_EVERY_SECONDS = 600;
    /** A node is asked again no sooner than it says, and never more often than this. One that stays silent waits the longest. */
    private static final long ASK_AGAIN_MILLIS = 30 * 60_000L, SILENT_MILLIS = 6 * 3_600_000L;
    private static final torrent_flags_t OFF = TorrentFlags.AUTO_MANAGED.or_(TorrentFlags.PAUSED);
    /** Takes no file, asks for no piece, and tells nobody that this PC has the torrent. */
    private static final torrent_flags_t ON = TorrentFlags.UPLOAD_MODE.or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD)
            .or_(TorrentFlags.DISABLE_DHT).or_(TorrentFlags.DISABLE_LSD).or_(TorrentFlags.DISABLE_PEX);

    private record Node(String address, int port) {}

    private static final class Fetch {
        final torrent_handle handle;
        final long since = System.nanoTime();
        final AtomicInteger tried = new AtomicInteger();

        Fetch(torrent_handle handle) { this.handle = handle; }
    }

    private final Path scratch, stateFile;
    private final Config config;
    private final int port;
    private final Consumer<SettingsPack> tune;
    private final Harvest harvest;
    private final Consumer<Index.Torrent> found;
    private final SessionManager manager = new SessionManager(false);
    private final Map<String, Fetch> fetches = new ConcurrentHashMap<>();
    private final ConcurrentLinkedDeque<Node> nodes = new ConcurrentLinkedDeque<>();
    private final AtomicInteger nodeCount = new AtomicInteger();
    private final Map<Node, Long> asked = new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Node, Long> eldest) { return size() > ASKED_KEPT; }
    };
    private volatile long dhtNodes, payload;
    private long ticks;
    private double due;

    /** {@code found} is handed every description that comes in. */
    Crawler(Path dir, Config config, int port, Harvest harvest, Consumer<Index.Torrent> found) { this(dir, config, port, harvest, found, settings -> { }); }

    /** {@code tune} has the last word on the session's settings. A test uses it to stay off the real DHT. */
    Crawler(Path dir, Config config, int port, Harvest harvest, Consumer<Index.Torrent> found, Consumer<SettingsPack> tune) {
        this.tune = tune;
        this.scratch = dir.resolve("scratch");
        this.stateFile = dir.resolve("session.state");
        this.config = config;
        this.port = port;
        this.harvest = harvest;
        this.found = found;
        manager.addListener(new Alerts());
    }

    // ---- Starting and stopping ----

    @Override
    public boolean isOpen() { return manager.isRunning(); }

    @Override
    public void open(Pause.Bound bound) {
        try {
            wipe();
            Files.createDirectories(scratch);
        } catch (IOException e) {
            Log.error("The DHT crawler cannot use " + scratch, e);
            return;
        }
        manager.start(restore(settings(bound)));
        // The session turns every kind of alert on when it starts; this needs only what the DHT and a description say.
        SettingsPack quiet = new SettingsPack();
        quiet.setInteger(int_types.alert_mask.swigValue(), alert.error_notification.or_(alert.status_notification)
                .or_(alert.dht_notification).or_(alert.dht_operation_notification).to_int());
        manager.applySettings(quiet);
        ticks = 0;
        Log.info("DHT crawler started on " + bound.listen());
    }

    @Override
    public void close() {
        if (!manager.isRunning()) return;
        session_handle session = manager.swig();
        for (Fetch fetch : fetches.values()) if (fetch.handle.is_valid()) session.remove_torrent(fetch.handle, SessionHandle.DELETE_FILES);
        fetches.clear();
        harvest.release();
        save();
        manager.stop();
        dhtNodes = 0;
        try {
            wipe();
        } catch (IOException e) {
            Log.error("Could not empty " + scratch, e);
        }
        Log.info("DHT crawler stopped");
    }

    private SettingsPack settings(Pause.Bound bound) {
        SettingsPack s = SettingsPack.defaultSettings();
        s.listenInterfaces(bound.listen());
        s.setString(string_types.outgoing_interfaces.swigValue(), bound.outgoing());
        s.setString(string_types.dht_bootstrap_nodes.swigValue(), ROUTERS);
        s.setBoolean(bool_types.enable_dht.swigValue(), true);
        s.setBoolean(bool_types.enable_lsd.swigValue(), false);
        // Being reachable is what makes other nodes announce and ask here, so the port is opened the way the user allows for downloads.
        s.setBoolean(bool_types.enable_upnp.swigValue(), Settings.on(config, "portMapping"));
        s.setBoolean(bool_types.enable_natpmp.swigValue(), Settings.on(config, "portMapping"));
        // A description is a few kilobytes from a handful of peers. This leaves the line to the downloads.
        s.setInteger(int_types.connections_limit.swigValue(), 60);
        s.setInteger(int_types.connection_speed.swigValue(), 12);
        s.setInteger(int_types.unchoke_slots_limit.swigValue(), 1);
        s.setInteger(int_types.download_rate_limit.swigValue(), 256 << 10);
        s.setInteger(int_types.upload_rate_limit.swigValue(), 32 << 10);
        s.setInteger(int_types.peer_connect_timeout.swigValue(), 8);
        s.setInteger(int_types.handshake_timeout.swigValue(), 8);
        int policy = switch (Settings.get(config, "encryption")) {
            case "require" -> enc_policy.pe_forced.swigValue();
            case "off" -> enc_policy.pe_disabled.swigValue();
            default -> enc_policy.pe_enabled.swigValue();
        };
        s.setInteger(int_types.out_enc_policy.swigValue(), policy);
        s.setInteger(int_types.in_enc_policy.swigValue(), policy);
        s.alertQueueSize(5000);
        tune.accept(s);
        return s;
    }

    /** With the nodes it knew last time, the DHT is back in seconds rather than minutes. */
    private SessionParams restore(SettingsPack settings) {
        if (Files.exists(stateFile)) {
            try {
                SessionParams saved = new SessionParams(Files.readAllBytes(stateFile));
                saved.setSettings(settings);
                return saved;
            } catch (IOException | RuntimeException e) {
                Log.error("The saved state of the DHT crawler is unreadable, starting fresh", e);
            }
        }
        return new SessionParams(settings);
    }

    private void save() {
        try {
            Path draft = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
            Files.write(draft, manager.saveState());
            Files.move(draft, stateFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            Log.error("Could not save the state of the DHT crawler", e);
        }
    }

    /** Nothing should ever be written here, and whatever is goes. */
    private void wipe() throws IOException {
        if (!Files.exists(scratch)) return;
        try (Stream<Path> all = Files.walk(scratch)) {
            for (Path path : all.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    // ---- Once a second ----

    @Override
    public void tick(int perMinute) {
        if (!manager.isRunning()) return;
        ticks++;
        session session = manager.swig();
        session.post_session_stats();
        harvest.rate(perMinute);

        for (Map.Entry<String, Fetch> entry : fetches.entrySet()) {
            long seconds = (System.nanoTime() - entry.getValue().since) / 1_000_000_000L;
            if (seconds < (entry.getValue().tried.get() == 0 ? NO_PEER_SECONDS : FETCH_SECONDS)) continue;
            if (fetches.remove(entry.getKey()) != null) finish(entry.getKey(), entry.getValue().handle, false);
        }
        // Without the DHT only a torrent that came with a peer can be fetched; the others would be written off for nothing.
        for (Harvest.Lead lead; (lead = harvest.next(dhtNodes > 0)) != null; ) fetch(session, lead);

        // Asks for samples about as often as descriptions are fetched, and not at all while plenty wait already.
        due = Math.min(5, due + perMinute / 60.0);
        while (due >= 1 && harvest.likely() < ENOUGH_WAITING) {
            due--;
            Node node = nodes.poll();
            if (node == null) break;
            nodeCount.decrementAndGet();
            if (!mayAsk(node)) continue;
            session.dht_sample_infohashes(new UdpEndpoint(node.address(), node.port()).swig(), randomId().swig());
        }
        if (nodes.isEmpty() && ticks % SEED_EVERY_SECONDS == 1) session.post_dht_stats();
        if (ticks % SAVE_EVERY_SECONDS == 0) save();
    }

    private synchronized boolean mayAsk(Node node) {
        long now = System.currentTimeMillis();
        Long again = asked.get(node);
        if (again != null && now < again) return false;
        asked.put(node, now + SILENT_MILLIS);
        return true;
    }

    private synchronized void answered(Node node, long intervalSeconds) {
        asked.put(node, System.currentTimeMillis() + Math.clamp(intervalSeconds * 1000, ASK_AGAIN_MILLIS, SILENT_MILLIS));
    }

    private synchronized boolean askedLately(Node node) {
        Long again = asked.get(node);
        return again != null && System.currentTimeMillis() < again;
    }

    private void learn(List<Pair<Sha1Hash, UdpEndpoint>> named) {
        for (Pair<Sha1Hash, UdpEndpoint> each : named) {
            if (nodeCount.get() >= NODES_KEPT) return;
            Node node = new Node(each.second.address().toString(), each.second.port());
            if (node.port() <= 0 || askedLately(node)) continue;
            nodes.add(node);
            nodeCount.incrementAndGet();
        }
    }

    private static Sha1Hash randomId() {
        byte[] id = new byte[20];
        ThreadLocalRandom.current().nextBytes(id);
        return Sha1Hash.fromBytes(id);
    }

    // ---- Fetching a description ----

    private void fetch(session session, Harvest.Lead lead) {
        error_code error = new error_code();
        add_torrent_params params = libtorrent.parse_magnet_uri("magnet:?xt=urn:btih:" + lead.hash(), error);
        if (error.value() != 0) {
            harvest.done(lead.hash(), false);
            return;
        }
        params.setSave_path(scratch.toString());
        params.setFlags(params.getFlags().and_(OFF.inv()).or_(ON));
        torrent_handle handle = session.add_torrent(params, error);
        if (error.value() != 0 || !handle.is_valid()) {
            harvest.done(lead.hash(), false);
            return;
        }
        Fetch fetch = new Fetch(handle);
        fetches.put(lead.hash(), fetch);
        if (lead.peer() != null) connect(fetch, lead.peer());
        // Only asks who has it. The torrent's own DHT announce, which would also list this PC as a peer, is switched off above.
        session.dht_get_peers(handle.info_hash());
    }

    private static void connect(Fetch fetch, String peer) {
        int colon = peer.lastIndexOf(':');
        if (fetch.tried.incrementAndGet() > PEERS_TRIED || colon < 1) return;
        try {
            fetch.handle.connect_peer(new TcpEndpoint(peer.substring(0, colon).replaceAll("[\\[\\]]", ""), Integer.parseInt(peer.substring(colon + 1))).swig());
        } catch (RuntimeException e) {
            // An address libtorrent will not take is one peer less to try.
        }
    }

    private void finish(String hash, torrent_handle handle, boolean got) {
        if (handle.is_valid() && manager.isRunning()) manager.swig().remove_torrent(handle, SessionHandle.DELETE_FILES);
        harvest.done(hash, got);
    }

    /** Reads what the index keeps. Called while the alert is still valid, so everything is copied out here. */
    private static Index.Torrent describe(String hash, TorrentInfo info) {
        FileStorage storage = info.files();
        List<String> files = new ArrayList<>();
        long size = 0;
        for (int i = 0; i < storage.numFiles(); i++) {
            String path = storage.filePath(i).replace('\\', '/');
            // Padding only lines files up on piece borders. It is not something anyone gets, so it counts for nothing.
            if (storage.padFileAt(i) || path.contains("/.pad/") || path.startsWith(".pad/") || path.contains("_____padding_file_")) continue;
            size += storage.fileSize(i);
            if (files.size() < MOST_FILES) files.add(path);
        }
        return new Index.Torrent(hash, info.name(), size, files);
    }

    /** Bytes of torrent content this session has received. It asks for none, so this stays 0. */
    long payloadBytes() { return payload; }

    int fetching() { return fetches.size(); }

    // ---- Alerts, delivered on libtorrent's own thread ----

    private final class Alerts implements AlertListener {
        private final int nodesIdx = LibTorrent.findMetricIdx("dht.dht_nodes");
        private final int payloadIdx = LibTorrent.findMetricIdx("net.recv_payload_bytes");

        @Override
        public int[] types() {
            return new int[] {AlertType.DHT_ANNOUNCE.swig(), AlertType.DHT_GET_PEERS.swig(), AlertType.DHT_SAMPLE_INFOHASHES.swig(),
                    AlertType.DHT_LIVE_NODES.swig(), AlertType.DHT_STATS.swig(), AlertType.DHT_GET_PEERS_REPLY.swig(),
                    AlertType.METADATA_RECEIVED.swig(), AlertType.SESSION_STATS.swig(), AlertType.LISTEN_FAILED.swig()};
        }

        @Override
        public void alert(Alert<?> alert) {
            try {
                handle(alert);
            } catch (RuntimeException e) {
                Log.error("DHT alert " + alert.type() + " failed", e);
            }
        }

        private void handle(Alert<?> alert) {
            switch (alert.type()) {
                case DHT_ANNOUNCE -> {
                    DhtAnnounceAlert said = (DhtAnnounceAlert) alert;
                    String ip = said.ip().toString();
                    harvest.offer(said.infoHash().toHex(), (ip.contains(":") ? "[" + ip + "]" : ip) + ":" + said.port(), Harvest.Heard.ANNOUNCED);
                }
                case DHT_GET_PEERS -> harvest.offer(((DhtGetPeersAlert) alert).infoHash().toHex(), null, Harvest.Heard.ASKED);
                case DHT_SAMPLE_INFOHASHES -> {
                    DhtSampleInfohashesAlert sample = (DhtSampleInfohashesAlert) alert;
                    answered(new Node(sample.endpoint().address().toString(), sample.endpoint().port()), sample.interval() / 1000);
                    for (Sha1Hash hash : sample.samples()) harvest.offer(hash.toHex(), null, Harvest.Heard.SAMPLED);
                    learn(sample.nodes());
                }
                case DHT_LIVE_NODES -> learn(((DhtLiveNodesAlert) alert).nodes());
                // The only way to the nodes this session knows is to ask for them by its own id, which these statistics carry.
                case DHT_STATS -> manager.swig().dht_live_nodes(((DhtStatsAlert) alert).swig().getNid());
                case DHT_GET_PEERS_REPLY -> {
                    DhtGetPeersReplyAlert reply = (DhtGetPeersReplyAlert) alert;
                    Fetch fetch = fetches.get(reply.infoHash().toHex());
                    if (fetch == null) return;
                    for (TcpEndpoint peer : reply.peers()) {
                        if (fetch.tried.incrementAndGet() > PEERS_TRIED) break;
                        fetch.handle.connect_peer(peer.swig());
                    }
                }
                case METADATA_RECEIVED -> {
                    TorrentHandle handle = ((TorrentAlert<?>) alert).handle();
                    String hash = handle.swig().info_hash().to_hex();
                    Fetch fetch = fetches.remove(hash);
                    if (fetch == null) return;
                    TorrentInfo info = handle.torrentFile();
                    // A private torrent asks not to be spread through the DHT, so it is not listed either.
                    boolean wanted = info != null && !info.isPrivate() && !info.name().isBlank();
                    if (wanted) found.accept(describe(hash, info));
                    finish(hash, fetch.handle, wanted);
                }
                case SESSION_STATS -> {
                    SessionStatsAlert stats = (SessionStatsAlert) alert;
                    dhtNodes = stats.value(nodesIdx);
                    payload = stats.value(payloadIdx);
                }
                case LISTEN_FAILED -> Log.info("DHT crawler: " + alert.message());
                default -> { }
            }
        }
    }
}
