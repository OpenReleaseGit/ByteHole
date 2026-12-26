package app.bytehole.net;

import app.bytehole.net.Search.Result;
import app.bytehole.search.Provider;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** Searches a site through its {@link Catalog}, the whole list it publishes. */
final class ListProvider implements Provider {
    private final String id, name, about;
    private final Catalog catalog;

    ListProvider(String id, String name, String about, String address, Path file) {
        this.id = id;
        this.name = name;
        this.about = about;
        catalog = new Catalog(name, address, file);
    }

    @Override public String id() { return id; }
    @Override public String name() { return name; }
    @Override public String about() { return about; }
    @Override public List<Result> search(String query) throws IOException, InterruptedException { return catalog.search(query); }
}
