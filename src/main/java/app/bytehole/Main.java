package app.bytehole;

import app.bytehole.ai.Fault;
import app.bytehole.core.Config;
import app.bytehole.core.Home;
import app.bytehole.core.Log;
import app.bytehole.dht.Indexer;
import app.bytehole.engine.Downloads;
import app.bytehole.engine.TorrentEngine;
import app.bytehole.web.Server;
import app.bytehole.win.Windows;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;

/**
 * The download service behind the ByteHole window. The launcher starts it, reads the address of the interface from
 * its first line of output, and closes its input when the window closes; that is the signal to save and leave.
 */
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
            System.out.println("BYTEHOLE_ERROR " + String.valueOf(e.getMessage()).replaceAll("\\s+", " "));
            System.exit(1);
        }
        System.exit(0);
    }

    private static void run(Home home, String[] args) throws IOException {
        Windows.raisePriority();
        Config config = new Config(home.config());
        try (TorrentEngine engine = new TorrentEngine(home, config);
             Autopilot autopilot = new Autopilot(home, config, engine);
             Indexer dht = new Indexer(home, config);
             Server server = new Server(engine, config, home, autopilot, dht)) {
            autopilot.onThreat((id, text) -> server.assistant().report(Fault.Kind.THREAT, id, text));
            for (String arg : args) add(arg, engine, autopilot);
            Thread housekeeping = new Thread(() -> keepHouse(home, config, engine, autopilot, server), "housekeeping");
            housekeeping.setDaemon(true);
            housekeeping.start();
            System.out.println("BYTEHOLE_URL " + server.url());
            System.out.flush();
            while (System.in.read() >= 0) { }
        }
    }

    /** Adds a magnet link or the path of a torrent file. */
    private static void add(String item, Downloads downloads, Autopilot autopilot) {
        String text = item.strip();
        if (text.startsWith("--") || text.isEmpty()) return;
        if (text.regionMatches(true, 0, "magnet:", 0, 7)) downloads.addMagnet(text, true);
        else if (text.toLowerCase(Locale.ROOT).endsWith(".torrent")) downloads.addFile(Path.of(text), true);
        else autopilot.say("That is not a torrent file or a magnet link.");
    }

    /** Picks up torrents from later launches, and holds the PC awake while something downloads. */
    private static void keepHouse(Home home, Config config, Downloads downloads, Autopilot autopilot, Server server) {
        boolean awake = false;
        try {
            while (true) {
                // Windows ties the keep-awake request to the thread that made it, so it always comes from this one.
                boolean wanted = config.keepAwake() && downloads.view().isDownloading();
                if (wanted != awake) Windows.keepAwake(awake = wanted);
                try (DirectoryStream<Path> notes = Files.newDirectoryStream(home.inbox(), "*.open")) {
                    for (Path note : notes) {
                        List<String> items = Files.readAllLines(note);
                        Files.delete(note);
                        items.forEach(item -> add(item, downloads, autopilot));
                        server.arrived();
                    }
                } catch (IOException e) {
                    Log.error("Could not read inbox", e);
                }
                autopilot.tick();
                server.assistant().tick();
                server.scout().tick();
                Thread.sleep(500);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Two engines must not share one data folder, so a second launch passes its torrents to the first and leaves. */
    private static void handOver(Home home, String[] args) throws IOException {
        List<String> items = List.of(args).stream().filter(a -> !a.startsWith("--"))
                .map(a -> a.regionMatches(true, 0, "magnet:", 0, 7) ? a : Path.of(a).toAbsolutePath().toString()).toList();
        Path draft = Files.createTempFile(home.inbox(), "launch", ".tmp");
        Files.write(draft, items);
        Files.move(draft, draft.resolveSibling(draft.getFileName() + ".open"));
        System.out.println("BYTEHOLE_HANDED");
    }
}
