package app.bytehole.engine;

import app.bytehole.core.Log;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.ErrorCode;
import org.libtorrent4j.FileSlice;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.PeerRequest;
import org.libtorrent4j.Priority;
import org.libtorrent4j.SessionHandle;
import org.libtorrent4j.StorageMode;
import org.libtorrent4j.TcpEndpoint;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.TorrentStatus;
import org.libtorrent4j.alerts.ReadPieceAlert;
import org.libtorrent4j.swig.error_code;
import org.libtorrent4j.swig.libtorrent;

/**
 * Swarm merging: fills a download with pieces of the same files from other torrents. Each of those runs as a helper
 * that the user does not see. It fetches only what the download still lacks, into a folder of its own, and every piece
 * has to match the fingerprint in the user's own torrent before it is handed over. One that does not match ends the
 * helper, so files that merely have the same size cost a few pieces and change nothing.
 *
 * <p>Used on the engine's thread only, except for {@link #read}.
 */
final class Merger implements AutoCloseable {
    /** How many torrents may help one download, and how many may be looked into for it at once. */
    private static final int MAX_HELPERS = 3, MAX_CANDIDATES = 8;
    private static final int METADATA_SECONDS = 90, IDLE_SECONDS = 240, HANDOVER_SECONDS = 60, PLAN_EVERY = 3;
    /** Smaller files match by chance too easily, and gain nothing. */
    private static final long SMALLEST_FILE = 1 << 20;
    /** What a helper is given to fetch at a time, at least, and what it may keep on the drive before it starts afresh. */
    private static final long WINDOW = 64L << 20, MOST_WINDOW = 512L << 20, TRIAL = 32L << 20;
    /** The most that is in memory for one helper while it is checked and written. */
    private static final long MOST_READ = 64L << 20;
    static long mostKept = 2L << 30;

    /** A part of a helper's piece that belongs at an offset of a piece of the download. */
    private record Part(int from, int fromOffset, int toOffset, int length) {}

    /** One piece of the download that a helper is fetching. */
    private static final class Errand {
        final int piece;
        final List<Part> parts;
        final Priority before;
        final Map<Integer, byte[]> read = new HashMap<>();
        boolean asked;
        long handedAt = -1;

        Errand(int piece, List<Part> parts, Priority before) {
            this.piece = piece;
            this.parts = parts;
            this.before = before;
        }

        Stream<Integer> needs() { return parts.stream().map(Part::from).distinct(); }
    }

    private static final class Helper {
        final String id, forId;
        final byte[] source;                // what it is added from, a torrent file or a magnet link
        final boolean magnet;
        TorrentHandle handle;
        long since, lastGain, gained = -1;
        /** Pieces of the download whose every byte is in a file that matches, or null while that is unknown. */
        int[] usable;
        Map<Integer, Integer> files = Map.of();     // the download's file number to the helper's
        boolean proven, dead, renew, eager;
        final Map<Integer, Errand> errands = new TreeMap<>();
        Set<Integer> fetching = Set.of();
        double rate;

        Helper(String id, String forId, byte[] source, boolean magnet) {
            this.id = id;
            this.forId = forId;
            this.source = source;
            this.magnet = magnet;
        }
    }

    /** A download as the engine sees it this second. {@code inOrder} asks for the earliest missing pieces first. */
    record Target(String id, TorrentHandle handle, boolean inOrder) {}

    private final SessionHandle session;
    private final Path dir;
    private final Consumer<Runnable> engine;
    private final Consumer<String> say;
    private final java.util.function.BiConsumer<String, Long> brought;
    private final Function<String, TorrentHandle> targets;
    private final Map<String, Helper> helpers = new LinkedHashMap<>();
    /** Torrents that turned out not to match, by download, so they are not tried twice. */
    private final Map<String, Set<String>> refused = new HashMap<>();
    private final ExecutorService checking = Executors.newSingleThreadExecutor(r -> new Thread(r, "merger"));
    private long now;

    /** {@code targets} finds a download by its id. {@code brought} is told of each piece that was handed over: the download's id and the piece's size. */
    Merger(SessionHandle session, Path dir, Consumer<Runnable> engine, Consumer<String> say, Function<String, TorrentHandle> targets, java.util.function.BiConsumer<String, Long> brought) {
        this.session = session;
        this.dir = dir;
        this.engine = engine;
        this.say = say;
        this.targets = targets;
        this.brought = brought;
        empty(dir);     // left behind when the app was cut off
    }

    // ---- Taking on helpers ----

    /** Looks into another torrent for this download. {@code taken} says which torrents the user has already. */
    void offer(Target target, byte[] source, boolean magnet, java.util.function.Predicate<String> taken) {
        TorrentInfo wanted = target.handle().torrentFile();
        // Members of a private tracker answer for what they fetch and share, so ByteHole stays out of that.
        if (!able(wanted)) return;
        try {
            AddTorrentParams params = params(source, magnet);
            String id = params.getInfoHashes().getBest().toHex();
            if (taken.test(id) || helpers.containsKey(id) || refused.getOrDefault(target.id(), Set.of()).contains(id)) return;
            if (helpers.values().stream().filter(h -> h.forId.equals(target.id())).count() >= MAX_CANDIDATES) return;
            Helper helper = new Helper(id, target.id(), source, magnet);
            helper.since = helper.lastGain = now;
            if (!magnet && !match(helper, target, params.getTorrentInfo())) {
                refuse(helper, "it has none of the same files");
                return;
            }
            helpers.put(id, helper);
            add(helper);
        } catch (IOException | RuntimeException e) {
            Log.info("Merging: a torrent could not be used: " + e);
        }
    }

    private static AddTorrentParams params(byte[] source, boolean magnet) throws IOException {
        error_code error = new error_code();
        var raw = magnet ? libtorrent.parse_magnet_uri(new String(source, java.nio.charset.StandardCharsets.UTF_8), error)
                : org.libtorrent4j.swig.add_torrent_params.load_torrent_buffer(org.libtorrent4j.Vectors.bytes2byte_vector(source), error);
        if (error.value() != 0) throw new IOException(error.message());
        return new AddTorrentParams(raw);
    }

    private void add(Helper h) throws IOException {
        AddTorrentParams params = params(h.source, h.magnet);
        Path place = Files.createDirectories(dir.resolve(h.id));
        params.setSavePath(place.toString());
        params.setStorageMode(StorageMode.STORAGE_MODE_SPARSE);
        params.setFlags(params.getFlags().and_(TorrentFlags.AUTO_MANAGED.inv()).and_(TorrentFlags.PAUSED.inv()).or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD));
        ErrorCode error = new ErrorCode(new error_code());
        h.handle = session.addTorrent(params, error);
        if (error.isError() || !h.handle.isValid()) throw new IOException(error.getMessage());
        h.fetching = Set.of();
        h.gained = -1;
        h.renew = false;
        h.handle.forceDHTAnnounce();
    }

    static boolean able(TorrentInfo info) { return info != null && !info.isPrivate() && info.infoHashes().hasV1(); }

    /** Pairs files of exactly the same size, by name where there are several, and works out which pieces they cover. */
    private static boolean match(Helper h, Target target, TorrentInfo theirs) {
        TorrentInfo ours = target.handle().torrentFile();
        if (theirs.isPrivate()) return false;
        FileStorage mine = ours.files(), other = theirs.files();
        Map<Long, List<Integer>> bySize = new HashMap<>();
        for (int i = 0; i < other.numFiles(); i++) if (!other.padFileAt(i) && other.fileSize(i) >= SMALLEST_FILE) bySize.computeIfAbsent(other.fileSize(i), s -> new ArrayList<>()).add(i);
        Map<Integer, Integer> files = new HashMap<>();
        for (int i = 0; i < mine.numFiles(); i++) {
            List<Integer> same = mine.padFileAt(i) ? null : bySize.get(mine.fileSize(i));
            if (same == null) continue;
            String name = mine.fileName(i);
            files.put(i, same.stream().filter(k -> other.fileName(k).equalsIgnoreCase(name)).findFirst().orElse(same.getFirst()));
        }
        if (files.isEmpty()) return false;
        Set<Integer> usable = new java.util.TreeSet<>();
        for (int file : files.keySet()) for (int p = mine.pieceIndexAtFile(file); p <= mine.lastPieceIndexAtFile(file); p++) usable.add(p);
        usable.removeIf(p -> ours.mapBlock(p, 0, ours.pieceSize(p)).stream().anyMatch(s -> s.size() > 0 && !mine.padFileAt(s.fileIndex()) && !files.containsKey(s.fileIndex())));
        h.files = files;
        h.usable = usable.stream().mapToInt(Integer::intValue).toArray();
        return h.usable.length > 0;
    }

    /** Where in the helper's pieces the bytes of one of the download's pieces are. */
    private static List<Part> parts(Helper h, TorrentInfo ours, TorrentInfo theirs, int piece) {
        List<Part> parts = new ArrayList<>();
        int at = 0;
        for (FileSlice slice : ours.mapBlock(piece, 0, ours.pieceSize(piece))) {
            Integer file = h.files.get(slice.fileIndex());
            for (long done = 0; file != null && done < slice.size(); ) {
                PeerRequest place = theirs.mapFile(file, slice.offset() + done, 1);
                int length = (int) Math.min(slice.size() - done, theirs.pieceSize(place.piece()) - place.start());
                parts.add(new Part(place.piece(), place.start(), at + (int) done, length));
                done += length;
            }
            at += (int) slice.size();       // padding stays zero
        }
        return parts;
    }

    // ---- Once a second ----

    void tick(long second, Map<String, Target> downloading) {
        now = second;
        for (Helper h : List.copyOf(helpers.values())) {
            Target target = downloading.get(h.forId);
            if (target == null) {
                drop(h, null);
                continue;
            }
            try {
                step(h, target);
            } catch (IOException | RuntimeException e) {
                Log.error("Merging with " + h.id + " failed", e);
                refuse(h, "it caused an error");
            }
        }
    }

    private void step(Helper h, Target target) throws IOException {
        TorrentStatus s = h.handle.status();
        if (s.errorCode().isError()) {
            refuse(h, s.errorCode().getMessage());
            return;
        }
        h.rate = s.downloadPayloadRate();
        if (!s.hasMetadata()) {
            if (now - h.since > METADATA_SECONDS) refuse(h, "nobody sent its file list");
            return;
        }
        TorrentInfo theirs = h.handle.torrentFile(), ours = target.handle().torrentFile();
        if (theirs == null || ours == null) return;
        if (h.usable == null && !match(h, target, theirs)) {
            refuse(h, "it has none of the same files");
            return;
        }
        if (helpers.values().stream().takeWhile(o -> o != h).filter(o -> o.forId.equals(h.forId) && o.usable != null).count() >= MAX_HELPERS) {
            drop(h, "enough others help already");
            return;
        }
        if (s.totalPayloadDownload() > h.gained) {
            h.gained = s.totalPayloadDownload();
            h.lastGain = now;
        }
        long reading = h.errands.values().stream().filter(e -> e.asked).mapToLong(e -> ours.pieceSize(e.piece)).sum();
        for (Iterator<Errand> all = h.errands.values().iterator(); all.hasNext(); ) {
            Errand e = all.next();
            boolean here = target.handle().havePiece(e.piece);
            if (!here && e.handedAt >= 0 && now - e.handedAt > HANDOVER_SECONDS) giveBack(target, e);
            else if (!here) {
                if (e.handedAt < 0 && !e.asked && (reading == 0 || reading + ours.pieceSize(e.piece) <= MOST_READ) && e.needs().allMatch(h.handle::havePiece)) {
                    e.asked = true;
                    reading += ours.pieceSize(e.piece);
                    e.needs().forEach(h.handle::readPiece);
                }
                continue;
            }
            all.remove();
        }
        if (s.totalDone() > mostKept) h.renew = true;
        if (h.renew) {
            if (!h.errands.isEmpty()) return;
            forget(h);
            add(h);
            return;
        }
        if (now % PLAN_EVERY == 0 || h.eager || h.errands.isEmpty()) plan(h, target, ours, theirs);
        if (now - h.lastGain > IDLE_SECONDS) refuse(h, "nobody there is sending");
    }

    /** Gives a helper its next pieces: those that nobody in the download's own swarm has come first. */
    private void plan(Helper h, Target target, TorrentInfo ours, TorrentInfo theirs) {
        h.eager = false;
        long given = h.errands.values().stream().mapToLong(e -> ours.pieceSize(e.piece)).sum();
        // Little at first, to find out whether the files really are the same. It is more than one piece because a torrent
        // that has all it wants hangs up on its seeds.
        long window = h.proven ? Math.clamp((long) h.rate * 30, WINDOW, MOST_WINDOW) : Math.max(TRIAL, 4L * ours.pieceLength());
        if (given < Math.max(1, window * 2 / 3)) {
            Set<Integer> busy = new HashSet<>();
            for (Helper o : helpers.values()) if (o.forId.equals(h.forId)) busy.addAll(o.errands.keySet());
            Priority[] priorities = target.handle().piecePriorities();
            int[] around = target.handle().pieceAvailability();
            List<Integer> open = IntStream.of(h.usable).filter(p -> !busy.contains(p) && p < priorities.length && priorities[p] != Priority.IGNORE && !target.handle().havePiece(p)).boxed().toList();
            // From the end, because the download's own peers tend to be busy elsewhere; in order when that is how it is written.
            Comparator<Integer> order = target.inOrder() ? Comparator.naturalOrder()
                    : Comparator.<Integer>comparingInt(p -> p < around.length ? around[p] : 0).thenComparing(Comparator.reverseOrder());
            for (int piece : open.stream().sorted(order).toList()) {
                if (given >= window) break;
                h.errands.put(piece, new Errand(piece, parts(h, ours, theirs, piece), priorities[piece]));
                // The download leaves these for last, so they are seldom fetched twice.
                target.handle().piecePriority(piece, Priority.LOW);
                given += ours.pieceSize(piece);
            }
        }
        Set<Integer> wanted = new HashSet<>();
        for (Errand e : h.errands.values()) e.needs().forEach(wanted::add);
        if (wanted.equals(h.fetching)) return;
        Priority[] theirsWanted = new Priority[theirs.numPieces()];
        Arrays.fill(theirsWanted, Priority.IGNORE);
        for (int p : wanted) theirsWanted[p] = Priority.DEFAULT;
        h.handle.prioritizePieces(theirsWanted);
        h.fetching = wanted;
    }

    private static void giveBack(Target target, Errand e) {
        if (target != null && target.handle().isValid() && !target.handle().havePiece(e.piece)) target.handle().piecePriority(e.piece, e.before);
    }

    // ---- Handing pieces over ----

    /** A helper's piece was read back. Called on libtorrent's thread, whose memory is only good until this returns. */
    void read(ReadPieceAlert alert) {
        TorrentHandle handle = alert.handle();
        if (!handle.isValid()) return;
        String id = handle.status().getInfoHashes().getBest().toHex();
        TorrentInfo info = handle.torrentFile();
        int piece = alert.piece();
        byte[] bytes = alert.bufferPtr() == 0 || info == null ? null
                : MemorySegment.ofAddress(alert.bufferPtr()).reinterpret(info.pieceSize(piece)).toArray(ValueLayout.JAVA_BYTE);
        engine.accept(() -> arrived(id, piece, bytes));
    }

    private void arrived(String id, int piece, byte[] bytes) {
        Helper h = helpers.get(id);
        if (h == null) return;
        for (Errand e : h.errands.values()) {
            if (!e.asked || e.handedAt >= 0 || e.needs().noneMatch(p -> p == piece)) continue;
            if (bytes == null) {
                e.asked = false;        // not on the drive yet; asked again in a second
                e.read.clear();
                continue;
            }
            e.read.put(piece, bytes);
            if (e.read.size() < e.needs().count()) continue;
            e.handedAt = now;
            Map<Integer, byte[]> read = Map.copyOf(e.read);
            e.read.clear();
            engine.accept(() -> hand(h, e, read));
        }
    }

    private void hand(Helper h, Errand e, Map<Integer, byte[]> read) {
        TorrentHandle target = targets.apply(h.forId);
        TorrentInfo ours = target == null || !target.isValid() ? null : target.torrentFile();
        if (ours == null || h.dead) return;
        int size = ours.pieceSize(e.piece);
        byte[] fingerprint = java.util.HexFormat.of().parseHex(ours.hashForPiece(e.piece).toHex());
        checking.execute(() -> {
            byte[] whole = new byte[size];
            for (Part part : e.parts) System.arraycopy(read.get(part.from()), part.fromOffset(), whole, part.toOffset(), part.length());
            boolean same = Arrays.equals(sha1(whole), fingerprint);
            boolean lacking = same && target.isValid() && !target.havePiece(e.piece);
            if (lacking) target.addPiece(e.piece, whole);
            engine.accept(() -> judged(h, same, lacking ? size : 0));
        });
    }

    private void judged(Helper h, boolean same, long bytes) {
        if (bytes > 0) brought.accept(h.forId, bytes);
        if (h.dead) return;
        if (!same) {
            refuse(h, "its files are the same size but not the same");
        } else if (!h.proven) {
            h.proven = h.eager = true;
            boolean first = helpers.values().stream().noneMatch(o -> o != h && o.proven && o.forId.equals(h.forId));
            Log.info("Merging: " + h.id + " has the same files as " + h.forId);
            TorrentHandle target = targets.apply(h.forId);
            if (first && target != null && target.isValid()) say.accept("Found the same files in another torrent, so " + target.status().name() + " now downloads from both.");
        }
    }

    private static byte[] sha1(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- Letting go ----

    private void refuse(Helper h, String why) {
        refused.computeIfAbsent(h.forId, id -> new HashSet<>()).add(h.id);
        drop(h, why);
    }

    private void drop(Helper h, String why) {
        if (why != null) Log.info("Merging: leaving out " + h.id + ", because " + why);
        h.dead = true;
        helpers.remove(h.id);
        TorrentHandle target = targets.apply(h.forId);
        for (Errand e : h.errands.values()) giveBack(target == null ? null : new Target(h.forId, target, false), e);
        h.errands.clear();
        forget(h);
    }

    private void forget(Helper h) {
        if (h.handle != null && h.handle.isValid()) session.removeTorrent(h.handle, SessionHandle.DELETE_FILES);
        h.handle = null;
    }

    /** Ends every helper of a download, and one that is itself what the user is adding. */
    void release(String id) {
        for (Helper h : List.copyOf(helpers.values())) if (h.id.equals(id) || h.forId.equals(id)) drop(h, null);
        refused.remove(id);
    }

    void connect(String id, TcpEndpoint peer) {
        Helper h = helpers.get(id);
        if (h != null && h.handle.isValid()) h.handle.swig().connect_peer(peer.swig());
    }

    boolean owns(Path file) { return file.startsWith(dir); }

    double rate(String id) { return helpers.values().stream().filter(h -> h.forId.equals(id) && h.proven).mapToDouble(h -> h.rate).sum(); }

    TorrentView.Merge tally(String id, boolean able, long bytes) {
        int helping = 0, checking = 0;
        for (Helper h : helpers.values()) {
            if (!h.forId.equals(id)) continue;
            if (h.proven) helping++;
            else checking++;
        }
        return new TorrentView.Merge(able, helping, checking, bytes);
    }

    @Override
    public void close() {
        for (Helper h : List.copyOf(helpers.values())) drop(h, null);
        checking.shutdown();
    }

    private static void empty(Path dir) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        } catch (IOException | java.io.UncheckedIOException e) {
            Log.info("Could not empty " + dir + ": " + e);
        }
    }
}
