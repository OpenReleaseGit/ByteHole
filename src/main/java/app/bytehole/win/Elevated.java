package app.bytehole.win;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;

/** Runs one of the app's own PowerShell scripts as administrator, after the usual Windows prompt. */
final class Elevated {
    /** The administrator prompt was declined, or the script never started. */
    static final int DECLINED = 5;
    static final int TIMED_OUT = -1;

    private Elevated() {}

    /** Returns the script's exit code. */
    static int run(String resource, Path folder, String arguments) throws IOException, InterruptedException {
        Path script = folder.resolve(resource);
        try (InputStream in = Elevated.class.getResourceAsStream("/" + resource)) {
            if (in == null) throw new IOException(resource + " is missing");
            Files.copy(in, script, StandardCopyOption.REPLACE_EXISTING);
        }
        Process process = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", command(script, arguments))
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (process.waitFor(3, TimeUnit.MINUTES)) return process.exitValue();
        process.destroy();
        return TIMED_OUT;
    }

    /** Asks for elevation, waits, and passes the script's exit code through. */
    static String command(Path script, String arguments) {
        String all = "-NoProfile -ExecutionPolicy Bypass -File \"" + script + "\" " + arguments;
        return "try { $p = Start-Process powershell.exe -Verb RunAs -WindowStyle Hidden -Wait -PassThru -ArgumentList '"
                + all.replace("'", "''") + "'; exit $p.ExitCode } catch { exit " + DECLINED + " }";
    }
}
