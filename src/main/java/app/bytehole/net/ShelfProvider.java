package app.bytehole.net;

import app.bytehole.core.Log;
import app.bytehole.net.Search.Result;
import app.bytehole.search.Provider;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * A small site whose whole list fits in memory. The list is fetched at most once a day and searched on this PC, so what
 * people type is never sent to the site.
 */
final class ShelfProvider implements Provider {
    private static final long FRESH = 24 * 60 * 60_000L;
    private static final int MAX_FOUND = 120;

    @FunctionalInterface
    interface Loader { List<Result> load() throws IOException, InterruptedException; }

    /** Turns a result into its torrent, for sites whose list only names a page. */
    @FunctionalInterface
    interface Opener { Web.Reply open(Result result) throws IOException, InterruptedException; }

    private final String id, name, about, hints;
    private final Loader loader;
    private final Opener opener;
    private List<Result> shelf = List.of();
    private long loaded;

    /** {@code hints} are words people use for everything on the site, so that "ai model" finds models whose names lack them. */
    ShelfProvider(String id, String name, String about, String hints, Loader loader, Opener opener) {
        this.id = id;
        this.name = name;
        this.about = about;
        this.hints = hints;
        this.loader = loader;
        this.opener = opener;
    }

    @Override public String id() { return id; }
    @Override public String name() { return name; }
    @Override public String about() { return about; }

    @Override
    public List<Result> search(String query) throws IOException, InterruptedException {
        List<String> wanted = Ranking.words(query);
        if (wanted.isEmpty()) return List.of();
        List<Result> found = new ArrayList<>();
        for (Result r : shelf()) {
            String words = String.join(" ", Ranking.words(r.title() + " " + hints));
            if (wanted.stream().allMatch(words::contains)) found.add(r);
        }
        List<Result> best = Ranking.rank(query, found);
        return best.subList(0, Math.min(MAX_FOUND, best.size()));
    }

    @Override
    public Web.Reply fetch(Result result) throws IOException, InterruptedException {
        return opener == null ? Provider.super.fetch(result) : opener.open(result);
    }

    private synchronized List<Result> shelf() throws IOException, InterruptedException {
        long now = System.currentTimeMillis();
        if (!shelf.isEmpty() && now - loaded < FRESH) return shelf;
        try {
            List<Result> fresh = loader.load();
            if (fresh.isEmpty()) throw new IOException("its list is empty");
            shelf = List.copyOf(fresh);
            loaded = now;
        } catch (IOException e) {
            if (shelf.isEmpty()) throw e;
            Log.info("Keeping the older list of " + name + ": " + e);
        }
        return shelf;
    }
}
