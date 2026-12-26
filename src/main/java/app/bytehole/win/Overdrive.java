package app.bytehole.win;

import app.bytehole.core.Log;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Applies or undoes the system-wide Windows tuning in overdrive.ps1, after the usual administrator prompt. */
public final class Overdrive {
    private final Path snapshot;
    private final Path script;
    private volatile boolean busy;

    public Overdrive(Path dataDir) {
        this.snapshot = dataDir.resolve("windows-before.json");
        this.script = dataDir.resolve("overdrive.ps1");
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
        try (InputStream in = Overdrive.class.getResourceAsStream("/overdrive.ps1")) {
            if (in == null) throw new IOException("tuning script is missing");
            Files.copy(in, script, StandardCopyOption.REPLACE_EXISTING);
        }
        String program = ProcessHandle.current().info().command().orElseThrow(() -> new IOException("cannot find own program path"));
        Process process = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", launchCommand(mode, script, snapshot, program, skipScan))
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!process.waitFor(3, TimeUnit.MINUTES)) {
            process.destroy();
            return "Windows did not answer the administrator prompt in time.";
        }
        int code = process.exitValue();
        Log.info("Overdrive " + mode + " exit code " + code);
        // Trust the snapshot, not the exit code: security software can swallow the script and still report success.
        if (code == 0 && isApplied() != mode.equals("apply")) return "Windows did not run the tuning script, so nothing changed.";
        return switch (code) {
            case 0 -> mode.equals("apply") ? "Overdrive is on. Windows is tuned for downloads." : "Your original Windows settings are back.";
            case 1 -> "Some Windows settings could not be changed. Details are in windows-before.json.log.";
            default -> "Nothing changed: the administrator prompt was declined.";
        };
    }

    /** Asks for elevation, waits, and passes the script's exit code through; 5 means it never ran. */
    static String launchCommand(String mode, Path script, Path snapshot, String program, boolean skipScan) {
        String arguments = "-NoProfile -ExecutionPolicy Bypass -File \"" + script + "\" -Mode " + mode
                + " -Snapshot \"" + snapshot + "\" -Program \"" + program + "\"" + (skipScan ? " -SkipScan" : "");
        return "try { $p = Start-Process powershell.exe -Verb RunAs -WindowStyle Hidden -Wait -PassThru -ArgumentList '"
                + arguments.replace("'", "''") + "'; exit $p.ExitCode } catch { exit 5 }";
    }
}
