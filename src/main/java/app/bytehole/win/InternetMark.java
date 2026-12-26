package app.bytehole.win;

import app.bytehole.core.Log;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.util.List;
import java.util.stream.Stream;

/** Marks files as coming from the internet, the way browsers do, so Windows warns before it opens an unknown program. */
public final class InternetMark {
    static final String NAME = "Zone.Identifier";
    private static final byte[] INTERNET = "[ZoneTransfer]\r\nZoneId=3\r\n".getBytes(StandardCharsets.US_ASCII);

    private InternetMark() {}

    /** Marks a file, or every file in a folder. Files that already have a mark keep it. */
    public static void put(Path target) throws IOException {
        if (!Files.exists(target)) return;
        List<Path> files;
        try (Stream<Path> found = Files.walk(target)) {
            files = found.filter(file -> Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)).toList();
        }
        int failed = 0;
        for (Path file : files) {
            try {
                mark(file);
            } catch (IOException e) {
                failed++;
            }
        }
        if (failed > 0) Log.info(failed + " of " + files.size() + " files could not be marked as from the internet");
    }

    private static void mark(Path file) throws IOException {
        UserDefinedFileAttributeView view = Files.getFileAttributeView(file, UserDefinedFileAttributeView.class);
        if (view == null) throw new IOException("this drive cannot hold the mark");
        if (view.list().contains(NAME)) return;
        FileTime changed = Files.getLastModifiedTime(file);
        view.write(NAME, ByteBuffer.wrap(INTERNET));
        Files.setLastModifiedTime(file, changed);
    }
}
