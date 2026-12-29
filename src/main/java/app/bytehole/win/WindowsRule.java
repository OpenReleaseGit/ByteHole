package app.bytehole.win;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Consumer;

/** A PC-wide Windows security setting for the ByteHole folder, set and undone by security.ps1 after an administrator prompt. */
public final class WindowsRule {
    public enum Kind {
        SCRIPTS("scripts", "Scripts and installers can no longer run from %s.", "Scripts and installers can run from the ByteHole folder again."),
        UNSCANNED("unscanned", "Defender no longer checks %s. Be careful with what you open there.", "Defender checks the ByteHole folder again.");

        final String name, on, off;

        Kind(String name, String on, String off) {
            this.name = name;
            this.on = on;
            this.off = off;
        }
    }

    private final Kind kind;
    private final Path dataDir, saved;
    private volatile boolean busy;

    public WindowsRule(Kind kind, Path dataDir) {
        this.kind = kind;
        this.dataDir = dataDir;
        this.saved = dataDir.resolve("security-" + kind.name + ".json");
    }

    /** The folder the rule is in place for, or null when it is off. The script keeps this file exactly while the rule exists. */
    public String folder() {
        if (!Files.exists(saved)) return null;
        try {
            String text = Files.readString(saved);
            Object folder = Json.parse(text.startsWith("\uFEFF") ? text.substring(1) : text) instanceof Map<?, ?> map ? map.get("folder") : null;
            return folder instanceof String s ? s : "";
        } catch (IOException | IllegalArgumentException e) {
            return "";
        }
    }

    public boolean isBusy() { return busy; }

    /** Runs in the background and reports the outcome as a sentence for the user. */
    public void run(boolean apply, Path folder, Consumer<String> report) {
        if (busy) return;
        if (!Windows.PRESENT) {
            report.accept("This protection is only available on Windows.");
            return;
        }
        busy = true;
        Thread.ofVirtual().start(() -> {
            try {
                report.accept(execute(apply, folder));
            } catch (IOException e) {
                Log.error("Security rule failed", e);
                report.accept("Nothing changed: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                busy = false;
            }
        });
    }

    private String execute(boolean apply, Path folder) throws IOException, InterruptedException {
        // Windows reads these characters as patterns or variables, which could widen the rule to other folders.
        if (apply && !folder.toString().matches("[A-Za-z]:\\\\[^%*?\\[\\]]+")) return "This only works for a normal folder on a drive of this PC.";
        int code = Elevated.run("security.ps1", dataDir, "-Mode", apply ? "apply" : "restore", "-Rule", kind.name,
                "-State", Elevated.quoted(saved), "-Folder", Elevated.quoted(folder));
        Log.info("Security rule " + kind.name + (apply ? " apply" : " restore") + " exit code " + code);
        return switch (code) {
            case 0 -> Files.exists(saved) != apply ? "Windows did not run the security script, so nothing changed."
                    : apply ? kind.on.formatted(folder) : kind.off;
            case 2 -> "Nothing changed: this edition of Windows does not offer it.";
            case 3 -> "Nothing changed: this PC already has its own rules for this, and ByteHole leaves those alone.";
            case 4 -> "Nothing changed: the rule did not pass its safety test.";
            case Elevated.DECLINED -> "Nothing changed: the administrator prompt was declined.";
            case Elevated.TIMED_OUT -> "Windows did not answer the administrator prompt in time.";
            default -> "Windows refused the change. Details are in " + saved.getFileName() + ".log.";
        };
    }
}
