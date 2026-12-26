package app.bytehole.engine;

import java.nio.file.Path;

/** What the interface needs from the engine. All methods return at once and are safe from any thread. */
public interface Downloads {
    SessionView view();

    /** Next message for the user, or null. */
    String pollNotice();

    /** The torrent whose files should be included in the view, or null. */
    void focus(String id);

    void addMagnet(String uri);

    void addFile(Path file);

    /** Adds a torrent file from its contents. */
    void addBytes(byte[] torrent, String name);

    /** Asks every tracker, the DHT and the local network for more peers right now. */
    void hunt(String id);

    /** Call after a setting changes, so the engine picks it up. */
    void settingsChanged();

    void pause(String id);

    void resume(String id);

    void recheck(String id);

    void setFileWanted(String id, int index, boolean wanted);

    void remove(String id, boolean deleteFiles);
}
