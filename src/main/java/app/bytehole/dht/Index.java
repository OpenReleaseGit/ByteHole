package app.bytehole.dht;

import app.bytehole.core.Log;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * The torrents this PC has heard of on the DHT, in one SQLite file, so that searching them asks nobody. A torrent's
 * name and size are kept as they are; the words of its name and of its file names are kept only as a search index,
 * which takes about half the room of keeping the text too.
 *
 * <p>Everything is written by one thread, a batch at a time. Searches read through a connection of their own, which
 * the write-ahead log lets them do while a batch is written.
 */
public final class Index implements AutoCloseable {
    /** A torrent as its description gives it. {@code files} are paths inside it, without padding files. */
    public record Torrent(String hash, String name, long size, List<String> files) {}

    /** {@code seen} counts how often the torrent turned up, which says roughly how popular it is. {@code byName} is false when only a file name matched. */
    public record Hit(String hash, String name, long size, int files, long firstSeen, long lastSeen, int seen, boolean byName) {}

    /** {@code files} adds up the files of all torrents, {@code bytes} is the room the index takes on the drive. */
    public record Stats(long torrents, long files, long bytes) {}

    private static final int BATCH = 400, WAITING = 20_000, MERGE_PAGES = 200;
    /** What is indexed of one torrent at most: a huge file list adds little to what a search finds. */
    private static final int NAME_CHARS = 400, FILE_CHARS = 48_000;
    /** How full the index is after making room, so that it does not have to again right away. */
    private static final double ROOM_AFTER = 0.8;

    private sealed interface Work permits Add, Seen, Clear, Sync, Stop {}
    private record Add(Torrent torrent, long at) implements Work {}
    private record Seen(String hash, long at) implements Work {}
    private record Clear() implements Work {}
    private record Sync(CompletableFuture<Void> done) implements Work {}
    private record Stop() implements Work {}

    private final LongSupplier clock;
    private final Connection writing, reading;
    private final BlockingQueue<Work> waiting = new LinkedBlockingQueue<>(WAITING);
    private final Thread writer;
    private volatile long capBytes = Long.MAX_VALUE;
    private volatile Stats stats = new Stats(0, 0, 0);
    /** Set while the search index is still giving back the room of deleted torrents. Writer thread only, like the two counts. */
    private boolean merging;
    private long torrents, files;

    public Index(Path file) throws IOException { this(file, System::currentTimeMillis); }

    Index(Path file, LongSupplier clock) throws IOException {
        this.clock = clock;
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            writing = open(file);
            try (Statement s = writing.createStatement()) {
                // Has to be chosen before the first table exists; it lets the file shrink again without being rewritten.
                s.execute("PRAGMA auto_vacuum = INCREMENTAL");
                s.execute("PRAGMA journal_mode = WAL");
                s.execute("PRAGMA journal_size_limit = 8388608");
                s.execute("CREATE TABLE IF NOT EXISTS torrents (infohash BLOB PRIMARY KEY, name TEXT NOT NULL, size INTEGER NOT NULL,"
                        + " files INTEGER NOT NULL, first_seen INTEGER NOT NULL, last_seen INTEGER NOT NULL, seen INTEGER NOT NULL)");
                // Release names join their words with dots, dashes and underscores. The prefix indexes keep typing-as-you-go fast.
                s.execute("CREATE VIRTUAL TABLE IF NOT EXISTS words USING fts5(name, files, content='', contentless_delete=1,"
                        + " prefix='2 3', tokenize=\"unicode61 remove_diacritics 2 separators '._-'\")");
            }
            reading = open(file);
            writing.setAutoCommit(false);
            recount();
        } catch (SQLException | UnsatisfiedLinkError | ExceptionInInitializerError | NoClassDefFoundError e) {
            throw new IOException("the index file could not be opened: " + e.getMessage(), e);
        }
        writer = new Thread(this::write, "dht-index");
        writer.setDaemon(true);
        writer.start();
    }

    private static Connection open(Path file) throws SQLException {
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        try (Statement s = c.createStatement()) {
            s.execute("PRAGMA busy_timeout = 5000");
            s.execute("PRAGMA synchronous = NORMAL");
        }
        return c;
    }

    // ---- Writing, from any thread ----

    /** Adds a torrent, or notes that a known one was seen again. Dropped when the writer is far behind. */
    public void add(Torrent torrent) {
        if (torrent.hash().matches("[0-9a-f]{40}") && !torrent.name().isBlank()) waiting.offer(new Add(torrent, clock.getAsLong()));
    }

    /** Notes that a torrent turned up again. Unknown ones are ignored. */
    public void seen(String hash) {
        if (hash.matches("[0-9a-f]{40}")) waiting.offer(new Seen(hash, clock.getAsLong()));
    }

    /** Forgets every torrent. */
    public void clear() { put(new Clear()); }

    /** The most room the index may take. When it is over, the torrents seen least, and of those the oldest, make room. */
    public void cap(long bytes) {
        boolean less = bytes < capBytes;
        capBytes = bytes;
        // A smaller limit is acted on now rather than with the next torrent that happens to come in.
        if (less) put(new Sync(new CompletableFuture<>()));
    }

    /** Waits until everything handed in so far is written and any room to be made is made. */
    public void flush() {
        CompletableFuture<Void> done = new CompletableFuture<>();
        put(new Sync(done));
        try {
            done.get(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            Log.error("The DHT index did not finish writing", e);
        }
    }

    private void put(Work work) {
        try {
            waiting.put(work);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        put(new Stop());
        try {
            writer.join(10_000);
            synchronized (reading) {
                reading.close();
            }
            writing.close();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (SQLException e) {
            Log.error("Could not close the DHT index", e);
        }
    }

    // ---- Reading ----

    public Stats stats() { return stats; }

    public boolean knows(String hash) {
        synchronized (reading) {
            try (PreparedStatement q = reading.prepareStatement("SELECT 1 FROM torrents WHERE infohash = ?")) {
                q.setBytes(1, HexFormat.of().parseHex(hash));
                try (ResultSet found = q.executeQuery()) {
                    return found.next();
                }
            } catch (SQLException | IllegalArgumentException e) {
                return false;
            }
        }
    }

    /** Torrents whose name holds every word come first, then those where a file name supplies one. The last letters typed may be the start of a word. */
    public List<Hit> search(String query, int limit) {
        String words = match(query);
        if (words.isEmpty() || limit <= 0) return List.of();
        Map<String, Hit> found = new LinkedHashMap<>();
        synchronized (reading) {
            try {
                for (Hit hit : ask("{name} : (" + words + ")", limit, true)) found.put(hit.hash(), hit);
                if (found.size() < limit) for (Hit hit : ask(words, limit, false)) if (found.size() < limit) found.putIfAbsent(hit.hash(), hit);
            } catch (SQLException e) {
                Log.error("The DHT index could not be searched", e);
            }
        }
        return List.copyOf(found.values());
    }

    private List<Hit> ask(String match, int limit, boolean byName) throws SQLException {
        List<Hit> hits = new ArrayList<>();
        // The best are picked inside the search index, so a common word does not look up a row for each of its thousands of torrents.
        try (PreparedStatement q = reading.prepareStatement("SELECT t.infohash, t.name, t.size, t.files, t.first_seen, t.last_seen, t.seen FROM"
                + " (SELECT rowid AS id, rank FROM words WHERE words MATCH ? AND rank MATCH 'bm25(8.0, 1.0)' ORDER BY rank LIMIT ?) best"
                + " JOIN torrents t ON t.rowid = best.id ORDER BY best.rank, t.seen DESC")) {
            q.setString(1, match);
            q.setInt(2, limit);
            try (ResultSet row = q.executeQuery()) {
                while (row.next()) {
                    hits.add(new Hit(HexFormat.of().formatHex(row.getBytes(1)), row.getString(2), row.getLong(3), row.getInt(4),
                            row.getLong(5), row.getLong(6), row.getInt(7), byName));
                }
            }
        }
        return hits;
    }

    /** What was typed, as the index wants it asked: every word must be there, and one of three letters or more may be the start of a longer one. */
    static String match(String query) {
        String plain = Normalizer.normalize(query, Normalizer.Form.NFD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
        if (plain.isEmpty()) return "";
        StringBuilder match = new StringBuilder();
        for (String word : plain.split(" ")) match.append(match.isEmpty() ? "" : " ").append('"').append(word).append('"').append(word.length() >= 3 ? "*" : "");
        return match.toString();
    }

    // ---- The writer ----

    private void write() {
        List<Work> batch = new ArrayList<>();
        while (true) {
            batch.clear();
            try {
                Work first = merging ? waiting.poll(50, TimeUnit.MILLISECONDS) : waiting.take();
                if (first != null) {
                    batch.add(first);
                    waiting.drainTo(batch, BATCH - 1);
                }
            } catch (InterruptedException e) {
                return;
            }
            boolean stop = false;
            try {
                for (Work work : batch) {
                    switch (work) {
                        case Add add -> add(add);
                        case Seen again -> seen(again.hash(), again.at());
                        case Clear _ -> empty();
                        case Sync _ -> { }
                        case Stop _ -> stop = true;
                    }
                }
                writing.commit();
                if (!batch.isEmpty()) publish();
                if (!stop) makeRoom();
            } catch (SQLException | RuntimeException e) {
                Log.error("The DHT index could not be written", e);
                rollback();
            }
            if (stop) return;
            for (Work work : batch) if (work instanceof Sync(CompletableFuture<Void> done)) settle(done);
        }
    }

    /** A caller of {@link #flush} also waits for room being made, so what it reads next is final. */
    private void settle(CompletableFuture<Void> done) {
        try {
            while (merging) makeRoom();
        } catch (SQLException e) {
            Log.error("The DHT index could not make room", e);
            merging = false;
        }
        done.complete(null);
    }

    private void add(Add add) throws SQLException {
        Torrent t = add.torrent();
        if (seen(t.hash(), add.at())) return;
        long row;
        try (PreparedStatement insert = writing.prepareStatement("INSERT INTO torrents (infohash, name, size, files, first_seen, last_seen, seen) VALUES (?, ?, ?, ?, ?, ?, 1)",
                Statement.RETURN_GENERATED_KEYS)) {
            insert.setBytes(1, HexFormat.of().parseHex(t.hash()));
            insert.setString(2, clip(t.name().strip(), NAME_CHARS));
            insert.setLong(3, Math.max(0, t.size()));
            insert.setInt(4, t.files().size());
            insert.setLong(5, add.at());
            insert.setLong(6, add.at());
            insert.executeUpdate();
            try (ResultSet key = insert.getGeneratedKeys()) {
                key.next();
                row = key.getLong(1);
            }
        }
        try (PreparedStatement insert = writing.prepareStatement("INSERT INTO words (rowid, name, files) VALUES (?, ?, ?)")) {
            insert.setLong(1, row);
            insert.setString(2, clip(t.name().strip(), NAME_CHARS));
            insert.setString(3, fileWords(t));
            insert.executeUpdate();
        }
        torrents++;
        files += t.files().size();
    }

    private boolean seen(String hash, long at) throws SQLException {
        try (PreparedStatement update = writing.prepareStatement("UPDATE torrents SET last_seen = ?, seen = seen + 1 WHERE infohash = ?")) {
            update.setLong(1, at);
            update.setBytes(2, HexFormat.of().parseHex(hash));
            return update.executeUpdate() > 0;
        }
    }

    /** Every folder and file name once: a season of episodes repeats its folder in each path, and so would the index. */
    private static String fileWords(Torrent t) {
        Set<String> parts = new LinkedHashSet<>();
        int length = 0;
        for (String path : t.files()) {
            for (String part : path.split("[\\\\/]+")) {
                if (part.isBlank() || part.equals(t.name()) || !parts.add(part)) continue;
                length += part.length() + 1;
            }
            if (length > FILE_CHARS) break;
        }
        return clip(String.join("\n", parts), FILE_CHARS);
    }

    private static String clip(String text, int most) { return text.length() <= most ? text : text.substring(0, most); }

    private void empty() throws SQLException {
        try (Statement s = writing.createStatement()) {
            s.execute("DELETE FROM torrents");
            s.execute("DELETE FROM words");
            s.execute("INSERT INTO words (words) VALUES ('optimize')");
        }
        writing.commit();
        shrink();
        merging = false;
        recount();
    }

    /**
     * Deleting rows frees nothing at once: the search index only hands back room as it tidies itself up. So this takes
     * out a share of the torrents in one go, then lets the tidying run in small steps between batches, and looks again
     * once that is done.
     */
    private void makeRoom() throws SQLException {
        if (merging) {
            long before = changes();
            try (Statement s = writing.createStatement()) {
                s.execute("INSERT INTO words (words, rank) VALUES ('merge', " + MERGE_PAGES + ")");
            }
            writing.commit();
            if (changes() - before >= 2) return;
            merging = false;
            shrink();
            recount();
        }
        long used = stats.bytes(), cap = capBytes;
        if (used <= cap || torrents == 0) return;
        long go = Math.max(1, Math.round(torrents * Math.max(0.05, 1 - ROOM_AFTER * cap / used)));
        try (Statement s = writing.createStatement()) {
            s.execute("CREATE TEMP TABLE IF NOT EXISTS going (id INTEGER PRIMARY KEY)");
            s.execute("DELETE FROM going");
            s.execute("INSERT INTO going SELECT rowid FROM torrents ORDER BY seen, last_seen, rowid LIMIT " + go);
            s.execute("DELETE FROM words WHERE rowid IN (SELECT id FROM going)");
            s.execute("DELETE FROM torrents WHERE rowid IN (SELECT id FROM going)");
            s.execute("DELETE FROM going");
            s.execute("INSERT INTO words (words, rank) VALUES ('merge', -" + MERGE_PAGES + ")");
        }
        writing.commit();
        merging = true;
        recount();
    }

    private long changes() throws SQLException { return number(writing, "SELECT total_changes()"); }

    /** Gives the room of deleted rows back to the drive. */
    private void shrink() throws SQLException {
        writing.setAutoCommit(true);
        try (Statement s = writing.createStatement()) {
            s.execute("PRAGMA incremental_vacuum");
            s.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        } finally {
            writing.setAutoCommit(false);
        }
    }

    /** Counts from the table itself. Between these, {@link #add} keeps count, because counting a million rows after every batch would not do. */
    private void recount() throws SQLException {
        try (Statement s = writing.createStatement(); ResultSet row = s.executeQuery("SELECT COUNT(*), COALESCE(SUM(files), 0) FROM torrents")) {
            row.next();
            torrents = row.getLong(1);
            files = row.getLong(2);
        }
        publish();
    }

    private void publish() throws SQLException {
        long pages = number(writing, "PRAGMA page_count") - number(writing, "PRAGMA freelist_count");
        // An empty file still holds its tables, which is not what anyone means by the room the index takes.
        stats = new Stats(torrents, files, torrents == 0 ? 0 : pages * number(writing, "PRAGMA page_size"));
        writing.commit();
    }

    private static long number(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet row = s.executeQuery(sql)) {
            return row.next() ? row.getLong(1) : 0;
        }
    }

    private void rollback() {
        try {
            writing.rollback();
            recount();
        } catch (SQLException e) {
            Log.error("The DHT index could not undo a failed write", e);
        }
    }
}
