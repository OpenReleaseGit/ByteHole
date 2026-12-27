package app.bytehole.engine;

import app.bytehole.core.Config;
import app.bytehole.core.Format;
import app.bytehole.core.Home;
import app.bytehole.core.Log;
import app.bytehole.core.Schedule;
import app.bytehole.core.Settings;
import app.bytehole.engine.TorrentView.FileView;
import app.bytehole.engine.TorrentView.PeerView;
import app.bytehole.engine.TorrentView.Phase;
import app.bytehole.net.Link;
import app.bytehole.net.Vpn;
import app.bytehole.win.FolderGuard;
import app.bytehole.win.Windows;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
import org.libtorrent4j.alerts.CacheFlushedAlert;
import org.libtorrent4j.alerts.FileErrorAlert;
import org.libtorrent4j.alerts.IncomingConnectionAlert;
import org.libtorrent4j.alerts.ReadPieceAlert;
import org.libtorrent4j.alerts.SaveResumeDataAlert;
import org.libtorrent4j.alerts.SessionStatsAlert;
import org.libtorrent4j.alerts.TorrentAlert;
import org.libtorrent4j.swig.add_torrent_params;
import org.libtorrent4j.swig.bitfield;
import org.libtorrent4j.swig.byte_vector;
import org.libtorrent4j.swig.error_code;
import org.libtorrent4j.swig.int_bitfield_map;
import org.libtorrent4j.swig.libtorrent;
import org.libtorrent4j.swig.peer_info;
import org.libtorrent4j.StorageMode;
import org.libtorrent4j.swig.settings_pack.bool_types;
import org.libtorrent4j.swig.settings_pack.enc_policy;
import org.libtorrent4j.swig.settings_pack.int_types;
import org.libtorrent4j.swig.settings_pack.string_types;
import org.libtorrent4j.swig.status_flags_t;
import org.libtorrent4j.swig.torrent_flags_t;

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
    /** A download below this for this long gives its place in the queue to the next one, but keeps trying. */
    private static final int SLOW_BYTES = 2000, SLOW_AFTER_SECONDS = 90;
    private static final int ROOM_EVERY_SECONDS = 15;
    private static final long KEEP_FREE_BYTES = 300L << 20;
    /** What is left of each direction while a connection test runs, and how long that may last at most. */
    private static final int QUIET_BYTES = 8 << 10, QUIET_SECONDS = 40;
    private static final int FLUSH_SECONDS = 20, GUARD_EVERY_SECONDS = 5, GUARDED_FILES = 3000, RECHECK_STARTS_SECONDS = 15;
    /** From this file size on, a download that arrives in random order can hit the Windows limit {@link Rebuild} explains. */
    static long bigFileBytes = 32L << 30;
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
        final Extras extras;
        /** Seen downloading in this run, so finishing is news. */
        boolean downloaded;
        boolean finished;
        int slowSeconds;
        FileKind.Warning warning;
        int playFile = -1, playPiece;       // the file to play, and how many of its pieces are in place from the start
        boolean metadataHandled;
        /** Other torrents may fill it in. */
        boolean mergeable;
        boolean stoppedAfterFinish;
        /** Added without a file list, so how to store it is decided when the list arrives. */
        boolean storageOpen;
        /** To be added again, claiming its files in full, as soon as its state is saved. */
        boolean reopening;
        /** Its files were just chosen, and libtorrent has yet to act on that. */
        boolean settling;
        /** Holds a huge file that is claimed in full, so it is filled from start to end. */
        boolean inOneGo;
        Rebuild rebuild;
        /** Where that rebuild puts the files, or null for the same place. */
        Path moveTo;
        /** Where the files are now, for the torrent to be added again from there. */
        Path newDir;
        /** Whether they have to be read back and checked there. */
        boolean check;
        /** The download folder this was last asked to move to, so a refused move is not tried every second. */
        Path askedFor;
        /** Its files and folders, for the guard, and the folder they were worked out for. */
        Set<Path> paths = Set.of();
        String pathsFor = "";
        /** Until this tick libtorrent may be moving its files, so they are not held. */
        long looseUntil;
        /** Its files may be written to again until this tick, while a recheck gets going. */
        long unlockedUntil;

        Entry(String id, TorrentHandle handle, Extras extras) {
            this.id = id;
            this.extras = extras;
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
    private final Queue<Finished> finished = new ConcurrentLinkedQueue<>();
    private final UploadGovernor governor = new UploadGovernor();
    private final TrueSpeed sessionSpeed = new TrueSpeed();
    private final float[] history = new float[HISTORY_SECONDS];
    private final int diskQueueLimit;
    private int port;

    private SessionHandle session;
    private final Merger merger;
    private long sessionGained;
    private final Map<String, Long> lastHeld = new LinkedHashMap<>();
    private volatile Map<String, String> trial = Map.of();
    private double linePeak;
    private int uploadCap, governedCap;
    private long ticks;
    private long downloadingSeconds;
    private boolean outgoingUtp;
    private int downloadCap = -1;
    private boolean gentle, guarded;
    private String boundTo = "";
    private long freeBytes = -1;
    private long quietUntil;
    private final FolderGuard guard = new FolderGuard();
    /** Files the antivirus acted on, which are no longer protected. */
    private final Set<Path> letGo = new HashSet<>();

    private volatile SessionView view = SessionView.EMPTY;
    private volatile String focusedId;
    private volatile boolean portMapped;
    private volatile long queuedWriteBytes, piecesPassed, dhtNodes;
    private volatile boolean reachable;
    private volatile double latencyMs;
    private volatile boolean closed;
    private volatile Link link = Link.UNKNOWN;
    private volatile double lineMbps;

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
        merger = new Merger(session, home.data().resolve("merging"), work -> submit(work::run), notices::add, id -> entries.containsKey(id) ? entries.get(id).handle : null,
                (id, bytes) -> with(id, e -> e.extras.merged += bytes));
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
    public Finished pollFinished() { return finished.poll(); }

    @Override
    public void network(Link link, double lineMbps) {
        this.link = link;
        this.lineMbps = lineMbps;
    }

    @Override
    public void quiet(boolean on) {
        submit(() -> {
            quietUntil = on ? ticks + QUIET_SECONDS : 0;
            limitDownload();
        });
    }

    private boolean isQuiet() { return ticks < quietUntil; }

    @Override
    public void addMagnet(String uri, boolean ask) {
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
            start(params, true, ask);
        });
    }

    @Override
    public void addFile(Path file, boolean ask) {
        submit(() -> addTorrent(Files.readAllBytes(file), String.valueOf(file.getFileName()), ask));
    }

    @Override
    public void addBytes(byte[] torrent, String name, boolean ask) {
        submit(() -> addTorrent(torrent, name, ask));
    }

    @Override
    public void accept(String id, Set<Integer> wanted, boolean watch) {
        with(id, e -> {
            if (!e.extras.review) return;
            e.extras.review = false;
            e.extras.watch = watch;
            TorrentInfo info = e.handle.torrentFile();
            if (info == null) {
                e.extras.takeAll = true;
            } else {
                Priority[] priorities = new Priority[info.numFiles()];
                for (int i = 0; i < priorities.length; i++) priorities[i] = wanted == null || wanted.contains(i) ? Priority.DEFAULT : Priority.IGNORE;
                e.handle.prioritizeFiles(priorities);
                warnIfFull(e, wantedBytes(info, priorities));
                choosePlayFile(e, i -> i >= priorities.length || priorities[i] != Priority.IGNORE);
            }
            applyWatch(e);
            e.trueSpeed.reset();
            e.handle.forceDHTAnnounce();
            requestSave(e);
        });
    }

    @Override
    public void watch(String id, boolean on) {
        with(id, e -> {
            e.extras.watch = on;
            applyWatch(e);
            requestSave(e);
        });
    }

    @Override
    public void move(String id, int place) {
        with(id, e -> {
            List<Entry> order = new ArrayList<>(entries.values());
            order.remove(e);
            order.add(Math.clamp(place, 0, order.size()), e);
            entries.clear();
            for (int i = 0; i < order.size(); i++) {
                Entry each = order.get(i);
                entries.put(each.id, each);
                if (each.extras.order != i) {
                    each.extras.order = i;
                    each.extras.save(extrasFile(each.id));
                }
            }
        });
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
    public void tryOut(Map<String, String> values) {
        trial = Map.copyOf(values);
        settingsChanged();
    }

    @Override
    public List<FileView> files(String id) {
        try {
            return worker.submit(() -> {
                Entry e = entries.get(id);
                return e == null || !e.handle.isValid() ? List.<FileView>of() : files(e, e.handle.status(STATUS_FIELDS));
            }).get(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException | RejectedExecutionException e) {
            Log.info("File list: " + e);
        }
        return List.of();
    }

    @Override
    public String magnet(String id) {
        try {
            return worker.submit(() -> {
                Entry e = entries.get(id);
                return e == null || !e.handle.isValid() ? "" : e.handle.makeMagnetUri();
            }).get(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException | RejectedExecutionException e) {
            Log.info("Magnet link: " + e);
        }
        return "";
    }

    @Override
    public void merge(String id, byte[] source, boolean magnet) {
        with(id, e -> merger.offer(target(e), source, magnet, entries::containsKey));
    }

    private Merger.Target target(Entry e) { return new Merger.Target(e.id, e.handle, e.inOneGo || e.extras.watch || Settings.on(config, "sequential")); }

    @Override
    public void settingsChanged() { submit(this::applyUserSettings); }

    private void addTorrent(byte[] torrent, String name, boolean ask) throws IOException {
        error_code error = new error_code();
        byte_vector bytes = org.libtorrent4j.Vectors.bytes2byte_vector(torrent);
        add_torrent_params raw = add_torrent_params.load_torrent_buffer(bytes, error);
        if (error.value() != 0) {
            notices.add(name + " is not a valid torrent file.");
            return;
        }
        AddTorrentParams params = new AddTorrentParams(raw);
        if (!params.getTorrentInfo().isPrivate()) appendTrackers(params);
        start(params, true, ask);
    }

    @Override
    public void pause(String id) {
        with(id, e -> {
            e.extras.held = false;
            if (e.rebuild != null) return;      // it stays paused when the rebuild is done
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
            e.extras.held = e.rebuild != null;
            e.slowSeconds = 0;
            if (e.rebuild != null) return;      // it starts by itself when the rebuild is done
            e.handle.swig().clear_error();
            // Asked before it starts, so not one more byte lands in the old folder.
            if (!e.finished && !e.extras.review && bringIn(e, e.handle.status(STATUS_FIELDS), true)) return;
            e.handle.resume();
            requestSave(e);
        });
    }

    @Override
    public void recheck(String id) {
        with(id, e -> {
            if (e.rebuild != null) return;
            e.trueSpeed.reset();
            e.unlockedUntil = ticks + RECHECK_STARTS_SECONDS;
            guardFolder();
            e.handle.forceRecheck();
        });
    }

    @Override
    public void setFileWanted(String id, int index, boolean wanted) {
        setFilesWanted(id, Set.of(index), wanted);
    }

    @Override
    public void setFilesWanted(String id, Set<Integer> indexes, boolean wanted) {
        with(id, e -> {
            Priority[] priorities = e.handle.filePriorities();
            for (int index : indexes) {
                if (index < 0 || index >= priorities.length) continue;
                priorities[index] = wanted ? Priority.DEFAULT : Priority.IGNORE;
                e.handle.filePriority(index, priorities[index]);
            }
            if (choosePlayFile(e, i -> i >= priorities.length || priorities[i] != Priority.IGNORE)) applyWatch(e);
            e.trueSpeed.reset();
            requestSave(e);
        });
    }

    /**
     * Picks the file to play again after the choice of files changed: skipping the film leaves nothing to watch.
     * libtorrent takes a new choice in a moment later, so the caller says what is wanted now. True if the file changed.
     */
    private static boolean choosePlayFile(Entry e, java.util.function.IntPredicate wanted) {
        List<FileView> files = files(e, e.handle.status(STATUS_FIELDS)).stream()
                .map(f -> new FileView(f.index(), f.name(), f.size(), f.done(), wanted.test(f.index()), f.suspect())).toList();
        int file = FileKind.playFile(files);
        if (file == e.playFile) return false;
        e.playFile = file;
        e.playPiece = 0;
        return true;
    }

    @Override
    public void remove(String id, boolean deleteFiles) {
        with(id, e -> {
            removed.add(id);
            merger.release(id);
            entries.remove(id);
            lastHeld.remove(id);
            if (e.rebuild != null) e.rebuild.cancel();
            guardFolder();
            if (deleteFiles) session.removeTorrent(e.handle, SessionHandle.DELETE_FILES);
            else session.removeTorrent(e.handle);
            Files.deleteIfExists(resumeFile(id));
            Files.deleteIfExists(extrasFile(id));
        });
    }

    @Override
    public void letGo(Set<Path> files) {
        submit(() -> {
            if (letGo.addAll(files)) guardFolder();
        });
    }

    /** Connect straight to a known peer. */
    public void connectPeer(String id, String host, int peerPort) {
        with(id, e -> e.handle.swig().connect_peer(new TcpEndpoint(host, peerPort).swig()));
    }

    /** The same for a torrent that is only helping another. */
    void connectHelper(String id, String host, int peerPort) { submit(() -> merger.connect(id, new TcpEndpoint(host, peerPort))); }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            worker.submit(guarded(() -> {
                merger.close();
                for (Entry e : entries.values()) requestSave(e);
                for (Entry e : entries.values()) if (e.rebuild != null) e.rebuild.cancel();
                for (Entry e : entries.values()) if (e.rebuild != null) e.rebuild.join(2000);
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
        guard.close();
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
        Map<Path, Long> order = new LinkedHashMap<>();
        for (Path file : files) order.put(file, Extras.load(extrasFile(file.getFileName().toString().replace(".resume", ""))).order);
        files.sort(Comparator.comparing(order::get));
        for (Path file : files) {
            try {
                start(readResume(file), false, false);
            } catch (IOException | RuntimeException e) {
                Log.error("Skipping saved torrent " + file.getFileName(), e);
                notices.add("One saved torrent could not be restored. Details are in bytehole.log.");
            }
        }
    }

    private static AddTorrentParams readResume(Path file) throws IOException {
        error_code error = new error_code();
        add_torrent_params raw = libtorrent.read_resume_data_ex(org.libtorrent4j.Vectors.bytes2byte_vector(Files.readAllBytes(file)), error);
        if (error.value() != 0) throw new IOException(error.message());
        return new AddTorrentParams(raw);
    }

    private void start(AddTorrentParams params, boolean isNew, boolean ask) throws IOException {
        boolean review = isNew && ask && Settings.on(config, "reviewAdds"), listed = params.getTorrentInfo() != null;
        if (isNew) {
            Path dir = config.downloadDir();
            Files.createDirectories(dir);
            params.setSavePath(dir.toString());
            params.setFlags(params.getFlags().and_(TorrentFlags.PAUSED.inv()));
            // Only the file list is fetched until the user has chosen.
            if (review || !listed) params.setFlags(params.getFlags().or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD));
            if (Settings.on(config, "sequential")) params.setFlags(params.getFlags().or_(TorrentFlags.SEQUENTIAL_DOWNLOAD));
            // Claiming the whole file up front keeps it in one piece on a hard drive, at the cost of a slower start.
            if (Settings.on(config, "preallocate") || listed && largest(params.getTorrentInfo()) >= bigFileBytes) params.setStorageMode(StorageMode.STORAGE_MODE_ALLOCATE);
        }
        params.setFlags(params.getFlags().and_(TorrentFlags.AUTO_MANAGED.inv()));

        String id = params.getInfoHashes().getBest().toHex();
        if (entries.containsKey(id)) {
            notices.add("Already in your list.");
            return;
        }
        merger.release(id);
        ErrorCode error = new ErrorCode(new error_code());
        TorrentHandle handle = session.addTorrent(params, error);
        if (error.isError() || !handle.isValid()) {
            notices.add("Could not add torrent: " + error.getMessage());
            return;
        }
        removed.remove(id);
        Entry entry = new Entry(id, handle, isNew ? new Extras() : Extras.load(extrasFile(id)));
        entries.put(id, entry);
        entry.storageOpen = !listed;
        if (isNew) {
            entry.extras.review = review;
            entry.extras.takeAll = !review && !listed;
            entry.extras.order = entries.values().stream().mapToLong(e -> e.extras.order).max().orElse(0) + 1;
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
        e.mergeable = Merger.able(info);
        if (info == null) return;
        boolean big = largest(info) >= bigFileBytes, claimed = status.storageMode() == StorageMode.STORAGE_MODE_ALLOCATE;
        if (e.storageOpen && big && !claimed) {
            // Nothing is written yet: until this method picks the files, a torrent without a list takes none.
            e.reopening = true;
            requestSave(e);
            return;
        }
        e.inOneGo = big && claimed;
        if (big) deleteLeftovers(e, info);
        if (!info.isPrivate() && config.extraTrackers()) {
            Set<String> known = new LinkedHashSet<>();
            for (AnnounceEntry t : e.handle.trackers()) known.add(t.url());
            for (String url : trackers.urls()) if (!known.contains(url)) e.handle.addTracker(new AnnounceEntry(url));
        }
        List<FileView> files = files(e, status);
        e.warning = FileKind.suspect(status.name(), files);
        e.playFile = FileKind.playFile(files);
        if (e.extras.takeAll) {
            e.extras.takeAll = false;
            e.settling = true;
            Priority[] all = new Priority[info.numFiles()];
            java.util.Arrays.fill(all, Priority.DEFAULT);
            e.handle.prioritizeFiles(all);
        }
        if (e.extras.watch || e.inOneGo) applyWatch(e);
        if (!e.extras.review) {
            long missing = status.totalWanted() - status.totalWantedDone();
            warnIfFull(e, missing > 0 ? missing : status.isFinished() ? 0 : info.totalSize());
        }
        requestSave(e);
    }

    /** Says so when a download will not fit on its drive. */
    private void warnIfFull(Entry e, long missing) {
        try {
            long free = Files.getFileStore(Path.of(e.handle.savePath())).getUsableSpace();
            if (free < missing) {
                notices.add(e.handle.status(STATUS_FIELDS).name() + " needs " + Format.size(missing) + ", but that drive has " + Format.size(free) + " free.");
            }
        } catch (IOException ignored) {
            // The drive may be unplugged; libtorrent reports that itself when it writes.
        }
    }

    private static long wantedBytes(TorrentInfo info, Priority[] priorities) {
        long bytes = 0;
        for (int i = 0; i < priorities.length; i++) if (priorities[i] != Priority.IGNORE) bytes += info.files().fileSize(i);
        return bytes;
    }

    /** In-order downloading, with the ends of the video first: players read the index there before they show a picture. */
    private void applyWatch(Entry e) {
        if (!e.extras.watch && !e.inOneGo && !Settings.on(config, "sequential")) {
            e.handle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD);
            return;
        }
        e.handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD);
        TorrentInfo info = e.handle.torrentFile();
        // Writing the end of a file that is claimed in full makes Windows fill everything before it first.
        if (!e.extras.watch || e.inOneGo || info == null || e.playFile < 0 || e.handle.filePriority(e.playFile) == Priority.IGNORE) return;
        int first = info.files().pieceIndexAtFile(e.playFile), last = info.files().lastPieceIndexAtFile(e.playFile);
        for (int piece : new int[] {first, first + 1, last - 1, last}) {
            if (piece >= first && piece <= last) e.handle.piecePriority(piece, Priority.TOP_PRIORITY);
        }
    }

    private static long largest(TorrentInfo info) {
        long largest = 0;
        for (int i = 0; i < info.numFiles(); i++) largest = Math.max(largest, info.files().fileSize(i));
        return largest;
    }

    /** Adds a torrent again from its saved state, this time claiming its files in full. */
    private void reopen(Entry e) throws IOException {
        AddTorrentParams params = readResume(resumeFile(e.id));
        if (e.newDir == null || e.check) params.setStorageMode(StorageMode.STORAGE_MODE_ALLOCATE);
        if (e.newDir != null) params.setSavePath(e.newDir.toString());
        if (e.check) {
            // Without a record of what is in place, every piece is read back and checked.
            params.swig().set_have_pieces(new bitfield());
            params.swig().set_verified_pieces(new bitfield());
            params.swig().set_unfinished_pieces(new int_bitfield_map());
            // The check runs right away, also for a paused or finished download. A paused one is paused again after it.
            torrent_flags_t flags = params.getFlags().and_(TorrentFlags.PAUSED.inv());
            params.setFlags(e.extras.held ? flags : flags.or_(TorrentFlags.STOP_WHEN_READY));
            e.extras.held = false;
            e.extras.save(extrasFile(e.id));
        }
        List<String> order = List.copyOf(entries.keySet());
        session.removeTorrent(e.handle);
        entries.remove(e.id);
        start(params, false, false);
        for (String id : order) if (entries.containsKey(id)) entries.put(id, entries.remove(id));
    }

    // ---- Files that Windows refuses to extend ----

    /** Called when a write failed because the file lies in too many parts. Repairs it if the drive has room for a copy. */
    void rebuild(String id, String filename) {
        with(id, e -> {
            TorrentInfo info = e.handle.torrentFile();
            if (e.rebuild != null || info == null) return;
            Path file = Path.of(e.handle.savePath()).resolve(filename);
            Rebuild.Part part = null;
            for (int i = 0; i < info.numFiles(); i++) {
                if (Path.of(info.files().filePath(i, e.handle.savePath())).equals(file)) part = new Rebuild.Part(file, file, info.files().fileSize(i));
            }
            if (part == null) {
                notices.add("Cannot write " + file.getFileName() + ": it lies in too many parts on the drive.");
                return;
            }
            long room = room(file.getParent()), need = part.size() + KEEP_FREE_BYTES;
            if (room < 0 || room >= need) {
                notices.add("Repairing " + file.getFileName() + ". Nothing you downloaded is lost, and it carries on by itself.");
                rewrite(e, new Rebuild(List.of(part)));
            } else if (!inDownloadFolder(e) && room(config.downloadDir()) >= size(partsFor(e, info, config.downloadDir())) + KEEP_FREE_BYTES) {
                move(e, info);
            } else {
                notices.add(file.getFileName() + " needs repair, which takes " + Format.size(need) + " of free space. " + drive(file) + " has "
                        + Format.size(room) + ". Free some space there, or choose a download folder on a drive with more room, then press Resume.");
            }
        });
    }

    @Override
    public void relocate(String id) {
        with(id, e -> {
            TorrentInfo info = e.handle.torrentFile();
            if (e.rebuild != null || e.reopening || e.extras.review || info == null || inDownloadFolder(e)) return;
            if (sameDrive(e)) {
                move(e, info);
                return;
            }
            if (!e.extras.oldDir.isEmpty()) {
                notices.add("It was moved before. Delete the old copy first.");
                return;
            }
            long need = size(partsFor(e, info, config.downloadDir())) + KEEP_FREE_BYTES, room = room(config.downloadDir());
            if (room >= 0 && room < need) notices.add("Moving it takes " + Format.size(need) + ". " + drive(config.downloadDir()) + " has " + Format.size(room) + ".");
            else move(e, info);
        });
    }

    /**
     * Nothing may be written outside the download folder, so a download that would do so is brought in first. If that
     * is not possible it is paused, and only the user can let it carry on where it is.
     */
    private boolean bringIn(Entry e, TorrentStatus s, boolean startAfter) {
        Path folder = config.downloadDir();
        if (e.rebuild != null || e.reopening || inDownloadFolder(e) || folder.equals(e.askedFor)) return false;
        TorrentInfo info = e.handle.torrentFile();
        if (info == null) return false;
        e.askedFor = folder;
        long need = size(partsFor(e, info, folder)) + KEEP_FREE_BYTES, room = room(folder);
        if (sameDrive(e) || e.extras.oldDir.isEmpty() && (room < 0 || room >= need)) {
            if (startAfter) e.extras.held = true;
            move(e, info);
            return true;
        }
        e.handle.pause();
        e.extras.held = false;
        requestSave(e);
        notices.add(s.name() + " is paused. It is saved in " + e.handle.savePath() + ", and moving it to your ByteHole folder takes " + Format.size(need)
                + " there. Press Resume to let it carry on where it is.");
        return true;
    }

    /** Saved outside the download folder, and in a state in which it can be moved. */
    private boolean canBringIn(Entry e, Phase phase) {
        return switch (phase) {
            case REBUILDING, REVIEW, METADATA, CHECKING -> false;
            default -> !e.reopening && e.metadataHandled && e.extras.oldDir.isEmpty() && !inDownloadFolder(e);
        };
    }

    private boolean sameDrive(Entry e) {
        try {
            Path there = config.downloadDir();
            while (there != null && !Files.exists(there)) there = there.getParent();
            return there != null && Files.getFileStore(Path.of(e.handle.savePath())).equals(Files.getFileStore(there));
        } catch (IOException problem) {
            return false;
        }
    }

    /** Brings everything to the download folder. On another drive that is a copy, and the originals stay until the user deletes them. */
    private void move(Entry e, TorrentInfo info) {
        // Never write over what is there already: another torrent app may be using the same folder.
        Path base = config.downloadDir(), target = base;
        for (int n = 1; taken(e, info, target); n++) target = base.resolve("Moved " + n);
        e.moveTo = target;
        notices.add("Moving " + e.handle.status(STATUS_FIELDS).name() + " to " + target + ". It carries on there by itself.");
        rewrite(e, new Rebuild(partsFor(e, info, target), sameDrive(e)));
    }

    private static boolean taken(Entry e, TorrentInfo info, Path target) {
        return partsFor(e, info, target).stream().anyMatch(part -> Files.exists(part.to()));
    }

    /** The files that exist so far, and where they go in another folder. */
    private static List<Rebuild.Part> partsFor(Entry e, TorrentInfo info, Path target) {
        List<Rebuild.Part> parts = new ArrayList<>();
        for (int i = 0; i < info.numFiles(); i++) {
            Path from = Path.of(info.files().filePath(i, e.handle.savePath()));
            if (!info.files().padFileAt(i) && Files.isRegularFile(from)) {
                parts.add(new Rebuild.Part(from, Path.of(info.files().filePath(i, target.toString())), info.files().fileSize(i)));
            }
        }
        // Pieces shared with files the user did not want are kept in here.
        Path rest = Path.of(e.handle.savePath(), "." + e.id + ".parts");
        if (Files.isRegularFile(rest)) parts.add(new Rebuild.Part(rest, target.resolve(rest.getFileName()), rest.toFile().length()));
        return parts;
    }

    private static long size(List<Rebuild.Part> parts) { return parts.stream().mapToLong(Rebuild.Part::size).sum(); }

    private boolean inDownloadFolder(Entry e) { return Path.of(e.handle.savePath()).startsWith(config.downloadDir()); }

    private static String drive(Path path) {
        Path root = path.toAbsolutePath().getRoot();
        return Windows.PRESENT && root != null ? "Drive " + root.toString().replace("\\", "") : "The drive";
    }

    /** Pauses the download, waits until everything it holds is on the drive, then lets the copy run. */
    private void rewrite(Entry e, Rebuild rebuild) {
        e.rebuild = rebuild;
        guardFolder();
        TorrentStatus s = e.handle.status(STATUS_FIELDS);
        if (!isPaused(s) || s.errorCode().isError()) e.extras.held = true;      // so it carries on by itself, also after a restart
        e.handle.pause();
        requestSave(e);
        e.handle.flushCache();
        // Normally the flush reports back. If it does not, the result is verified to be safe.
        worker.schedule(guarded(() -> copy(e, rebuild, true)), FLUSH_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public void deleteOldCopy(String id) {
        with(id, e -> {
            TorrentInfo info = e.handle.torrentFile();
            if (info == null || oldCopy(e, e.handle.status(STATUS_FIELDS)) == null) return;
            Path old = Path.of(e.extras.oldDir), here = Path.of(e.handle.savePath());
            for (int i = 0; i < info.numFiles(); i++) {
                Path file = Path.of(info.files().filePath(i, old.toString()));
                if (file.startsWith(old) && !old.equals(here)) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(old.resolve("." + id + ".parts"));
            deleteEmptyFolders(info, old);
            e.extras.oldDir = "";
            requestSave(e);
            notices.add("The old copy is deleted.");
        });
    }

    private static void deleteEmptyFolders(TorrentInfo info, Path base) {
        for (int i = 0; i < info.numFiles(); i++) {
            for (Path dir = Path.of(info.files().filePath(i, base.toString())).getParent(); dir != null && !dir.equals(base) && dir.startsWith(base); dir = dir.getParent()) {
                if (Files.exists(dir) && !deleteIfEmpty(dir)) break;
            }
        }
    }

    private static boolean deleteIfEmpty(Path dir) {
        try {
            return Files.deleteIfExists(dir);
        } catch (IOException e) {
            return false;       // something else is in there
        }
    }

    /** Holds the download folder and everything ByteHole keeps in it, except what is on the move. */
    private void guardFolder() {
        Set<Path> wanted = new LinkedHashSet<>(), locked = new HashSet<>();
        if (Settings.on(config, "folderGuard")) {
            boolean lock = Settings.on(config, "fileLock");
            Path root = config.downloadDir();
            wanted.add(root);
            for (Entry e : entries.values()) {
                if (e.rebuild != null || e.reopening || ticks < e.looseUntil || !e.handle.isValid() || !e.metadataHandled || !inDownloadFolder(e)) continue;
                if (!e.pathsFor.equals(e.handle.savePath())) {
                    e.pathsFor = e.handle.savePath();
                    e.paths = paths(e.handle.torrentFile(), e.pathsFor, root);
                }
                if (wanted.size() < GUARDED_FILES) wanted.addAll(e.paths);
                // Only a complete torrent is never written to again, unless a recheck finds damage.
                if (lock && ticks >= e.unlockedUntil && e.handle.status().isSeeding()) locked.addAll(e.paths);
            }
        }
        wanted.removeAll(letGo);
        guard.protect(wanted, locked);
    }

    private static Set<Path> paths(TorrentInfo info, String savePath, Path root) {
        Set<Path> paths = new LinkedHashSet<>();
        if (info == null) return paths;
        for (int i = 0; i < info.numFiles() && paths.size() < GUARDED_FILES; i++) {
            if (info.files().padFileAt(i)) continue;
            for (Path path = Path.of(info.files().filePath(i, savePath)); path != null && path.startsWith(root) && !path.equals(root); path = path.getParent()) paths.add(path);
        }
        return paths;
    }

    /** The folder with the files from before a move, once the moved ones are checked and hold at least as much. */
    private static String oldCopy(Entry e, TorrentStatus s) {
        boolean checked = switch (s.state()) {
            case DOWNLOADING, FINISHED, SEEDING -> !s.errorCode().isError();
            default -> false;
        };
        return !e.extras.oldDir.isEmpty() && !e.reopening && checked && s.totalDone() >= e.extras.oldBytes ? e.extras.oldDir : null;
    }

    private void copy(Entry e, Rebuild rebuild, boolean verify) {
        rebuild.start(problem -> submit(() -> {
            if (rebuild.isCancelled() || !e.handle.isValid()) return;
            e.rebuild = null;
            Path target = e.moveTo;
            e.moveTo = null;
            e.handle.swig().clear_error();
            if (problem == null && target != null) {
                Path old = Path.of(e.handle.savePath());
                e.newDir = target;
                e.reopening = true;
                e.check = !rebuild.renames() || verify;
                if (rebuild.renames()) {
                    deleteEmptyFolders(e.handle.torrentFile(), old);
                } else {
                    e.extras.oldDir = old.toString();
                    e.extras.oldBytes = e.handle.status(STATUS_FIELDS).totalDone();
                    notices.add("The files are copied. ByteHole checks them now" + (e.extras.held ? ", then the download carries on." : "."));
                }
            } else if (problem != null) {
                e.extras.held = false;
                notices.add("The file could not be repaired: " + problem.getMessage() + ". Press Resume to try again.");
            } else {
                if (verify || rebuild.originalChanged()) e.handle.forceRecheck();
                notices.add("The file is repaired. " + (e.extras.held ? "The download carries on." : "Press Resume to carry on."));
            }
            requestSave(e);
        }));
    }

    /** A crash during a rebuild leaves the unfinished copy behind. */
    private static void deleteLeftovers(Entry e, TorrentInfo info) {
        for (int i = 0; i < info.numFiles(); i++) {
            if (info.files().fileSize(i) < bigFileBytes) continue;
            Path copy = Rebuild.copyOf(Path.of(info.files().filePath(i, e.handle.savePath())));
            try {
                Files.deleteIfExists(copy);
            } catch (IOException problem) {
                Log.error("Could not delete " + copy, problem);
            }
        }
    }

    /** Runs once when a download completes. */
    private void onFinished(Entry e, TorrentStatus s) {
        notices.add(s.name() + " has finished.");
        finished.add(new Finished(e.id, s.name()));
        if (!Settings.on(config, "autoSort")) return;
        Path here = Path.of(e.handle.savePath());
        String folder = FileKind.mostly(files(e, s)).folder;
        if (here.endsWith(folder)) return;
        e.looseUntil = Long.MAX_VALUE;
        guardFolder();
        e.handle.moveStorage(here.resolve(folder).toString());
    }

    // ---- Queue ----

    /** Lets the first few downloads run and holds the rest. Paused, finished and failed ones do not take a place. */
    private void lineUp(Map<Entry, TorrentStatus> statuses) {
        List<Lineup.Slot> wanting = new ArrayList<>();
        statuses.forEach((e, s) -> {
            boolean paused = isPaused(s);
            boolean running = !paused && (s.state() == TorrentStatus.State.DOWNLOADING || s.state() == TorrentStatus.State.DOWNLOADING_METADATA);
            if (e.extras.review || e.rebuild != null || e.reopening || s.errorCode().isError() || !(running || paused && e.extras.held)) return;
            e.slowSeconds = running && s.downloadPayloadRate() + merger.rate(e.id) < SLOW_BYTES ? e.slowSeconds + 1 : 0;
            wanting.add(new Lineup.Slot(e.id, running, e.slowSeconds > SLOW_AFTER_SECONDS));
        });
        Set<String> chosen = Lineup.choose(wanting, Settings.number(config, "activeDownloads"));
        for (Lineup.Slot slot : wanting) {
            Entry e = entries.get(slot.id());
            if (chosen.contains(slot.id()) == slot.running()) continue;
            e.extras.held = slot.running();
            if (slot.running()) e.handle.pause();
            else e.handle.resume();
            requestSave(e);
        }
    }

    // ---- Limits, disk room and the VPN guard ----

    private int limit(String usual, String gentler) {
        int own = Settings.number(config, usual);
        return 1024 * (gentle ? Schedule.tighter(own, Settings.number(config, gentler)) : own);
    }

    private void limitDownload() {
        gentle = Schedule.isGentle(config, LocalTime.now(), Windows.idleSeconds());
        int wanted = limit("downLimitKb", "gentleDownKb");
        if (isQuiet()) wanted = Schedule.tighter(wanted, QUIET_BYTES);
        if (wanted == downloadCap) return;
        downloadCap = wanted;
        SettingsPack change = new SettingsPack();
        change.downloadRateLimit(wanted);
        session.applySettings(change);
    }

    /** Stops a drive from filling to the last byte, which would fail the download and trouble Windows. */
    private void watchRoom(Map<Entry, TorrentStatus> statuses) {
        freeBytes = room(config.downloadDir());
        Map<String, Long> rooms = new HashMap<>();
        statuses.forEach((e, s) -> {
            if (phase(e, s) != Phase.DOWNLOADING) return;
            long room = rooms.computeIfAbsent(e.handle.savePath(), dir -> room(Path.of(dir)));
            if (room < 0 || room > KEEP_FREE_BYTES) return;
            e.handle.pause();
            e.extras.held = false;
            requestSave(e);
            notices.add(s.name() + " was paused because its drive is almost full. Free some space, then resume it.");
        });
    }

    /** Free bytes where a folder is or will be, or -1 when unknown. */
    private static long room(Path dir) {
        try {
            Path there = dir;
            while (there != null && !Files.exists(there)) there = there.getParent();
            return there == null ? -1 : Files.getFileStore(there).getUsableSpace();
        } catch (IOException e) {
            return -1;
        }
    }

    /**
     * With the guard on, all traffic is tied to the VPN adapter's own address. If the VPN drops, that address is gone
     * and nothing can leave another way, even before the next check pauses everything.
     */
    private void guardVpn() {
        boolean on = Settings.on(config, "vpnGuard");
        List<InetAddress> through = on ? Vpn.addresses(Settings.get(config, "vpnName")) : List.of();
        guarded = on && through.isEmpty();
        String listen = !on ? "0.0.0.0:" + port + ",[::]:" + port
                : guarded ? "127.0.0.1:" + port : String.join(",", through.stream().map(a -> Vpn.endpoint(a, port)).toList());
        String outgoing = !on ? "" : guarded ? "127.0.0.1"
                : String.join(",", through.stream().map(a -> a.getHostAddress().replaceFirst("%.*", "")).toList());
        if (!boundTo.equals(listen)) {
            boolean first = boundTo.isEmpty() && !on;       // the session already started this way
            boundTo = listen;
            if (!first) {
                portMapped = false;
                reachable = false;
                SettingsPack change = new SettingsPack();
                change.listenInterfaces(listen);
                change.setString(string_types.outgoing_interfaces.swigValue(), outgoing);
                session.applySettings(change);
            }
        }
        if (guarded == session.isPaused()) return;
        if (guarded) session.pause();
        else session.resume();
        notices.add(guarded ? "Your VPN is off, so every torrent is paused." : "Torrents are running again.");
    }

    // ---- The once-a-second tick ----

    private void tick() {
        if (closed) return;
        ticks++;
        manager.postSessionStats();
        if (ticks % PROBE_EVERY_SECONDS == 0) Thread.ofVirtual().start(this::probeLatency);

        limitDownload();
        if (Settings.on(config, "vpnGuard") || guarded) guardVpn();
        Map<Entry, TorrentStatus> statuses = new LinkedHashMap<>();

        long now = System.nanoTime();
        double live = 0, up = 0;
        int connected = 0;
        boolean anyDownloading = false;
        record Row(Entry entry, TorrentStatus status, List<PeerInfo> peers) {}
        List<Row> rows = new ArrayList<>();
        Map<String, Merger.Target> merging = new HashMap<>();

        for (Entry e : entries.values()) {
            if (!e.handle.isValid()) continue;
            TorrentStatus s = e.handle.status(STATUS_FIELDS);
            if (s.hasMetadata() && !e.metadataHandled) onMetadata(e, s);
            live += s.downloadPayloadRate() + merger.rate(e.id);
            up += s.uploadPayloadRate();
            connected += s.numPeers();
            if (s.totalWanted() > 0) e.settling = false;
            if (e.looseUntil == Long.MAX_VALUE && !s.isMovingStorage() && !e.handle.savePath().equals(e.pathsFor)) e.looseUntil = 0;
            if (s.state() == TorrentStatus.State.DOWNLOADING && !isPaused(s) && !e.extras.review && !e.settling) bringIn(e, s, true);
            statuses.put(e, s);
            boolean paused = isPaused(s), choosing = e.extras.review;

            boolean downloading = s.state() == TorrentStatus.State.DOWNLOADING && !paused && !choosing && !guarded;
            boolean complete = s.isFinished() && !choosing && !e.extras.takeAll && s.totalWanted() > 0;
            if (complete && !e.finished && e.downloaded) onFinished(e, s);
            e.finished = complete;
            e.downloaded = downloading || e.downloaded && !complete;
            if (downloading) e.extras.speeds.add(s.downloadPayloadRate() + merger.rate(e.id));
            anyDownloading |= downloading;
            if (downloading && e.mergeable && !e.reopening) merging.put(e.id, target(e));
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
            if (complete && !paused && (!config.seedAfter() || sharedEnough) && !e.stoppedAfterFinish) {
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

        merger.tick(ticks, Settings.on(config, "swarmMerge") ? merging : Map.of());
        if (!guarded && !isQuiet()) lineUp(statuses);
        if (ticks % GUARD_EVERY_SECONDS == 1) guardFolder();
        if (ticks % ROOM_EVERY_SECONDS == 1) watchRoom(statuses);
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
        view = new SessionView(List.copyOf(torrents), live, sessionSpeed.bytesPerSecond(), up, connected, dhtNodes,
                reachable, portMapped, port, uploadCap, piecesPassed, linePeak, history.clone(),
                freeBytes, gentle, guarded, (double) queuedWriteBytes / diskQueueLimit);
    }

    private TorrentView describe(Entry e, TorrentStatus s, List<PeerInfo> peers, double lineRate, boolean detailed) {
        int offering = 0, sending = 0, connected = 0;
        for (PeerInfo p : peers) {
            if ((p.flags() & CONNECTING) != 0) continue;
            connected++;
            if ((p.flags() & REMOTE_CHOKED) == 0) offering++;
            if (p.downSpeed() > 1000) sending++;
        }
        Phase phase = phase(e, s);
        double live = s.downloadPayloadRate() + merger.rate(e.id);
        TorrentView.Merge merge = merger.tally(e.id, e.mergeable, e.extras.merged);
        double trueRate = e.trueSpeed.bytesPerSecond();
        long remaining = s.totalWanted() - s.totalWantedDone();
        long downloadSeconds = Math.max(0, (s.activeDuration() - s.finishedDuration()) / 1000);
        long gained = Math.min(s.totalWantedDone(), s.allTimeDownload() + e.extras.merged);
        double average = downloadSeconds >= 30 ? (double) gained / downloadSeconds : -1;

        Verdict verdict = null;
        if (phase == Phase.DOWNLOADING || phase == Phase.METADATA) {
            verdict = Verdict.of(new Verdict.Facts(s.hasMetadata(), connected, s.numSeeds(), offering, sending,
                    Math.max(s.numComplete(), s.listSeeds()), s.distributedCopies(), live, lineRate, linePeak,
                    (double) queuedWriteBytes / diskQueueLimit, reachable, (System.nanoTime() - e.addedNanos) / 1_000_000_000L,
                    new Verdict.Line(link, lineMbps, downloadCap, gentle)));
        }
        if (phase == Phase.DOWNLOADING && isQuiet()) {
            verdict = new Verdict(Verdict.Level.WAITING, "Holding for a connection test", "Every peer stays connected. Full speed returns in a few seconds.");
        } else if (phase == Phase.REBUILDING) {
            String percent = (int) (e.rebuild.fraction() * 100) + "%", after = e.extras.held ? "the download carries on by itself." : "the download stays paused afterwards.";
            verdict = e.moveTo != null ? new Verdict(Verdict.Level.WAITING, "Moving to " + e.moveTo + ", " + percent,
                    (e.rebuild.renames() ? "" : "The original stays where it is. The copy is checked piece by piece. ") + Character.toUpperCase(after.charAt(0)) + after.substring(1))
                    : new Verdict(Verdict.Level.WAITING, "Repairing the file, " + percent, "Windows stored it in too many small parts to add more. It is being written out in one piece. Your data is kept, and "
                            + after);
        }
        if (phase == Phase.DOWNLOADING && merge.helping() > 0 && s.distributedCopies() < 1 && !isQuiet()) {
            verdict = new Verdict(Verdict.Level.LIMITED, "Filled in from " + (merge.helping() == 1 ? "another torrent" : merge.helping() + " other torrents"),
                    "Nobody in this download's own swarm has all of it, but the same files are shared elsewhere. Every piece is checked before it is used.");
        }
        String name = s.name() == null || s.name().isBlank() ? "Magnet " + e.id.substring(0, 8) : s.name();
        boolean choosing = phase == Phase.REVIEW;
        TorrentInfo info = s.hasMetadata() ? e.handle.torrentFile() : null;
        TorrentView.Extra extra = new TorrentView.Extra(e.extras.watch, ready(e, s, info),
                info == null || e.playFile < 0 ? null : Path.of(e.handle.savePath(), info.files().filePath(e.playFile)).toString(),
                e.warning == null ? null : e.warning.text(), e.extras.speeds.step(), detailed ? e.extras.speeds.points() : new float[0],
                s.allTimeUpload(), s.finishedDuration() / 1000, Math.max(0, s.completedTime()), oldCopy(e, s), canBringIn(e, phase), merge);
        return new TorrentView(e.id, name, phase, choosing ? 0 : s.progress(), s.totalWantedDone(),
                choosing ? info == null ? 0 : info.totalSize() : s.totalWanted(),
                live, trueRate, average, s.uploadPayloadRate(),
                TrueSpeed.secondsLeft(remaining, trueRate), TrueSpeed.secondsLeft(remaining, live), downloadSeconds,
                s.totalFailedBytes() + s.totalRedundantBytes(),
                connected, s.numSeeds(), offering, Math.max(s.numComplete(), s.listSeeds()),
                verdict, phase == Phase.FAILED ? problem(s.errorCode()) : null, e.handle.savePath(),
                detailed || choosing ? files(e, s) : List.of(), peerViews(peers), extra);
    }

    /** The share of the playable file that is in place without a gap from its start. Looks at new pieces only. */
    private static float ready(Entry e, TorrentStatus s, TorrentInfo info) {
        if (info == null || e.playFile < 0) return -1;
        if (s.isSeeding()) return 1;
        if (!e.extras.watch && !s.isFinished()) return 0;
        int first = info.files().pieceIndexAtFile(e.playFile), count = info.files().lastPieceIndexAtFile(e.playFile) - first + 1;
        for (int budget = 2000; budget > 0 && e.playPiece < count && e.handle.havePiece(first + e.playPiece); budget--) e.playPiece++;
        return (float) e.playPiece / count;
    }

    private static String problem(ErrorCode error) {
        return tooManyParts(error) ? "Windows cannot add to this file, because it lies in too many parts on the drive. Press Resume to repair it."
                : error.getMessage();
    }

    private static boolean tooManyParts(ErrorCode error) {
        return Windows.PRESENT && error.getValue() == Rebuild.WINDOWS_ERROR;
    }

    private static Phase phase(Entry e, TorrentStatus s) {
        if (e.rebuild != null) return Phase.REBUILDING;
        if (s.errorCode().isError()) return Phase.FAILED;
        boolean paused = isPaused(s);
        if (e.extras.review) return Phase.REVIEW;
        if (paused && e.extras.held) return Phase.QUEUED;
        // Without a chosen file a torrent counts as finished, which it is not.
        if (s.isFinished() && !paused && (e.extras.takeAll || e.settling)) return Phase.METADATA;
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
            files.add(new FileView(i, storage.filePath(i), storage.fileSize(i), i < done.length ? done[i] : 0, wanted,
                    e.warning != null && e.warning.files().contains(i)));
        }
        return files;
    }

    /**
     * Dials peers over TCP, which outruns uTP by a wide margin. When peers are scarce it also dials over uTP, because
     * that is the only way to reach someone who is behind a closed port as well.
     */
    private void reachFurther(boolean downloading, int connected) {
        downloadingSeconds = downloading ? downloadingSeconds + 1 : 0;
        String mode = tunable("utp");
        boolean scarce = downloading && (outgoingUtp || downloadingSeconds > SCARCE_AFTER_SECONDS && connected < SCARCE_PEERS);
        boolean wanted = mode.equals("on") || mode.equals("auto") && scarce;
        if (wanted == outgoingUtp) return;
        outgoingUtp = wanted;
        SettingsPack change = new SettingsPack();
        change.setBoolean(bool_types.enable_outgoing_utp.swigValue(), wanted);
        session.applySettings(change);
        Log.info("Dialling over uTP as well: " + wanted);
    }

    /** A setting, or the value being tried out in its place. */
    private String tunable(String key) { return trial.getOrDefault(key, Settings.get(config, key)); }

    /** The choices on the Advanced page. Everything here can change while downloads run. */
    private void applyUserSettings() {
        SettingsPack change = new SettingsPack();
        change.setInteger(int_types.connections_limit.swigValue(), Integer.parseInt(tunable("maxConnections")));
        change.setInteger(int_types.max_out_request_queue.swigValue(), Integer.parseInt(tunable("requestQueue")));
        change.setInteger(int_types.connection_speed.swigValue(), Integer.parseInt(tunable("connectRate")));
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
        change.setBoolean(bool_types.enable_incoming_utp.swigValue(), !tunable("utp").equals("off"));
        int wantedPort = config.listenPort();
        if (wantedPort != port) {
            port = wantedPort;
            boundTo = "the old port";
        }
        session.applySettings(change);
        limitDownload();
        guardVpn();
        for (Entry e : entries.values()) if (e.handle.isValid()) applyWatch(e);
        for (Entry e : entries.values()) {
            if (!e.handle.isValid() || !e.metadataHandled || e.extras.review || e.settling) continue;
            TorrentStatus s = e.handle.status(STATUS_FIELDS);
            if (s.state() == TorrentStatus.State.DOWNLOADING && !isPaused(s)) bringIn(e, s, true);
        }
        guardFolder();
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
        wanted = Schedule.tighter(wanted, limit("upLimitKb", "gentleUpKb"));
        if (isQuiet()) wanted = Schedule.tighter(wanted, QUIET_BYTES);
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
        e.extras.save(extrasFile(e.id));
        pendingSaves.add(e.id);
        e.handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT);
    }

    private Path resumeFile(String id) {
        return home.torrents().resolve(id + ".resume");
    }

    private Path extrasFile(String id) {
        return home.torrents().resolve(id + ".extra");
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
                    AlertType.SAVE_RESUME_DATA_FAILED.swig(), AlertType.PORTMAP.swig(), AlertType.FILE_ERROR.swig(), AlertType.CACHE_FLUSHED.swig(),
                    AlertType.TORRENT_FINISHED.swig(), AlertType.LISTEN_FAILED.swig(), AlertType.PERFORMANCE.swig(), AlertType.READ_PIECE.swig(), AlertType.INCOMING_CONNECTION.swig()};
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
                    with(id, e -> {
                        if (e.reopening) reopen(e);
                    });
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
                case READ_PIECE -> merger.read((ReadPieceAlert) alert);
                case FILE_ERROR -> {
                    FileErrorAlert failure = (FileErrorAlert) alert;
                    Log.info(alert.message());
                    if (merger.owns(Path.of(failure.handle().savePath()))) return;       // it notices by itself
                    if (tooManyParts(failure.error())) {
                        rebuild(failure.handle().status().getInfoHashes().getBest().toHex(), failure.filename());
                        return;
                    }
                    notices.add("Cannot write " + Path.of(failure.filename()).getFileName() + ": " + failure.error().getMessage());
                }
                case CACHE_FLUSHED -> with(((CacheFlushedAlert) alert).handle().status().getInfoHashes().getBest().toHex(), e -> {
                    if (e.rebuild != null) copy(e, e.rebuild, false);
                });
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
