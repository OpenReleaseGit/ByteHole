package app.bytehole.search;

import app.bytehole.net.Search.Result;
import app.bytehole.net.Thumbs;
import app.bytehole.net.Web;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * One place that can be searched. Most are {@link SiteProvider}s, described by a YAML file; anything a file cannot
 * describe implements this directly and joins the list in {@link app.bytehole.net.Search}.
 */
public interface Provider {
    /** Short and unique; settings, sessions and health are kept under it. */
    String id();

    /** Shown as the source of each result. */
    String name();

    String about();

    /** What the user has to fill in before the site can be searched. */
    default List<Setting> settings() { return List.of(); }

    /** Runs in a thread of its own and is cut off when it takes too long. Exceptions become the provider's health. */
    List<Result> search(String query) throws IOException, InterruptedException;

    /** Category-aware search (e.g. qBittorrent categories like movies, tv, music, games, anime, software, books). */
    default List<Result> search(String query, String category) throws IOException, InterruptedException {
        return search(query);
    }

    /**
     * Streaming, cancellable search. Multi-page providers invoke {@code onBatch} as each page arrives so the first
     * page shows immediately, and stop fetching further pages when {@code cancelled} returns true.
     */
    default List<Result> search(String query, String category, Consumer<List<Result>> onBatch, BooleanSupplier cancelled)
            throws IOException, InterruptedException {
        List<Result> found = search(query, category);
        if (onBatch != null && !found.isEmpty() && (cancelled == null || !cancelled.getAsBoolean())) {
            onBatch.accept(found);
        }
        return found;
    }

    /** Turns a result of this provider into a torrent file or magnet link. */
    default Web.Reply fetch(Result result) throws IOException, InterruptedException {
        return result.link().startsWith("magnet:") ? new Web.Reply(null, result.link()) : Web.get(result.link());
    }

    /** Fetches a same-site thumbnail image using this provider's session, or returns null when the host is external. */
    default Thumbs.Raw fetchImage(URI imageUri) throws IOException, InterruptedException { return null; }

    /** Checks the user's sign-in details against the site. */
    default void signIn() throws IOException, InterruptedException {}

    /** {@code type} is text, password, checkbox, select or info. For a select, {@code options} are pairs of value and label. */
    record Setting(String name, String type, String label, String fallback, List<String[]> options, boolean optional) {
        public Setting(String name, String type, String label, String fallback, List<String[]> options) {
            this(name, type, label, fallback, options, false);
        }
    }

    /** The site wants the user to sign in, or refused the details it was given. */
    final class SignInNeeded extends IOException {
        public SignInNeeded(String message) { super(message); }
    }
}
