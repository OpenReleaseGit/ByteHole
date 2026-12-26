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
import java.util.concurrent.CancellationException;

/**
 * Writes a file out again from start to end, at its full size, and puts the copy in its place.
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

    private final Path file, copy;
    private final long size;
    private volatile long written;
    private volatile boolean changed;
    private boolean cancelled, started;
    private Thread thread;

    Rebuild(Path file, long size) {
        this.file = file;
        this.copy = copyOf(file);
        this.size = size;
    }

    static Path copyOf(Path file) { return file.resolveSibling(file.getFileName() + SUFFIX); }

    double fraction() { return size == 0 ? 0 : (double) written / size; }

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
                run();
            } catch (CancellationException e) {
                return;
            } catch (IOException e) {
                Log.error("Could not rebuild " + file, e);
                problem = e;
            } finally {
                deleteCopy();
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

    private void run() throws IOException {
        var modified = Files.getLastModifiedTime(file);
        Files.write(copy, new byte[0]);
        decompress(copy);
        try (FileChannel in = FileChannel.open(file, StandardOpenOption.READ);
             FileChannel out = FileChannel.open(copy, StandardOpenOption.WRITE)) {
            ByteBuffer block = ByteBuffer.allocateDirect(BLOCK);
            while (written < size) {
                if (isCancelled()) throw new CancellationException();
                block.clear().limit((int) Math.min(BLOCK, size - written));
                while (block.hasRemaining() && in.read(block, written + block.position()) >= 0) { }
                // The part that has not arrived yet is claimed with zeros.
                while (block.hasRemaining()) block.put((byte) 0);
                block.flip();
                long at = written;
                while (block.hasRemaining()) at += out.write(block, at);
                written = at;
            }
            out.force(true);
        }
        changed = !Files.getLastModifiedTime(file).equals(modified);
        swap();
    }

    private void swap() throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                synchronized (this) {
                    if (cancelled) throw new CancellationException();
                    try {
                        Files.move(copy, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException e) {
                        Files.move(copy, file, StandardCopyOption.REPLACE_EXISTING);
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

    private void deleteCopy() {
        try {
            Files.deleteIfExists(copy);
        } catch (IOException e) {
            Log.error("Could not delete " + copy, e);
        }
    }
}
