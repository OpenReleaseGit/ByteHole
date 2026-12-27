package app.bytehole.engine;

import app.bytehole.net.Link;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** What the interface needs from the engine. All methods return at once and are safe from any thread. */
public interface Downloads {
    SessionView view();

    /** Next message for the user, or null. */
    String pollNotice();

    /** The torrent whose files should be included in the view, or null. */
    void focus(String id);

    /** Adds a magnet link. With {@code ask}, the user picks files before anything downloads, if they want that in general. */
    void addMagnet(String uri, boolean ask);

    void addFile(Path file, boolean ask);

    /** Adds a torrent file from its contents. */
    void addBytes(byte[] torrent, String name, boolean ask);

    /** Starts a torrent that was waiting for the user's choice. {@code wanted} lists file numbers; null takes everything. */
    void accept(String id, Set<Integer> wanted, boolean watch);

    /** Turns downloading in order, for playing early, on or off. */
    void watch(String id, boolean on);

    /** Moves a torrent to a place in the queue, counted from 0. */
    void move(String id, int place);

    /** The next download that finished since the last call, or null. */
    Finished pollFinished();

    record Finished(String id, String name) {}

    /** Tells the engine what it is connected through, so it can say when that is the limit. */
    void network(Link link, double lineMbps);

    /** Holds all transfers to a trickle for a connection test, without dropping peers. Ends by itself after a while. */
    void quiet(boolean on);

    /** Asks every tracker, the DHT and the local network for more peers right now. */
    void hunt(String id);

    /** Offers another torrent that may hold the same files as this download: the contents of a torrent file, or a magnet link. */
    void merge(String id, byte[] source, boolean magnet);

    /** Call after a setting changes, so the engine picks it up. */
    void settingsChanged();

    /**
     * Uses these values instead of the saved settings until the next call, to try them out. Knows the settings
     * maxConnections, requestQueue, connectRate and utp. An empty map goes back to what is saved.
     */
    void tryOut(Map<String, String> values);

    /** The files of one torrent. Waits a moment for the engine; empty when there are none yet. */
    List<TorrentView.FileView> files(String id);

    /** A magnet link for one torrent, to copy and pass on. Empty when the torrent is gone. */
    String magnet(String id);

    void pause(String id);

    void resume(String id);

    void recheck(String id);

    void setFileWanted(String id, int index, boolean wanted);

    /** Takes or skips several files in one go, such as a whole folder. */
    void setFilesWanted(String id, Set<Integer> indexes, boolean wanted);

    /** Copies a download to the folder new ones go to, checks it there, and carries on from there. */
    void relocate(String id);

    /** Deletes what a finished {@link #relocate} left in the old folder. */
    void deleteOldCopy(String id);

    /** Stops protecting these files against deletion, because the antivirus wants them gone. */
    void letGo(Set<Path> files);

    void remove(String id, boolean deleteFiles);
}
