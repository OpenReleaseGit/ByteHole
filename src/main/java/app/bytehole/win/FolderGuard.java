package app.bytehole.win;

import app.bytehole.core.Log;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Keeps files and folders from being deleted, renamed or moved while the app runs, by holding them open without
 * sharing the right to delete. Finished files can be locked, which refuses writing as well. Reading and copying go on as
 * usual. Nothing on the drive is changed, so the protection is simply gone when the app stops, with nothing to undo.
 */
public final class FolderGuard implements AutoCloseable {
    /** Opens one path and returns what closes it again, or null when it cannot be opened that way now. */
    public interface Opener { Hold open(Path path, boolean locked) throws IOException; }

    public interface Hold { void close(); }

    private record Held(Hold hold, boolean locked) {}

    private final Opener opener;
    private final Map<Path, Held> held = new HashMap<>();

    public FolderGuard() { this(Windows::hold); }

    public FolderGuard(Opener opener) { this.opener = opener; }

    /**
     * Protects exactly these paths from now on, and locks those among them that are in {@code locked}. What cannot be
     * done yet, because a path does not exist or is still being written to, is tried again on the next call.
     */
    public synchronized void protect(Set<Path> wanted, Set<Path> locked) {
        held.entrySet().removeIf(entry -> {
            if (wanted.contains(entry.getKey())) return false;
            entry.getValue().hold().close();
            return true;
        });
        for (Path path : wanted) {
            boolean lock = locked.contains(path);
            Held now = held.get(path);
            if (now != null && now.locked() == lock) continue;
            try {
                // The new hold is taken before the old one is given up, so there is no moment without any.
                Hold hold = opener.open(path, lock);
                if (hold != null) {
                    held.put(path, new Held(hold, lock));
                    if (now != null) now.hold().close();
                } else if (now == null && lock && (hold = opener.open(path, false)) != null) {
                    held.put(path, new Held(hold, false));
                }
            } catch (IOException e) {
                Log.error("Could not protect " + path, e);
            }
        }
    }

    @Override
    public void close() { protect(Set.of(), Set.of()); }
}
