package app.bytehole.engine;

import app.bytehole.core.Config;
import app.bytehole.core.Format;
import app.bytehole.core.Home;
import app.bytehole.core.Log;
import app.bytehole.core.Settings;
import app.bytehole.engine.TorrentView.FileView;
import app.bytehole.engine.TorrentView.PeerView;
import app.bytehole.engine.TorrentView.Phase;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.AlertListener;
import org.libtorrent4j.AnnounceEntry;
import org.libtorrent4j.ErrorCode;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.LibTorrent;
import org.libtorrent4j.PeerInfo;
import org.libtorrent4j.Priority;
import org.libtorrent4j.SessionHandle;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.TcpEndpoint;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.TorrentStatus;
import org.libtorrent4j.alerts.Alert;
import org.libtorrent4j.alerts.AlertType;
import org.libtorrent4j.alerts.FileErrorAlert;
import org.libtorrent4j.alerts.IncomingConnectionAlert;
import org.libtorrent4j.alerts.SaveResumeDataAlert;
import org.libtorrent4j.alerts.SessionStatsAlert;
import org.libtorrent4j.alerts.TorrentAlert;
import org.libtorrent4j.swig.add_torrent_params;
import org.libtorrent4j.swig.byte_vector;
import org.libtorrent4j.swig.error_code;
import org.libtorrent4j.swig.libtorrent;
import org.libtorrent4j.swig.peer_info;
import org.libtorrent4j.StorageMode;
import org.libtorrent4j.swig.settings_pack.bool_types;
import org.libtorrent4j.swig.settings_pack.enc_policy;
import org.libtorrent4j.swig.settings_pack.int_types;
import org.libtorrent4j.swig.status_flags_t;

/**
 * Owns the libtorrent session. All engine work happens on one thread; the UI submits commands and reads the
 * {@link SessionView} published once a second.
 */
public final class TorrentEngine implements Downloads, AutoCloseable {
    private static final int HISTORY_SECONDS = 180;
    private static final int SAVE_EVERY_SECONDS = 60;
    private static final int HUNT_EVERY_SECONDS = 120;
    private static final int PROBE_EVERY_SECONDS = 4;
    private static final int SCARCE_PEERS = 40, SCARCE_AFTER_SECONDS = 45;
    private static final InetSocketAddress LATENCY_TARGET = new InetSocketAddress("1.1.1.1", 443);
    private static final status_flags_t STATUS_FIELDS = TorrentHandle.QUERY_NAME
            .or_(TorrentHandle.QUERY_DISTRIBUTED_COPIES).or_(TorrentHandle.QUERY_ACCURATE_DOWNLOAD_COUNTERS);
    private static final int REMOTE_CHOKED = peer_info.remote_choked.to_int();
    private static final int CONNECTING = peer_info.connecting.to_int() | peer_info.handshake.to_int();

    /** Mutable per-torrent state; engine thread only. */
    private static final class Entry {
        final String id;
        final TorrentHandle handle;
        final TrueSpeed trueSpeed = new TrueSpeed();
        final long addedNanos = System.nanoTime();
        boolean metadataHandled;
        boolean stoppedAfterFinish;

        Entry(String id, TorrentHandle handle) {
            this.id = id;
            this.handle = handle;
        }
    }

    private final Home home;
    private final Config config;
    private final Trackers trackers;
    private final SessionManager manager = new SessionManager(false);
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "engine"));
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Set<String> pendingSaves = ConcurrentHashMap.newKeySet();
    private final Set<String> removed = ConcurrentHashMap.newKeySet();
    private final Queue<String> notices = new ConcurrentLinkedQueue<>();
    private final UploadGovernor governor = new UploadGovernor();
    private final TrueSpeed sessionSpeed = new TrueSpeed();
    private final float[] history = new float[HISTORY_SECONDS];
    private final int diskQueueLimit;
    private int port;

    private SessionHandle session;
    private long sessionGained;
    private final Map<String, Long> lastHeld = new LinkedHashMap<>();
    private double linePeak;
    private int uploadCap, governedCap;
    private long ticks;
    private long downloadingSeconds;
    private boolean outgoingUtp;

    private volatile SessionView view = SessionView.EMPTY;
    private volatile String focusedId;
    private volatile boolean portMapped;
    private volatile long queuedWriteBytes, piecesPassed, dhtNodes;
    private volatile boolean reachable;
    private volatile double latencyMs;
    private volatile boolean closed;

    public TorrentEngine(Home home, Config config) {
        this.home = home;
        this.config = config;
        this.trackers = new Trackers(home.trackers());
        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        this.diskQueueLimit = SpeedProfile.diskQueueBytes(os.getTotalMemorySize());
        this.port = config.listenPort();

        SettingsPack settings = SpeedProfile.create(Runtime.getRuntime().availableProcessors(), os.getTotalMemorySize(), port);
        manager.addListener(new Alerts());
        manager.start(restoreSession(settings));
        session = new SessionHandle(manager.swig());
        Log.info("Engine started, libtorrent " + LibTorrent.version() + ", port " + port);

        worker.execute(guarded(this::applyUserSettings));
        worker.execute(guarded(this::loadSaved));
        worker.scheduleAtFixedRate(guarded(this::tick), 200, 1000, TimeUnit.MILLISECONDS);
        Thread.ofVirtual().start(trackers::refresh);
    }

    // ---- Commands, callable from any thread ----

    @Override
    public SessionView view() { return view; }

    @Override
    public String pollNotice() { return notices.poll(); }

    @Override
    public void focus(String id) { focusedId = id; }

    @Override
    public void addMagnet(String uri) {
        submit(() -> {
            error_code error = new error_code();
            add_torrent_params raw = libtorrent.parse_magnet_uri(uri.trim(), error);
            if (error.value() != 0) {
                notices.add("That magnet link is not valid.");
                return;
            }
            AddTorrentParams params = new AddTorrentParams(raw);
            // Trackers in the link may belong to a private site, so extras wait until the metadata says it is public.
            if (params.getTrackers().isEmpty()) appendTrackers(params);
            start(params, true);
        });
    }

    @Override
    public void addFile(Path file) {
        submit(() -> addTorrent(Files.readAllBytes(file), String.valueOf(file.getFileName())));
    }

    @Override
    public void addBytes(byte[] torrent, String name) {
        submit(() -> addTorrent(torrent, name));
    }

    @Override
    public void hunt(String id) {
        with(id, e -> {
            e.handle.forceReannounce();
            e.handle.forceDHTAnnounce();
            e.handle.forceLSDAnnounce();
            notices.add("Asked every tracker and the DHT for more peers.");
        });
    }

    @Override
    public void settingsChanged() { submit(this::applyUserSettings); }

    private void addTorrent(byte[] torrent, String name) throws IOException {
        error_code error = new error_code();
        byte_vector bytes = org.libtorrent4j.Vectors.bytes2byte_vector(torrent);
        add_torrent_params raw = add_torrent_params.load_torrent_buffer(bytes, error);
        if (error.value() != 0) {
            notices.add(name + " is not a valid torrent file.");
            return;
        }
        AddTorrentParams params = new AddTorrentParams(raw);
        if (!params.getTorrentInfo().isPrivate()) appendTrackers(params);
        start(params, true);
    }

    @Override
    public void pause(String id) {
        with(id, e -> {
            e.handle.unsetFlags(TorrentFlags.AUTO_MANAGED);
            e.handle.pause();
            e.trueSpeed.reset();
            requestSave(e);
        });
    }

    @Override
    public void resume(String id) {
        with(id, e -> {
            e.stoppedAfterFinish = false;
            e.handle.resume();
            requestSave(e);
        });
    }

    @Override
    public void recheck(String id) {
        with(id, e -> {
            e.trueSpeed.reset();
            e.handle.forceRecheck();
        });
    }

    @Override
    public void setFileWanted(String id, int index, boolean wanted) {
        with(id, e -> {
            e.handle.filePriority(index, wanted ? Priority.DEFAULT : Priority.IGNORE);
            e.trueSpeed.reset();
            requestSave(e);
        });
    }

    @Override
    public void remove(String id, boolean deleteFiles) {
        with(id, e -> {
            removed.add(id);
            entries.remove(id);
            lastHeld.remove(id);
            if (deleteFiles) session.removeTorrent(e.handle, SessionHandle.DELETE_FILES);
            else session.removeTorrent(e.handle);
            Files.deleteIfExists(resumeFile(id));
        });
    }

    /** Connect straight to a known peer. */
    public void connectPeer(String id, String host, int peerPort) {
        with(id, e -> e.handle.swig().connect_peer(new TcpEndpoint(host, peerPort).swig()));
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            worker.submit(guarded(() -> {
                for (Entry e : entries.values()) requestSave(e);
            })).get(5, TimeUnit.SECONDS);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (!pendingSaves.isEmpty() && System.nanoTime() < deadline) Thread.sleep(25);
            write(home.session(), manager.saveState());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            Log.error("Could not save everything on exit", e);
        }
        worker.shutdownNow();
        manager.stop();
        Log.info("Engine stopped");
    }

    // ---- Adding and restoring ----

    private SessionParams restoreSession(SettingsPack settings) {
        // Keeps the DHT routing table, so peers are found in seconds rather than minutes on the next start.
        if (Files.exists(home.session())) {
            try {
                SessionParams saved = new SessionParams(Files.readAllBytes(home.session()));
                saved.setSettings(settings);
                return saved;
            } catch (IOException | RuntimeException e) {
                Log.error("Saved session state is unreadable, starting fresh", e);
            }
        }
        return new SessionParams(settings);
    }

    private void loadSaved() throws IOException {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> found = Files.newDirectoryStream(home.torrents(), "*.resume")) {
            found.forEach(files::add);
        }
        for (Path file : files) {
            try {
                error_code error = new error_code();
                add_torrent_params raw = libtorrent.read_resume_data_ex(
                        org.libtorrent4j.Vectors.bytes2byte_vector(Files.readAllBytes(file)), error);
                if (error.value() != 0) throw new IOException(error.message());
                start(new AddTorrentParams(raw), false);
            } catch (IOException | RuntimeException e) {
                Log.error("Skipping saved torrent " + file.getFileName(), e);
                notices.add("One saved torrent could not be restored. Details are in bytehole.log.");
            }
        }
    }

    private void start(AddTorrentParams params, boolean isNew) throws IOException {
        if (isNew) {
            Path dir = config.downloadDir();
            Files.createDirectories(dir);
            params.setSavePath(dir.toString());
            params.setFlags(params.getFlags().and_(TorrentFlags.PAUSED.inv()));
            if (Settings.on(config, "sequential")) params.setFlags(params.getFlags().or_(TorrentFlags.SEQUENTIAL_DOWNLOAD));
            // Claiming the whole file up front keeps it in one piece on a hard drive, at the cost of a slower start.
            if (Settings.on(config, "preallocate")) params.setStorageMode(StorageMode.STORAGE_MODE_ALLOCATE);
        }
        params.setFlags(params.getFlags().and_(TorrentFlags.AUTO_MANAGED.inv()));

        String id = params.getInfoHashes().getBest().toHex();
        if (entries.containsKey(id)) {
            notices.add("Already in your list.");
            return;
        }
        ErrorCode error = new ErrorCode(new error_code());
        TorrentHandle handle = session.addTorrent(params, error);
        if (error.isError() || !handle.isValid()) {
            notices.add("Could not add torrent: " + error.getMessage());
            return;
        }
        removed.remove(id);
        Entry entry = new Entry(id, handle);
        entries.put(id, entry);
        if (isNew) {
            requestSave(entry);
            handle.forceDHTAnnounce();
        }
    }

    private void appendTrackers(AddTorrentParams params) {
        if (!config.extraTrackers()) return;
        LinkedHashSet<String> urls = new LinkedHashSet<>(params.getTrackers());
        List<Integer> tiers = new ArrayList<>(params.getTrackerTiers());
        while (tiers.size() < urls.size()) tiers.add(0);
        while (tiers.size() > urls.size()) tiers.removeLast();
        int extraTier = tiers.stream().mapToInt(Integer::intValue).max().orElse(-1) + 1;
        for (String url : trackers.urls()) if (urls.add(url)) tiers.add(extraTier);
        params.setTrackers(new ArrayList<>(urls));
        params.setTrackerTiers(tiers);
    }

    /** Runs once per torrent, as soon as its file list is known. */
    private void onMetadata(Entry e, TorrentStatus status) {
        e.metadataHandled = true;
        TorrentInfo info = e.handle.torrentFile();
        if (info == null) return;
        if (!info.isPrivate() && config.extraTrackers()) {
            Set<String> known = new LinkedHashSet<>();
            for (AnnounceEntry t : e.handle.trackers()) known.add(t.url());
            for (String url : trackers.urls()) if (!known.contains(url)) e.handle.addTracker(new AnnounceEntry(url));
        }
        long missing = status.totalWanted() - status.totalWantedDone();
        try {
            long free = Files.getFileStore(Path.of(e.handle.savePath())).getUsableSpace();
            if (free < missing) {
                notices.add(status.name() + " needs " + Format.size(missing) + ", but that drive has " + Format.size(free) + " free.");
            }
        } catch (IOException ignored) {
            // The drive may be unplugged; libtorrent reports that itself when it writes.
        }
        requestSave(e);
    }

    // ---- The once-a-second tick ----

    private void tick() {
        if (closed) return;
        ticks++;
        manager.postSessionStats();
        if (ticks % PROBE_EVERY_SECONDS == 0) Thread.ofVirtual().start(this::probeLatency);

        long now = System.nanoTime();
        double live = 0, up = 0;
        int connected = 0;
        boolean anyDownloading = false;
        record Row(Entry entry, TorrentStatus status, List<PeerInfo> peers) {}
        List<Row> rows = new ArrayList<>();

        for (Entry e : entries.values()) {
            if (!e.handle.isValid()) continue;
            TorrentStatus s = e.handle.status(STATUS_FIELDS);
            if (s.hasMetadata() && !e.metadataHandled) onMetadata(e, s);
            live += s.downloadPayloadRate();
            up += s.uploadPayloadRate();
            connected += s.numPeers();
            boolean paused = isPaused(s);

            boolean downloading = s.state() == TorrentStatus.State.DOWNLOADING && !paused;
            anyDownloading |= downloading;
            if (downloading) {
                e.trueSpeed.add(now, s.totalWantedDone());
                Long before = lastHeld.put(e.id, s.totalWantedDone());
                if (before != null) sessionGained += s.totalWantedDone() - before;
            } else {
                // Rechecking also raises bytes held, and must never count as downloading.
                e.trueSpeed.reset();
                if (s.isFinished()) {
                    Long before = lastHeld.remove(e.id);
                    if (before != null) sessionGained += Math.max(0, s.totalWantedDone() - before);
                } else {
                    lastHeld.remove(e.id);
                }
            }
            int ratio = Settings.number(config, "seedRatioPercent");
            boolean sharedEnough = ratio > 0 && s.allTimeUpload() >= s.totalWantedDone() / 100.0 * ratio;
            if (s.isFinished() && !paused && (!config.seedAfter() || sharedEnough) && !e.stoppedAfterFinish) {
                e.stoppedAfterFinish = true;
                e.handle.pause();
                requestSave(e);
            }
            if (ticks % SAVE_EVERY_SECONDS == 0 && e.handle.needSaveResumeData()) requestSave(e);
            if (ticks % HUNT_EVERY_SECONDS == 0 && downloading) {
                // Respects each tracker's minimum interval: ignoring it gets clients banned, which costs peers.
                e.handle.forceReannounce();
                e.handle.forceDHTAnnounce();
                e.handle.forceLSDAnnounce();
            }
            rows.add(new Row(e, s, paused ? List.of() : e.handle.peerInfo()));
        }

        if (anyDownloading) sessionSpeed.add(now, sessionGained);
        else sessionSpeed.reset();
        linePeak = Math.max(linePeak, live);
        System.arraycopy(history, 1, history, 0, history.length - 1);
        history[history.length - 1] = (float) live;
        governUpload(up, anyDownloading);
        reachFurther(anyDownloading, connected);

        String focus = focusedId;
        List<TorrentView> torrents = new ArrayList<>(rows.size());
        for (Row row : rows) torrents.add(describe(row.entry, row.status, row.peers, live, row.entry.id.equals(focus)));
        torrents.sort(Comparator.comparingInt(t -> t.phase().ordinal() <= Phase.DOWNLOADING.ordinal() ? 0 : 1));
        view = new SessionView(List.copyOf(torrents), live, sessionSpeed.bytesPerSecond(), up, connected, dhtNodes,
                reachable, portMapped, port, uploadCap, piecesPassed, linePeak, history.clone());
    }

    private TorrentView describe(Entry e, TorrentStatus s, List<PeerInfo> peers, double lineRate, boolean detailed) {
        int offering = 0, sending = 0, connected = 0;
        for (PeerInfo p : peers) {
            if ((p.flags() & CONNECTING) != 0) continue;
            connected++;
            if ((p.flags() & REMOTE_CHOKED) == 0) offering++;
            if (p.downSpeed() > 1000) sending++;
        }
        Phase phase = phase(s);
        double live = s.downloadPayloadRate();
        double trueRate = e.trueSpeed.bytesPerSecond();
        long remaining = s.totalWanted() - s.totalWantedDone();
        long downloadSeconds = Math.max(0, (s.activeDuration() - s.finishedDuration()) / 1000);
        long gained = Math.min(s.totalWantedDone(), s.allTimeDownload());
        double average = downloadSeconds >= 30 ? (double) gained / downloadSeconds : -1;

        Verdict verdict = null;
        if (phase == Phase.DOWNLOADING || phase == Phase.METADATA) {
            verdict = Verdict.of(new Verdict.Facts(s.hasMetadata(), connected, s.numSeeds(), offering, sending,
                    Math.max(s.numComplete(), s.listSeeds()), s.distributedCopies(), live, lineRate, linePeak,
                    (double) queuedWriteBytes / diskQueueLimit, reachable, (System.nanoTime() - e.addedNanos) / 1_000_000_000L));
        }
        String name = s.name() == null || s.name().isBlank() ? "Magnet " + e.id.substring(0, 8) : s.name();
        return new TorrentView(e.id, name, phase, s.progress(), s.totalWantedDone(), s.totalWanted(),
                live, trueRate, average, s.uploadPayloadRate(),
                TrueSpeed.secondsLeft(remaining, trueRate), TrueSpeed.secondsLeft(remaining, live), downloadSeconds,
                s.totalFailedBytes() + s.totalRedundantBytes(),
                connected, s.numSeeds(), offering, Math.max(s.numComplete(), s.listSeeds()),
                verdict, s.errorCode().isError() ? s.errorCode().getMessage() : null, e.handle.savePath(),
                detailed ? files(e, s) : List.of(), peerViews(peers));
    }

    private static Phase phase(TorrentStatus s) {
        if (s.errorCode().isError()) return Phase.FAILED;
        boolean paused = isPaused(s);
        return switch (s.state()) {
            case CHECKING_FILES, CHECKING_RESUME_DATA -> paused ? Phase.PAUSED : Phase.CHECKING;
            case DOWNLOADING_METADATA -> paused ? Phase.PAUSED : Phase.METADATA;
            case FINISHED, SEEDING -> paused ? Phase.DONE : Phase.SEEDING;
            default -> paused ? Phase.PAUSED : Phase.DOWNLOADING;
        };
    }

    private static boolean isPaused(TorrentStatus s) {
        return s.flags().and_(TorrentFlags.PAUSED).non_zero();
    }

    private static List<PeerView> peerViews(List<PeerInfo> peers) {
        return peers.stream()
                .filter(p -> (p.flags() & CONNECTING) == 0)
                .sorted(Comparator.comparingInt(PeerInfo::downSpeed).reversed())
                .limit(200)
                .map(p -> new PeerView(p.ip(), p.client(), p.downSpeed(), p.upSpeed(), p.progress(), (p.flags() & REMOTE_CHOKED) == 0))
                .toList();
    }

    private static List<FileView> files(Entry e, TorrentStatus s) {
        if (!s.hasMetadata()) return List.of();
        TorrentInfo info = e.handle.torrentFile();
        if (info == null) return List.of();
        FileStorage storage = info.files();
        long[] done = e.handle.fileProgress(TorrentHandle.PIECE_GRANULARITY);
        Priority[] priorities = e.handle.filePriorities();
        List<FileView> files = new ArrayList<>(storage.numFiles());
        for (int i = 0; i < storage.numFiles(); i++) {
            if (storage.padFileAt(i)) continue;
            boolean wanted = i >= priorities.length || priorities[i] != Priority.IGNORE;
            files.add(new FileView(i, storage.filePath(i), storage.fileSize(i), i < done.length ? done[i] : 0, wanted));
        }
        return files;
    }

    /**
     * Dials peers over TCP, which outruns uTP by a wide margin. When peers are scarce it also dials over uTP, because
     * that is the only way to reach someone who is behind a closed port as well.
     */
    private void reachFurther(boolean downloading, int connected) {
        downloadingSeconds = downloading ? downloadingSeconds + 1 : 0;
        String mode = Settings.get(config, "utp");
        boolean scarce = downloading && (outgoingUtp || downloadingSeconds > SCARCE_AFTER_SECONDS && connected < SCARCE_PEERS);
        boolean wanted = mode.equals("on") || mode.equals("auto") && scarce;
        if (wanted == outgoingUtp) return;
        outgoingUtp = wanted;
        SettingsPack change = new SettingsPack();
        change.setBoolean(bool_types.enable_outgoing_utp.swigValue(), wanted);
        session.applySettings(change);
        Log.info("Dialling over uTP as well: " + wanted);
    }

    /** The choices on the Advanced page. Everything here can change while downloads run. */
    private void applyUserSettings() {
        SettingsPack change = new SettingsPack();
        change.setInteger(int_types.connections_limit.swigValue(), Settings.number(config, "maxConnections"));
        change.downloadRateLimit(Settings.number(config, "downLimitKb") * 1024);
        int policy = switch (Settings.get(config, "encryption")) {
            case "require" -> enc_policy.pe_forced.swigValue();
            case "off" -> enc_policy.pe_disabled.swigValue();
            default -> enc_policy.pe_enabled.swigValue();
        };
        change.setInteger(int_types.out_enc_policy.swigValue(), policy);
        change.setInteger(int_types.in_enc_policy.swigValue(), policy);
        change.setBoolean(bool_types.enable_dht.swigValue(), Settings.on(config, "dht"));
        change.setBoolean(bool_types.enable_lsd.swigValue(), Settings.on(config, "lsd"));
        change.setBoolean(bool_types.enable_upnp.swigValue(), Settings.on(config, "portMapping"));
        change.setBoolean(bool_types.enable_natpmp.swigValue(), Settings.on(config, "portMapping"));
        change.setBoolean(bool_types.enable_incoming_utp.swigValue(), !Settings.get(config, "utp").equals("off"));
        int wantedPort = config.listenPort();
        if (wantedPort != port) {
            port = wantedPort;
            portMapped = false;
            reachable = false;
            change.listenInterfaces("0.0.0.0:" + port + ",[::]:" + port);
        }
        session.applySettings(change);
        boolean sequential = Settings.on(config, "sequential");
        for (Entry e : entries.values()) {
            if (!e.handle.isValid()) continue;
            if (sequential) e.handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD);
            else e.handle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD);
        }
    }

    // ---- Upload guard ----

    private void governUpload(double uploadRate, boolean downloading) {
        int wanted;
        if (!config.guardUplink() || !downloading) {
            governor.reset();
            wanted = 0;
        } else {
            wanted = ticks % PROBE_EVERY_SECONDS == PROBE_EVERY_SECONDS - 1 ? governor.update(latencyMs, uploadRate) : governedCap;
        }
        governedCap = wanted;
        int own = Settings.number(config, "upLimitKb") * 1024;
        if (own > 0) wanted = wanted == 0 ? own : Math.min(wanted, own);
        if (wanted != uploadCap) {
            uploadCap = wanted;
            SettingsPack change = new SettingsPack();
            change.uploadRateLimit(wanted);
            session.applySettings(change);
        }
    }

    /** Times a TCP handshake; the delay grows when uploads fill the modem's queue. */
    private void probeLatency() {
        if (!config.guardUplink() || !view.isDownloading()) return;
        long start = System.nanoTime();
        try (Socket socket = new Socket(java.net.Proxy.NO_PROXY)) {
            socket.connect(LATENCY_TARGET, 2000);
            latencyMs = (System.nanoTime() - start) / 1e6;
        } catch (IOException e) {
            latencyMs = 0; // Unknown: the governor leaves the cap alone.
        }
    }

    // ---- Saving ----

    private void requestSave(Entry e) {
        pendingSaves.add(e.id);
        e.handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT);
    }

    private Path resumeFile(String id) {
        return home.torrents().resolve(id + ".resume");
    }

    private static void write(Path target, byte[] bytes) throws IOException {
        Path temp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(temp, bytes);
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
    }

    // ---- Alerts, delivered on libtorrent's own thread ----

    private final class Alerts implements AlertListener {
        private final int queuedIdx = LibTorrent.findMetricIdx("disk.queued_write_bytes");
        private final int passedIdx = LibTorrent.findMetricIdx("ses.num_piece_passed");
        private final int dhtIdx = LibTorrent.findMetricIdx("dht.dht_nodes");

        @Override
        public int[] types() {
            return new int[] {AlertType.SESSION_STATS.swig(), AlertType.SAVE_RESUME_DATA.swig(),
                    AlertType.SAVE_RESUME_DATA_FAILED.swig(), AlertType.PORTMAP.swig(), AlertType.FILE_ERROR.swig(),
                    AlertType.TORRENT_FINISHED.swig(), AlertType.LISTEN_FAILED.swig(), AlertType.PERFORMANCE.swig(), AlertType.INCOMING_CONNECTION.swig()};
        }

        @Override
        public void alert(Alert<?> alert) {
            try {
                handle(alert);
            } catch (IOException | RuntimeException e) {
                Log.error("Alert " + alert.type() + " failed", e);
            }
        }

        private void handle(Alert<?> alert) throws IOException {
            switch (alert.type()) {
                case SESSION_STATS -> {
                    SessionStatsAlert stats = (SessionStatsAlert) alert;
                    queuedWriteBytes = stats.value(queuedIdx);
                    piecesPassed = stats.value(passedIdx);
                    dhtNodes = stats.value(dhtIdx);
                }
                case SAVE_RESUME_DATA -> {
                    AddTorrentParams params = ((SaveResumeDataAlert) alert).params();
                    String id = params.getInfoHashes().getBest().toHex();
                    if (!removed.contains(id)) write(resumeFile(id), AddTorrentParams.writeResumeDataBuf(params));
                    pendingSaves.remove(id);
                }
                case SAVE_RESUME_DATA_FAILED -> {
                    TorrentHandle handle = ((TorrentAlert<?>) alert).handle();
                    if (handle.isValid()) pendingSaves.remove(handle.status().getInfoHashes().getBest().toHex());
                }
                case INCOMING_CONNECTION -> {
                    // Someone on the same network getting in says nothing about the router.
                    if (isPublic(((IncomingConnectionAlert) alert).endpoint().address().toString())) reachable = true;
                }
                case PORTMAP -> portMapped = true;
                case FILE_ERROR -> {
                    FileErrorAlert failure = (FileErrorAlert) alert;
                    Log.info(alert.message());
                    notices.add("Cannot write " + Path.of(failure.filename()).getFileName() + ": " + failure.error().getMessage());
                }
                case TORRENT_FINISHED -> {
                    // Read everything now: the alert's memory is reused once this method returns.
                    String id = ((TorrentAlert<?>) alert).handle().status().getInfoHashes().getBest().toHex();
                    with(id, TorrentEngine.this::requestSave);
                }
                case LISTEN_FAILED, PERFORMANCE -> Log.info(alert.message());
                default -> { }
            }
        }
    }

    static boolean isPublic(String address) {
        try {
            InetAddress ip = InetAddress.ofLiteral(address.replaceAll("[\\[\\]]", ""));
            boolean uniqueLocal = ip.getAddress().length == 16 && (ip.getAddress()[0] & 0xFE) == 0xFC;
            return !(ip.isLoopbackAddress() || ip.isSiteLocalAddress() || ip.isLinkLocalAddress() || ip.isAnyLocalAddress() || uniqueLocal);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // ---- Plumbing ----

    @FunctionalInterface
    private interface Work { void run() throws Exception; }

    @FunctionalInterface
    private interface EntryWork { void accept(Entry entry) throws Exception; }

    private void with(String id, EntryWork work) {
        submit(() -> {
            Entry entry = entries.get(id);
            if (entry != null && entry.handle.isValid()) work.accept(entry);
        });
    }

    private void submit(Work work) {
        try {
            worker.execute(guarded(work));
        } catch (RejectedExecutionException e) {
            // Shutting down.
        }
    }

    private Runnable guarded(Work work) {
        return () -> {
            try {
                work.run();
            } catch (Exception e) {
                Log.error("Engine task failed", e);
                notices.add("Something went wrong: " + e.getMessage());
            }
        };
    }
}
