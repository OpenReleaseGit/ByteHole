package app.bytehole.core;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/** Small append-only log file; a crash in a windowed app is otherwise invisible. */
public final class Log {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final long MAX_BYTES = 2_000_000;
    private static volatile Path file;

    private Log() {}

    public static void open(Path path) {
        try {
            if (Files.exists(path) && Files.size(path) > MAX_BYTES) {
                Files.move(path, path.resolveSibling(path.getFileName() + ".old"), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            // Rotation is optional; keep appending.
        }
        file = path;
    }

    public static void info(String message) {
        write("INFO  " + message);
    }

    public static void error(String message, Throwable cause) {
        StringWriter trace = new StringWriter();
        if (cause != null) cause.printStackTrace(new PrintWriter(trace));
        write("ERROR " + message + System.lineSeparator() + trace);
    }

    private static synchronized void write(String line) {
        String stamped = TIME.format(LocalDateTime.now()) + " " + line + System.lineSeparator();
        System.err.print(stamped);
        if (file == null) return;
        try {
            Files.writeString(file, stamped, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            // Nowhere left to report a failing log.
        }
    }
}
