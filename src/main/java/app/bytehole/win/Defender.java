package app.bytehole.win;

import app.bytehole.core.Log;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Has Microsoft Defender scan a finished download. */
public final class Defender {
    private Defender() {}

    /** Blocks until the scan ends. Returns the outcome as a sentence for the user. */
    public static String scan(Path target, String name) throws InterruptedException {
        String programs = System.getenv("ProgramFiles");
        Path tool = programs == null ? null : Path.of(programs, "Windows Defender", "MpCmdRun.exe");
        if (tool == null || !Files.exists(tool)) return name + " was not scanned: Microsoft Defender is not on this PC.";
        try {
            Process process = new ProcessBuilder(tool.toString(), "-Scan", "-ScanType", "3", "-File", target.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor(2, TimeUnit.HOURS)) {
                process.destroyForcibly();
                return name + " took too long to scan.";
            }
            Log.info("Defender scan exit code " + process.exitValue());
            return switch (process.exitValue()) {
                case 0 -> "Defender found nothing wrong in " + name + ".";
                case 2 -> "Defender found a threat in " + name + ". Open Windows Security to deal with it.";
                default -> name + " could not be scanned. Another antivirus may be in charge.";
            };
        } catch (IOException e) {
            Log.error("Defender scan failed", e);
            return name + " could not be scanned.";
        }
    }
}
