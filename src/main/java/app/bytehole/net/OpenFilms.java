package app.bytehole.net;

import app.bytehole.net.Search.Result;
import app.bytehole.net.Search.Type;
import app.bytehole.search.Provider;
import java.util.ArrayList;
import java.util.List;

/** Blender's Creative Commons films, which the WebTorrent project shares from its own server. */
final class OpenFilms implements Provider {
    private static final String NAME = "Blender open films";

    @Override public String id() { return "openfilms"; }
    @Override public String name() { return NAME; }
    @Override public String about() { return "Creative Commons films from Blender"; }
    @Override public List<Result> search(String query) { return find(query); }

    static List<Result> find(String query) {
        List<String> wanted = Ranking.words(query);
        List<Result> found = new ArrayList<>();
        for (String[] film : new String[][] {{"Big Buck Bunny", "2008", "big-buck-bunny"}, {"Sintel", "2010", "sintel"},
                {"Tears of Steel", "2012", "tears-of-steel"}, {"Cosmos Laundromat", "2015", "cosmos-laundromat"}}) {
            String words = String.join(" ", Ranking.words(film[0] + " " + film[1] + " blender open free film films movie movies creative commons"));
            if (wanted.isEmpty() || !wanted.stream().allMatch(words::contains)) continue;
            found.add(new Result(film[0], -1, -1, -1, NAME, "https://webtorrent.io/torrents/" + film[2] + ".torrent",
                    Type.VIDEO, "Movie", "Movie", Integer.parseInt(film[1]), -1, "Creative Commons", ""));
        }
        return found;
    }
}
