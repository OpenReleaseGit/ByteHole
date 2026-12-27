package app.bytehole.dht;

import app.bytehole.net.Classifier;
import app.bytehole.net.Search.Result;
import app.bytehole.search.InfoHash;
import app.bytehole.search.Provider;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Searches the {@link Index} the way any site is searched, except that the answer comes from this PC. A result is a
 * bare magnet link; how many people share it is not known until it is added, so seeds and peers are left open.
 */
public final class DhtProvider implements Provider {
    public static final String ID = "dht", NAME = "DHT index";
    private static final int MOST = 100;

    private final Supplier<Index> index;

    /** {@code index} gives the index to search, or null while there is none to ask. */
    DhtProvider(Supplier<Index> index) { this.index = index; }

    @Override public String id() { return ID; }
    @Override public String name() { return NAME; }
    @Override public String about() { return "Torrents found on the DHT network by this PC"; }

    @Override
    public List<Result> search(String query) {
        Index searched = index.get();
        if (searched == null) return List.of();
        List<Result> results = new ArrayList<>();
        for (Index.Hit hit : searched.search(query, MOST)) {
            Classifier.Classification c = Classifier.classify(hit.name());
            results.add(new Result(hit.name(), hit.size(), -1, -1, NAME, InfoHash.magnet(hit.hash(), hit.name()),
                    c.type(), c.label(), c.sub(), c.year(), -1, "", ""));
        }
        return results;
    }
}
