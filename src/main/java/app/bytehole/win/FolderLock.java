package app.bytehole.win;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Lets only ByteHole change what is in a folder. The guard, a Windows service, starts ByteHole a step more trusted than
 * ordinary programs, and the folder is marked so that Windows turns away changes from below that step. Everyone can
 * still read and copy. The mark stays while the app is closed, so the folders that have it are listed in a file.
 */
public final class FolderLock {
    /** Whether the guard started this copy of ByteHole. Without that it can't change a locked folder either. */
    public static final boolean GUARDED = Boolean.getBoolean("bytehole.guarded");

    private final Path list;
    private final String launcher;
    private final ProgramBlock.Runner runner;

    public FolderLock(Path dataDir) { this(dataDir, Path.of(System.getProperty("bytehole.program", ""), "ByteHole.exe").toString(), ProgramBlock::run); }

    FolderLock(Path dataDir, String launcher, ProgramBlock.Runner runner) {
        this.list = dataDir.resolve("locked-folders.txt");
        this.launcher = launcher;
        this.runner = runner;
    }

    /** Locks a folder and everything in it. Doing it again covers files that were moved in since. */
    public synchronized boolean lock(Path folder) throws IOException, InterruptedException {
        Set<String> folders = locked();
        if (folders.add(folder.toString())) Files.write(list, folders);     // first, so a lock is never left without a note of it
        return runner.run(List.of(launcher, "--lock", folder.toString())) == 0;
    }

    /** Unlocks every folder that is not to be kept. Returns whether that worked for all of them. */
    public synchronized boolean unlock(Predicate<Path> keep) throws IOException, InterruptedException {
        Set<String> left = new LinkedHashSet<>();
        boolean all = true;
        for (String folder : locked()) {
            Path path = Path.of(folder);
            if (keep.test(path)) left.add(folder);
            else if (Files.exists(path) && runner.run(List.of(launcher, "--unlock", folder)) != 0) {
                left.add(folder);
                all = false;
            }
        }
        if (left.isEmpty()) Files.deleteIfExists(list);
        else Files.write(list, left);
        return all;
    }

    public synchronized Set<String> locked() throws IOException {
        return Files.exists(list) ? new LinkedHashSet<>(Files.readAllLines(list)) : new LinkedHashSet<>();
    }
}
