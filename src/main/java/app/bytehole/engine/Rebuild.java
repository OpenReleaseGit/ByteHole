package app.bytehole.engine;

import app.bytehole.core.Log;
import app.bytehole.win.Windows;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.CancellationException;

/**
 * Writes files out again from start to end, at their full size. A copy replaces its original, or, when it goes to
 * another folder, leaves the original where it is.
 *
 * <p>Windows keeps a list of where the parts of a file lie on the drive, and that list has a maximum length. A huge
 * download that arrives in random order can fill it, and then every further write fails with error 665. Written in
 * one go the same data needs only a few entries, and with its full size claimed it can never run into the limit again.
 * The original stays untouched until the copy is complete.
 */
final class Rebuild {
    static final int WINDOWS_ERROR = 665;
    static final String SUFFIX = ".rebuilding";
    private static final int BLOCK = 8 << 20;
    private static final int SWAP_TRIES = 40;

    /** One file to write out: {@code to} is the same as {@code from} for a repair in place. */
    record Part(Path from, Path to, long size) {}

    private final List<Part> parts;
    private final long total;
    private volatile long written;
    private volatile boolean changed;
    private boolean cancelled, started;
    private Thread thread;

    /** On the same drive a file only has to change its folder, which takes no time and no room. */
    private final boolean rename;

    Rebuild(List<Part> parts) { this(parts, false); }

    Rebuild(List<Part> parts, boolean rename) {
        this.rename = rename;
        this.parts = List.copyOf(parts);
        this.total = parts.stream().mapToLong(Part::size).sum();
    }

    static Path copyOf(Path file) { return file.resolveSibling(file.getFileName() + SUFFIX); }

    boolean renames() { return rename; }

    double fraction() { return total == 0 ? 0 : (double) written / total; }

    /** The original was written to during the copy, so the result has to be verified. */
    boolean originalChanged() { return changed; }

    synchronized boolean isCancelled() { return cancelled; }

    /** Stops the copy and leaves the original as it is. */
    synchronized void cancel() { cancelled = true; }

    /** Starts once; {@code done} receives null, or what went wrong. It is not called after a cancel. */
    synchronized void start(java.util.function.Consumer<IOException> done) {
        if (started || cancelled) return;
        started = true;
        thread = Thread.ofPlatform().name("rebuild").daemon().start(() -> {
            IOException problem = null;
            try {
                if (rename) renameAll();
                else for (Part part : parts) write(part);
            } catch (CancellationException e) {
                return;
            } catch (IOException e) {
                Log.error("Could not rebuild " + parts, e);
                problem = e;
            } finally {
                parts.forEach(Rebuild::deleteCopy);
            }
            done.accept(problem);
        });
    }

    /** Waits for a cancelled copy to clean up after itself. */
    void join(long millis) throws InterruptedException {
        Thread running;
        synchronized (this) { running = thread; }
        if (running != null) running.join(millis);
    }

    /** Moves every file, or none. */
    private void renameAll() throws IOException {
        java.util.Deque<Part> moved = new java.util.ArrayDeque<>();
        try {
            for (Part part : parts) {
                Files.createDirectories(part.to.toAbsolutePath().getParent());
                swap(part.from, part.to);
                moved.push(part);
            }
        } catch (IOException | CancellationException e) {
            for (Part part : moved) Files.move(part.to, part.from);
            throw e;
        }
    }

    private void write(Part part) throws IOException {
        Path file = part.from, copy = copyOf(part.to);
        Files.createDirectories(copy.toAbsolutePath().getParent());
        var modified = Files.getLastModifiedTime(file);
        Files.write(copy, new byte[0]);
        decompress(copy);
        try (FileChannel in = FileChannel.open(file, StandardOpenOption.READ);
             FileChannel out = FileChannel.open(copy, StandardOpenOption.WRITE)) {
            ByteBuffer block = ByteBuffer.allocateDirect(BLOCK);
            long done = 0;
            while (done < part.size) {
                if (isCancelled()) throw new CancellationException();
                block.clear().limit((int) Math.min(BLOCK, part.size - done));
                while (block.hasRemaining() && in.read(block, done + block.position()) >= 0) { }
                // The part that has not arrived yet is claimed with zeros.
                while (block.hasRemaining()) block.put((byte) 0);
                block.flip();
                long at = done;
                while (block.hasRemaining()) at += out.write(block, at);
                written += at - done;
                done = at;
            }
            out.force(true);
        }
        changed |= !Files.getLastModifiedTime(file).equals(modified);
        swap(copy, part.to);
    }

    private void swap(Path copy, Path target) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                synchronized (this) {
                    if (cancelled) throw new CancellationException();
                    try {
                        Files.move(copy, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException e) {
                        Files.move(copy, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                return;
            } catch (FileSystemException e) {
                // A virus scanner or indexer may be looking at either file for a moment.
                if (attempt == SWAP_TRIES) throw e;
                try {
                    Thread.sleep(500);
                } catch (InterruptedException interrupted) {
                    throw new IOException(interrupted);
                }
            }
        }
    }

    /** NTFS compression cuts a file into small parts, so a copy inside a compressed folder must opt out. */
    private static void decompress(Path target) {
        if (!Windows.PRESENT) return;
        try {
            new ProcessBuilder("compact.exe", "/u", "/q", target.toString()).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (IOException e) {
            Log.error("Could not switch off compression for " + target, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void deleteCopy(Part part) {
        Path copy = copyOf(part.to);
        try {
            Files.deleteIfExists(copy);
        } catch (IOException e) {
            Log.error("Could not delete " + copy, e);
        }
    }
}
