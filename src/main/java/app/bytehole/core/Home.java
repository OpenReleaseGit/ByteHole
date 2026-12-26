package app.bytehole.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Where the portable app keeps its data: next to the exe when that is writable, otherwise in the user profile. */
public final class Home {
    private static final String DATA_DIR = "ByteHoleData", OLD_DATA_DIR = "GreedyTorrentData";

    private final Path data;

    private Home(Path data) {
        this.data = data;
    }

    public static Home locate() throws IOException {
        String exeDir = System.getProperty("bytehole.home");
        if (exeDir != null && !exeDir.isBlank()) {
            Path beside = Path.of(exeDir, DATA_DIR);
            adopt(beside);
            if (isWritable(beside)) return at(beside);
        }
        String local = System.getenv("LOCALAPPDATA");
        Path base = local != null ? Path.of(local) : Path.of(System.getProperty("user.home"), ".local", "share");
        adopt(base.resolve(DATA_DIR));
        return at(base.resolve(DATA_DIR));
    }

    public static Home at(Path data) throws IOException {
        Files.createDirectories(data.resolve("torrents"));
        Files.createDirectories(data.resolve("inbox"));
        return new Home(data.toAbsolutePath());
    }

    /** Downloads started under the app's first name, Greedy Torrent, carry over. */
    private static void adopt(Path dir) {
        Path old = dir.resolveSibling(OLD_DATA_DIR);
        if (Files.exists(dir) || !Files.isDirectory(old)) return;
        try {
            Files.move(old, dir);
            Files.deleteIfExists(dir.resolve("running.lock"));
            Path log = dir.resolve("bytehole.log");
            if (Files.exists(log)) Files.move(log, dir.resolve("bytehole.log"));
        } catch (IOException e) {
            // Still in use or read-only: start fresh and leave the old folder alone.
        }
    }

    private static boolean isWritable(Path dir) {
        try {
            Files.createDirectories(dir);
            Files.delete(Files.createTempFile(dir, "probe", null));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public Path data() { return data; }
    public Path torrents() { return data.resolve("torrents"); }
    public Path inbox() { return data.resolve("inbox"); }
    public Path config() { return data.resolve("settings.properties"); }
    public Path session() { return data.resolve("session.state"); }
    public Path trackers() { return data.resolve("trackers.txt"); }
    public Path log() { return data.resolve("bytehole.log"); }
}
