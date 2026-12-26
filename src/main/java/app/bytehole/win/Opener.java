package app.bytehole.win;

import java.io.IOException;

/** Opens folders, files and web pages in whatever program the user has for them. */
public final class Opener {
    private Opener() {}

    public static void open(String place) throws IOException {
        if (Windows.PRESENT) {
            // The launcher does it, because a program started from here would be as trusted as ByteHole is.
            System.out.println("BYTEHOLE_OPEN " + place);
            System.out.flush();
        } else {
            new ProcessBuilder("xdg-open", place).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        }
    }
}
