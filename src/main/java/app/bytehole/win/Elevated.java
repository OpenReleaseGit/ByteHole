package app.bytehole.win;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;

/**
 * Runs one of the app's own PowerShell scripts, or a few plain Windows commands, as administrator, after the usual
 * Windows prompt.
 *
 * <p>Nothing here puts a double quote on the command line that Java starts: Java hands such quotes to Windows as they
 * are, Windows then takes them for its own, and a path with a space in it, such as anything under Program Files,
 * falls apart into two arguments. Paths are written as PowerShell's own single-quoted text instead, and the quotes
 * the administrator's command line needs are put together inside PowerShell.
 */
final class Elevated {
    /** The administrator prompt was declined, or Windows could not start anything as administrator. */
    static final int DECLINED = 5;
    static final int TIMED_OUT = -1;
    private static final int LONGEST_OUTPUT = 4000;

    /** The exit code, and whatever was printed on the way: the place to look when a script never got going. */
    record Outcome(int code, String said) {}

    private Elevated() {}

    /** Runs a script that keeps its own account of what happened, and returns its exit code. */
    static int run(String resource, Path folder, String... arguments) throws IOException, InterruptedException {
        return run(resource, folder, folder.resolve(resource.replaceFirst("\\.ps1$", "") + "-output.log"), arguments).code();
    }

    /** Runs a script and keeps what it printed in {@code output}. Each argument is a PowerShell word: a switch, or {@link #quoted} text. */
    static Outcome run(String resource, Path folder, Path output, String... arguments) throws IOException, InterruptedException {
        Path script = folder.resolve(resource);
        try (InputStream in = Elevated.class.getResourceAsStream("/" + resource)) {
            if (in == null) throw new IOException(resource + " is missing");
            Files.copy(in, script, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.deleteIfExists(output);
        int code = start(asAdministrator("powershell.exe", "-NoProfile -ExecutionPolicy Bypass -Command \"" + script(script, output, arguments) + "\""));
        return new Outcome(code, read(output));
    }

    /** Runs plain Windows commands, joined the way cmd.exe wants them, without any script file. */
    static Outcome runCommands(String commands, Path output) throws IOException, InterruptedException {
        Files.deleteIfExists(output);
        int code = start(asAdministrator("cmd.exe", "/d /s /c \"" + commands + "\""));
        return new Outcome(code, read(output));
    }

    private static int start(String command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", command)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (process.waitFor(3, TimeUnit.MINUTES)) return process.exitValue();
        process.destroy();
        return TIMED_OUT;
    }

    /** Text as PowerShell reads it literally, whatever is in it. */
    static String quoted(Object value) { return "'" + value.toString().replace("'", "''") + "'"; }

    /**
     * What the administrator's PowerShell is told to do: run the script, send everything it prints to a file, and
     * pass its exit code on. The code starts out as a failure, so that a script Windows refuses to load counts as one,
     * and the reason Windows gives for that lands in the same file.
     */
    static String script(Path script, Path output, String... arguments) {
        return "$global:LASTEXITCODE = 1; try { & " + quoted(script) + (arguments.length == 0 ? "" : " " + String.join(" ", arguments))
                + " *> " + quoted(output) + " } catch { [string]$_ >> " + quoted(output) + " }; exit $LASTEXITCODE";
    }

    /**
     * Asks for elevation, waits, and passes the exit code through. {@code arguments} is the program's command line as
     * Windows should see it, double quotes included; here they are spelled as {@code $q}, so that none reaches Java's
     * own command line.
     */
    static String asAdministrator(String program, String arguments) {
        String spelled = "'" + arguments.replace("'", "''").replace("\"", "' + $q + '") + "'";
        return "try { $q = [string][char]34; $p = Start-Process " + program + " -Verb RunAs -WindowStyle Hidden -Wait -PassThru -ArgumentList ("
                + spelled + "); exit $p.ExitCode } catch { exit " + DECLINED + " }";
    }

    /** What was printed, as short plain text. Windows PowerShell writes such files as UTF-16. */
    static String read(Path output) {
        try {
            if (!Files.exists(output)) return "";
            byte[] bytes = Files.readAllBytes(output);
            boolean wide = bytes.length >= 2 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xfe;
            String text = new String(bytes, wide ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_8).replace("\uFEFF", "").strip();
            return text.length() > LONGEST_OUTPUT ? text.substring(0, LONGEST_OUTPUT) : text;
        } catch (IOException e) {
            return "";
        }
    }
}
