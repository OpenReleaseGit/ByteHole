package app.bytehole.win;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Applies or undoes the system-wide Windows tuning in overdrive.ps1, after the usual administrator prompt. */
public final class Overdrive {
    private final Path snapshot;
    private final Path folder;
    private volatile boolean busy;

    public Overdrive(Path dataDir) {
        this.snapshot = dataDir.resolve("windows-before.json");
        this.folder = dataDir;
    }

    /** The saved original values exist exactly while the tuning is in place. */
    public boolean isApplied() { return Files.exists(snapshot); }

    /** Whether the tuning was set up for a copy of ByteHole in another folder, such as the portable version. Its firewall rule names that copy. */
    public boolean isForAnotherCopy() {
        if (!isApplied()) return false;
        try {
            String saved = Files.readString(snapshot).replace("\\\\", "\\").replace("\\u0027", "'").replace("\\u0026", "&");
            return ProcessHandle.current().info().command().map(program -> !saved.contains(program)).orElse(false);
        } catch (IOException e) {
            return false;
        }
    }

    public boolean isBusy() { return busy; }

    /** Runs in the background and reports the outcome as a sentence for the user. */
    public void run(boolean apply, boolean skipScan, Consumer<String> report) {
        if (busy) return;
        if (!Windows.PRESENT) {
            report.accept("System tuning is only available on Windows.");
            return;
        }
        busy = true;
        Thread.ofVirtual().start(() -> {
            try {
                report.accept(execute(apply ? "apply" : "restore", skipScan));
            } catch (IOException e) {
                Log.error("Overdrive failed", e);
                report.accept("Windows settings were not changed: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                busy = false;
            }
        });
    }

    private String execute(String mode, boolean skipScan) throws IOException, InterruptedException {
        String program = ProcessHandle.current().info().command().orElseThrow(() -> new IOException("cannot find own program path"));
        long start = System.currentTimeMillis();
        int code = Elevated.run("overdrive.ps1", folder, "-Mode " + mode + " -Snapshot \"" + snapshot + "\" -Program \"" + program + "\""
                + (skipScan ? " -SkipScan" : ""));
        if (code == Elevated.TIMED_OUT) return "Windows did not answer the administrator prompt in time.";
        Log.info("Overdrive " + mode + " exit code " + code);
        List<String> failed = failures(mode, start);
        if (failed != null) {
            // The script's own account beats the exit code, which can be 1 when every step worked.
            if (failed.isEmpty() && isApplied() == mode.equals("apply")) code = 0;
            else if (!failed.isEmpty()) return "Windows refused some settings: " + String.join("; ", failed) + ".";
        } else if (code == 1) return "Windows stopped the tuning script before it finished. Try Overdrive again.";
        // Trust the snapshot, not the exit code: security software can swallow the script and still report success.
        if (code == 0 && isApplied() != mode.equals("apply")) return "Windows did not run the tuning script, so nothing changed.";
        return switch (code) {
            case 0 -> mode.equals("apply") ? "Overdrive is on. Windows is tuned for downloads." : "Your original Windows settings are back.";
            case 1 -> mode.equals("apply") ? "Overdrive could not be turned on." : "Overdrive could not be turned off. Try again.";
            default -> "Nothing changed: the administrator prompt was declined.";
        };
    }

    /** The steps that failed in the run that began at {@code start}, or null when it left no account of itself. */
    private List<String> failures(String mode, long start) {
        Path log = snapshot.resolveSibling(snapshot.getFileName() + ".log");
        try {
            if (!Files.exists(log) || Files.getLastModifiedTime(log).toMillis() < start - 2000) return null;
            if (!(Json.parse(Files.readString(log).replace("\uFEFF", "")) instanceof Map<?, ?> said) || !mode.equals(said.get("mode"))) return null;
            return said.get("failed") instanceof List<?> steps ? steps.stream().map(String::valueOf).toList() : List.of();
        } catch (IOException | IllegalArgumentException e) {
            Log.info("The Overdrive log is unreadable: " + e);
            return null;
        }
    }
}
