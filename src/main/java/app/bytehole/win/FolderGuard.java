package app.bytehole.win;

import app.bytehole.core.Log;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Keeps files and folders from being deleted, renamed or moved while the app runs, by holding them open without
 * sharing the right to delete. Reading, copying and the app's own writing go on as usual. Nothing on the drive is
 * changed, so the protection is simply gone when the app stops, and there is nothing to undo.
 */
public final class FolderGuard implements AutoCloseable {
    /** Opens one path and returns what closes it again. */
    public interface Opener { Hold open(Path path) throws IOException; }

    public interface Hold { void close(); }

    private final Opener opener;
    private final Map<Path, Hold> held = new HashMap<>();

    public FolderGuard() { this(Windows::holdAgainstDeletion); }

    public FolderGuard(Opener opener) { this.opener = opener; }

    /** Protects exactly these paths from now on. Paths that do not exist yet are tried again on the next call. */
    public synchronized void protect(Set<Path> wanted) {
        held.entrySet().removeIf(entry -> {
            if (wanted.contains(entry.getKey())) return false;
            entry.getValue().close();
            return true;
        });
        for (Path path : wanted) {
            if (held.containsKey(path)) continue;
            try {
                Hold hold = opener.open(path);
                if (hold != null) held.put(path, hold);
            } catch (IOException e) {
                Log.error("Could not protect " + path, e);
            }
        }
    }

    @Override
    public void close() { protect(Set.of()); }
}
