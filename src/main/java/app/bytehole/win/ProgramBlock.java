package app.bytehole.win;

import app.bytehole.core.Log;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Stops programs from being run inside a folder. Windows gets a rule on the folder that denies everyone the right to
 * execute the files in it, now and later; reading, copying and writing are untouched. The rule stays while the app is
 * closed. The folders that have it are listed in a file, so it can be taken off again.
 */
public final class ProgramBlock {
    /** Everyone, by number, because the name differs between display languages. */
    private static final String EVERYONE = "*S-1-1-0";

    /** Runs a command and returns its exit code. */
    public interface Runner { int run(List<String> command) throws IOException, InterruptedException; }

    private final Path list;
    private final Runner runner;

    public ProgramBlock(Path dataDir) { this(dataDir, ProgramBlock::run); }

    ProgramBlock(Path dataDir, Runner runner) {
        this.list = dataDir.resolve("blocked-folders.txt");
        this.runner = runner;
    }

    /** Puts the rule on a folder and everything in it. Doing it again covers files that were moved in since. */
    public synchronized boolean block(Path folder) throws IOException, InterruptedException {
        // For files only: denying it on folders would stop people from opening them.
        if (runner.run(List.of("icacls.exe", folder.toString(), "/deny", EVERYONE + ":(OI)(IO)(X)", "/q")) != 0) return false;
        Set<String> folders = blocked();
        if (folders.add(folder.toString())) Files.write(list, folders);
        return true;
    }

    /** Takes the rule off every folder that has it. Returns whether all of them are free of it. */
    public synchronized boolean unblockAll() throws IOException, InterruptedException {
        Set<String> left = new LinkedHashSet<>();
        for (String folder : blocked()) {
            if (Files.exists(Path.of(folder)) && runner.run(List.of("icacls.exe", folder, "/remove:d", EVERYONE, "/q")) != 0) left.add(folder);
        }
        if (left.isEmpty()) Files.deleteIfExists(list);
        else Files.write(list, left);
        return left.isEmpty();
    }

    public synchronized Set<String> blocked() throws IOException {
        return Files.exists(list) ? new LinkedHashSet<>(Files.readAllLines(list)) : new LinkedHashSet<>();
    }

    static int run(List<String> command) throws IOException, InterruptedException {
        if (!Windows.PRESENT) return 0;
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!process.waitFor(10, TimeUnit.MINUTES)) {
            process.destroy();
            return -1;
        }
        Log.info(Path.of(command.getFirst()).getFileName() + " exit code " + process.exitValue());
        return process.exitValue();
    }
}
