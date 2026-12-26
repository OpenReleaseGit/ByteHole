package app.greedy;

import app.greedy.core.Config;
import app.greedy.core.Home;
import app.greedy.core.Log;
import app.greedy.engine.TorrentEngine;
import app.greedy.ui.App;
import app.greedy.win.Windows;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.lwjgl.util.tinyfd.TinyFileDialogs;

public final class Main {
    private Main() {}

    public static void main(String[] args) {
        try {
            Home home = Home.locate();
            Log.open(home.log());
            try (FileChannel channel = FileChannel.open(home.data().resolve("running.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock lock = channel.tryLock()) {
                if (lock == null) handOver(home, args);
                else run(home, args);
            }
        } catch (Throwable e) {
            Log.error("Fatal", e);
            // tinyfd rejects quotes, which exception messages often contain.
            String reason = String.valueOf(e.getMessage()).replaceAll("[\"'`$\\\\]", " ");
            TinyFileDialogs.tinyfd_messageBox("Greedy Torrent", "Greedy Torrent could not start.\n" + reason, "ok", "error", 1);
            System.exit(1);
        }
        System.exit(0);
    }

    private static void run(Home home, String[] args) {
        Windows.raisePriority();
        Config config = new Config(home.config());
        try (TorrentEngine engine = new TorrentEngine(home, config);
             App app = new App(engine, config, home, true)) {
            for (String arg : args) app.add(arg);
            app.run();
        }
    }

    /** Two engines must not share one data folder, so a second launch passes its torrents to the first and leaves. */
    private static void handOver(Home home, String[] args) throws IOException {
        List<String> items = List.of(args).stream()
                .map(a -> a.startsWith("magnet:") ? a : Path.of(a).toAbsolutePath().toString()).toList();
        Path draft = Files.createTempFile(home.inbox(), "launch", ".tmp");
        Files.write(draft, items);
        Files.move(draft, draft.resolveSibling(draft.getFileName() + ".open"));
    }
}
