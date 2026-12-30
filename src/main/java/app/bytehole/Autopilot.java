package app.bytehole;

import app.bytehole.core.Config;
import app.bytehole.core.Home;
import app.bytehole.core.Log;
import app.bytehole.core.Settings;
import app.bytehole.engine.Downloads;
import app.bytehole.engine.TorrentView;
import app.bytehole.engine.TorrentView.Phase;
import app.bytehole.net.Feeds;
import app.bytehole.net.Web;
import app.bytehole.win.Defender;
import app.bytehole.win.Shutdown;
import app.bytehole.win.Windows;
import java.awt.Toolkit;
import java.awt.datatransfer.DataFlavor;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;

/** The things ByteHole does by itself: watched folder, copied links, feeds, and what follows a finished download. */
public final class Autopilot implements AutoCloseable {
    private static final int FOLDER_EVERY = 10, CLIPBOARD_EVERY = 2;      // in ticks of half a second
    /** Time for Windows to move a sorted download into place before it is scanned. */
    private static final long SETTLE_MILLIS = 10_000;
    private static final Set<Phase> UNFINISHED = Set.of(Phase.CHECKING, Phase.REBUILDING, Phase.METADATA, Phase.DOWNLOADING, Phase.QUEUED);

    private final Config config;
    private final Downloads downloads;
    private final Feeds feeds;
    private final Shutdown shutdown = new Shutdown();
    private final Security security;
    private final Queue<String> notices = new ConcurrentLinkedQueue<>();
    private final Queue<String> alerts = new ConcurrentLinkedQueue<>();
    private final Map<Path, Long> sizes = new HashMap<>();
    private final ExecutorService scans = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
    private long ticks;
    private int clipboard = Windows.clipboardVersion();
    private boolean somethingFinished;
    private volatile BiConsumer<String, String> threat = (id, text) -> { };

    Autopilot(Home home, Config config, Downloads downloads) {
        this.config = config;
        this.downloads = downloads;
        this.security = new Security(home.data(), config, downloads, this::say, alerts::add);
        this.feeds = new Feeds(config, home.data(), item -> {
            bring(item.link(), item.title(), false);
            say("From your feed: " + item.title());
        });
    }

    public Security security() { return security; }

    public Feeds feeds() { return feeds; }

    public Shutdown shutdown() { return shutdown; }

    /** Called with a torrent's id and Defender's words when a scan finds a threat. */
    void onThreat(BiConsumer<String, String> listener) { threat = listener; }

    /** Shows a message in the window. */
    public void say(String notice) { notices.add(notice); }

    public String pollNotice() { return notices.poll(); }

    /** The next message for a Windows notification, which also shows while the window is closed, or null. */
    public String pollAlert() { return alerts.poll(); }

    /** Fetches a torrent from a magnet link or the address of a torrent file, in the background. */
    public void bring(String link, String name, boolean ask) {
        if (link.regionMatches(true, 0, "magnet:", 0, 7)) downloads.addMagnet(link, ask);
        else bring(() -> Web.get(link), name, ask);
    }

    /** Where a torrent comes from when an address alone is not enough, such as a site that needs a session. */
    public interface Supply { Web.Reply fetch() throws IOException, InterruptedException; }

    public void bring(Supply supply, String name, boolean ask) {
        Thread.ofVirtual().name("bring").start(() -> {
            try {
                Web.Reply reply = supply.fetch();
                if (reply.magnet() != null) downloads.addMagnet(reply.magnet(), ask);
                else downloads.addBytes(reply.body(), name, ask);
            } catch (IOException e) {
                Log.info("Could not fetch a torrent file: " + e);
                say(name + " could not be fetched: " + e.getMessage() + ".");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** Shows it as a Windows notification, and says it when the voice is on. */
    public void alert(String text) { alerts.add(text); }

    /** Called every half second. */
    void tick() {
        ticks++;
        if (ticks % FOLDER_EVERY == 0 && Settings.on(config, "watchFolder")) checkFolder();
        if (ticks % CLIPBOARD_EVERY == 0) checkClipboard();
        for (Downloads.Finished f; (f = downloads.pollFinished()) != null; ) {
            somethingFinished = true;
            if (Settings.on(config, "notifyDone")) alerts.add(f.name() + " has finished downloading.");
            if (Settings.on(config, "defenderScan")) scan(f);
        }
        security.tick();
        whenDone();
        shutdown.tick(System.currentTimeMillis());
    }

    private void whenDone() {
        if (!somethingFinished || downloads.view().torrents().stream().anyMatch(t -> UNFINISHED.contains(t.phase()))) return;
        somethingFinished = false;
        String action = Settings.get(config, "whenDone");
        if (action.equals("nothing")) return;
        // Only this once: nobody wants the PC to switch itself off again next week.
        Settings.set(config, "whenDone", "nothing");
        shutdown.begin(action, System.currentTimeMillis());
        alerts.add("Downloads are done. The PC will " + (action.equals("sleep") ? "go to sleep" : "shut down") + " in a minute. Open ByteHole to stop it.");
    }

    private void checkFolder() {
        String folder = Settings.get(config, "watchDir");
        if (folder.isBlank()) return;
        try (DirectoryStream<Path> found = Files.newDirectoryStream(Path.of(folder), "*.torrent")) {
            Map<Path, Long> now = new HashMap<>();
            for (Path file : found) {
                long size = Files.size(file);
                now.put(file, size);
                // Still being written until its size holds from one look to the next.
                if (size == 0 || !Long.valueOf(size).equals(sizes.get(file))) continue;
                downloads.addBytes(Files.readAllBytes(file), file.getFileName().toString(), false);
                Files.move(file, file.resolveSibling(file.getFileName() + ".added"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                now.remove(file);
            }
            sizes.clear();
            sizes.putAll(now);
        } catch (IOException | RuntimeException e) {
            if (ticks % (FOLDER_EVERY * 60) == 0) Log.info("Watched folder: " + e);
        }
    }

    private void checkClipboard() {
        int version = Windows.clipboardVersion();
        if (version == clipboard) return;
        clipboard = version;
        if (!Settings.on(config, "clipboard")) return;
        try {
            var board = Toolkit.getDefaultToolkit().getSystemClipboard();
            if (!board.isDataFlavorAvailable(DataFlavor.stringFlavor)) return;
            String text = ((String) board.getData(DataFlavor.stringFlavor)).strip();
            if (text.regionMatches(true, 0, "magnet:?", 0, 8) && text.length() < 20_000 && text.lines().count() == 1) {
                downloads.addMagnet(text, true);
                alerts.add("Caught the magnet link you copied.");
            }
        } catch (Exception | LinkageError e) {
            clipboard = version - 1;        // another program holds the clipboard; look again next time
        }
    }

    private void scan(Downloads.Finished done) {
        scans.execute(() -> {
            try {
                Thread.sleep(SETTLE_MILLIS);
                TorrentView t = downloads.view().torrents().stream().filter(x -> x.id().equals(done.id())).findFirst().orElse(null);
                if (t == null) return;
                String result = Defender.scan(Path.of(t.saveDir(), t.name()), t.name());
                say(result);
                if (result.contains("threat")) {
                    alerts.add(result);
                    threat.accept(done.id(), result);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    @Override
    public void close() {
        security.close();
        scans.shutdownNow();
    }
}
