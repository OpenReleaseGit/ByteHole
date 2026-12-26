package app.bytehole.engine;

import app.bytehole.core.Log;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** What ByteHole remembers about one torrent beyond libtorrent's own resume data. */
final class Extras {
    /** Added but not yet confirmed: the user is still choosing files. */
    boolean review;
    /** Confirmed before the file list arrived, so take everything when it does. */
    boolean takeAll;
    /** Paused by the queue rather than by the user. */
    boolean held;
    /** Downloading in order so it can be played early. */
    boolean watch;
    /** Place in the queue, lowest first. */
    long order;
    /** The folder this was moved out of, whose files are still there, or empty. */
    String oldDir = "";
    /** How much was in place before that move. The old files may go once the new ones are proven to hold as much. */
    long oldBytes;
    /** Bytes that came from other torrents with the same files. */
    long merged;
    SpeedHistory speeds = new SpeedHistory();

    static Extras load(Path file) {
        Extras extras = new Extras();
        if (!Files.exists(file)) return extras;
        Properties p = new Properties();
        try (Reader in = Files.newBufferedReader(file)) {
            p.load(in);
            extras.review = Boolean.parseBoolean(p.getProperty("review"));
            extras.takeAll = Boolean.parseBoolean(p.getProperty("takeAll"));
            extras.held = Boolean.parseBoolean(p.getProperty("held"));
            extras.watch = Boolean.parseBoolean(p.getProperty("watch"));
            extras.order = Long.parseLong(p.getProperty("order", "0"));
            extras.oldDir = p.getProperty("oldDir", "");
            extras.oldBytes = Long.parseLong(p.getProperty("oldBytes", "0"));
            extras.merged = Long.parseLong(p.getProperty("merged", "0"));
            extras.speeds = SpeedHistory.parse(p.getProperty("speeds", ""));
        } catch (IOException | IllegalArgumentException e) {
            Log.error("Could not read " + file.getFileName(), e);
        }
        return extras;
    }

    void save(Path file) {
        Properties p = new Properties();
        p.setProperty("review", Boolean.toString(review));
        p.setProperty("takeAll", Boolean.toString(takeAll));
        p.setProperty("held", Boolean.toString(held));
        p.setProperty("watch", Boolean.toString(watch));
        p.setProperty("order", Long.toString(order));
        p.setProperty("oldDir", oldDir);
        p.setProperty("oldBytes", Long.toString(oldBytes));
        p.setProperty("merged", Long.toString(merged));
        p.setProperty("speeds", speeds.toString());
        try (Writer out = Files.newBufferedWriter(file)) {
            p.store(out, null);
        } catch (IOException e) {
            Log.error("Could not save " + file.getFileName(), e);
        }
    }
}
