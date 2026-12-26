package app.bytehole;

import app.bytehole.core.Config;
import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.core.Settings;
import app.bytehole.engine.Downloads;
import app.bytehole.engine.TorrentView;
import app.bytehole.win.DefenderWatch;
import app.bytehole.win.FolderLock;
import app.bytehole.win.InternetMark;
import app.bytehole.win.ProgramBlock;
import app.bytehole.win.WindowsRule;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Looks after what has been downloaded: no program runs in the ByteHole folder, finished files carry the mark that makes
 * Windows warn about them, and the user hears about it when Defender steps in.
 */
public final class Security implements AutoCloseable {
    /** @param gone whether Defender took the file away, rather than only refusing to let it open */
    public record Alert(String torrent, String file, String threat, boolean gone, long at) {}

    private static final int FILES_EVERY = 20, DEFENDER_EVERY = 120;       // in ticks of half a second
    /** Time for a sorted download to be moved into place before its files are marked. */
    private static final long SETTLE_MILLIS = 10_000;
    private static final Duration FIRST_LOOK_BACK = Duration.ofDays(1);

    private final Config config;
    private final Downloads downloads;
    private final Consumer<String> say, alert;
    private final ProgramBlock block;
    private final FolderLock lock;
    private final WindowsRule scripts, unscanned;
    private final Path markedFile, alertsFile, seenFile;
    private final Set<String> marked = new HashSet<>();
    private final Map<String, Long> finishedSince = new HashMap<>();
    private final ExecutorService work = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
    private volatile List<Alert> alerts = List.of();
    private String blockedState = "", lockedState = "";
    private long ticks;
    private boolean logUnreadable;

    Security(Path dataDir, Config config, Downloads downloads, Consumer<String> say, Consumer<String> alert) {
        this.config = config;
        this.downloads = downloads;
        this.say = say;
        this.alert = alert;
        this.block = new ProgramBlock(dataDir);
        this.lock = new FolderLock(dataDir);
        this.scripts = new WindowsRule(WindowsRule.Kind.SCRIPTS, dataDir);
        this.unscanned = new WindowsRule(WindowsRule.Kind.UNSCANNED, dataDir);
        this.markedFile = dataDir.resolve("marked.txt");
        this.alertsFile = dataDir.resolve("defender-alerts.json");
        this.seenFile = dataDir.resolve("defender-seen.txt");
        try {
            if (Files.exists(markedFile)) marked.addAll(Files.readAllLines(markedFile));
            if (Files.exists(alertsFile)) alerts = read(Files.readString(alertsFile));
        } catch (IOException | RuntimeException e) {
            Log.error("Could not read what security remembered", e);
        }
    }

    public WindowsRule rule(WindowsRule.Kind kind) { return kind == WindowsRule.Kind.SCRIPTS ? scripts : unscanned; }

    /** Turns a PC-wide rule on for the current folder, or off. */
    public void turn(WindowsRule.Kind kind, boolean on) { rule(kind).run(on, config.downloadDir(), say); }

    public List<Alert> alerts() { return alerts; }

    public void dismiss(String torrent) { keep(alerts.stream().filter(a -> !a.torrent().equals(torrent)).toList()); }

    /** Called every half second. */
    void tick() {
        ticks++;
        if (ticks % FILES_EVERY == 1) {
            List<TorrentView> torrents = downloads.view().torrents();
            work.execute(() -> {
                blockPrograms(torrents);
                lockFolder(torrents);
                markFinished(torrents, System.currentTimeMillis());
            });
        }
        if (ticks % DEFENDER_EVERY == 2 && Settings.on(config, "defenderAlerts")) work.execute(this::askDefender);
    }

    /** Sets the rule again whenever a download finishes or moves in, because files that are moved do not pick it up by themselves. */
    void blockPrograms(List<TorrentView> torrents) {
        Path folder = config.downloadDir();
        boolean on = Settings.on(config, "programBlock");
        String state = !on ? "off" : folder + " " + finishedIn(folder, torrents);
        if (state.equals(blockedState) || on && !Files.isDirectory(folder)) return;
        try {
            if (on && !block.block(folder)) {
                if (!blockedState.startsWith(folder.toString())) say.accept("Programs could not be blocked in " + folder + ". Its drive may not support it.");
            } else if (!on && !block.unblockAll()) {
                say.accept("The block on programs could not be taken off every folder.");
            }
            blockedState = state;
        } catch (IOException e) {
            Log.error("Could not change the program block", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Keeps other programs from changing the ByteHole folder, and lets go of folders that are no longer in use. */
    void lockFolder(List<TorrentView> torrents) {
        Path folder = config.downloadDir();
        boolean on = Settings.on(config, "folderLock");
        String state = !on ? "off" : folder + " " + finishedIn(folder, torrents);
        if (state.equals(lockedState) || on && !Files.isDirectory(folder)) return;
        boolean first = !lockedState.startsWith(folder.toString());
        lockedState = state;                                        // tried once for each change, not every few seconds
        try {
            if (!FolderLock.GUARDED) {
                if (!lock.locked().isEmpty()) say.accept("ByteHole's helper service did not start, so its locked folder can't be changed. Restart the PC, or run ByteHole Setup again.");
                return;
            }
            if (on && !lock.lock(folder) && first) say.accept("Some files in " + folder + " could not be locked. Its drive may not support it.");
            if (!lock.unlock(old -> on && (old.equals(folder) || torrents.stream().anyMatch(t -> Path.of(t.saveDir()).startsWith(old))))) {
                say.accept("The lock could not be taken off every folder.");
            }
        } catch (IOException e) {
            Log.error("Could not change the folder lock", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Set<String> finishedIn(Path folder, List<TorrentView> torrents) {
        return torrents.stream().filter(t -> isFinished(t) && Path.of(t.saveDir()).startsWith(folder)).map(TorrentView::id).collect(Collectors.toCollection(TreeSet::new));
    }

    void markFinished(List<TorrentView> torrents, long now) {
        if (!Settings.on(config, "internetMark")) return;
        boolean changed = false;
        for (TorrentView t : torrents) {
            if (!isFinished(t) || marked.contains(t.id()) || now - finishedSince.computeIfAbsent(t.id(), id -> now) < SETTLE_MILLIS) continue;
            try {
                InternetMark.put(Path.of(t.saveDir(), t.name()));
            } catch (IOException | RuntimeException e) {
                Log.error("Could not mark a download as from the internet", e);
            }
            changed |= marked.add(t.id());
        }
        // A torrent that was removed may be added again later, with new files.
        changed |= !torrents.isEmpty() && marked.retainAll(torrents.stream().map(TorrentView::id).collect(Collectors.toSet()));
        if (changed) save(markedFile, String.join("\n", marked));
    }

    private static boolean isFinished(TorrentView t) {
        return t.progress() >= 1 && t.wanted() > 0 && switch (t.phase()) {
            case SEEDING, DONE, PAUSED -> true;
            default -> false;
        };
    }

    private void askDefender() {
        try {
            Instant seen = Files.exists(seenFile) ? Instant.parse(Files.readString(seenFile).strip()) : Instant.now().minus(FIRST_LOOK_BACK);
            List<DefenderWatch.Finding> findings = DefenderWatch.since(seen);
            if (findings.isEmpty()) return;
            hear(findings);
            save(seenFile, findings.stream().map(DefenderWatch.Finding::at).max(Instant::compareTo).orElseThrow().toString());
        } catch (IOException | RuntimeException e) {
            if (!logUnreadable) Log.error("Could not ask Defender what it found", e);
            logUnreadable = true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Keeps what concerns a download, lets go of those files so Defender can finish, and tells the user once for each. */
    void hear(List<DefenderWatch.Finding> findings) {
        List<TorrentView> torrents = downloads.view().torrents();
        Map<Path, Alert> found = new HashMap<>();
        for (Alert a : alerts) found.put(Path.of(a.file()), a);
        Set<Path> let = new LinkedHashSet<>();
        List<Alert> fresh = new ArrayList<>();
        for (DefenderWatch.Finding finding : findings) {
            for (Path file : finding.files()) {
                TorrentView owner = torrents.stream().filter(t -> file.startsWith(Path.of(t.saveDir(), t.name()))).findFirst().orElse(null);
                if (owner == null) continue;
                let.add(file);
                Alert next = new Alert(owner.id(), file.toString(), finding.threat(), !Files.exists(file), finding.at().toEpochMilli());
                Alert before = found.put(file, next);
                if (before == null) fresh.add(next);
            }
        }
        if (let.isEmpty()) return;
        downloads.letGo(let);
        keep(List.copyOf(found.values()));
        for (Alert a : fresh) {
            alert.accept("Defender " + (a.gone() ? "removed " : "blocked ") + Path.of(a.file()).getFileName() + ". Open ByteHole to see what you can do.");
        }
    }

    private void keep(List<Alert> now) {
        alerts = now;
        Json j = new Json().array();
        for (Alert a : now) j.object().put("torrent", a.torrent()).put("file", a.file()).put("threat", a.threat()).put("gone", a.gone()).put("at", a.at()).endObject();
        save(alertsFile, j.endArray().toString());
    }

    private static List<Alert> read(String text) {
        return Json.objects(Json.parse(text)).stream().map(o -> new Alert((String) o.get("torrent"), (String) o.get("file"), (String) o.get("threat"),
                (Boolean) o.get("gone"), ((Double) o.get("at")).longValue())).toList();
    }

    private static void save(Path file, String text) {
        try {
            Files.writeString(file, text);
        } catch (IOException e) {
            Log.error("Could not save " + file.getFileName(), e);
        }
    }

    @Override
    public void close() { work.shutdownNow(); }
}
