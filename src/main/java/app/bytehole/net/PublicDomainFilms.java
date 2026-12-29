package app.bytehole.net;

import app.bytehole.net.Search.Result;
import app.bytehole.net.Search.Type;
import app.bytehole.search.Provider;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

/** Public Domain Torrents: old films whose copyright has run out. One page names them all, and each film's page holds its torrents. */
final class PublicDomainFilms {
    static final String NAME = "Public Domain Torrents", SITE = "https://www.publicdomaintorrents.info/";
    private static final Pattern FILM = Pattern.compile("nshowmovie\\.html\\?movieid=(\\d{1,7})");

    private PublicDomainFilms() {}

    static Provider provider() {
        return new ShelfProvider("publicdomaintorrents", NAME, "Classic films in the public domain", "public domain film films movie movies classic free",
                () -> readList(Web.get(SITE + "nshowcat.html?category=ALL").body()), film -> open(film.link()));
    }

    static List<Result> readList(byte[] page) throws IOException {
        Map<String, Result> films = new LinkedHashMap<>();
        for (Element link : read(page).select("a[href*=nshowmovie.html]")) {
            Matcher film = FILM.matcher(link.attr("href"));
            String title = link.text().strip();
            if (!film.find() || title.isEmpty()) continue;
            String address = SITE + "nshowmovie.html?movieid=" + film.group(1);
            films.putIfAbsent(address, new Result(title, -1, -1, -1, NAME, address, Type.VIDEO, "Movie", "Movie",
                    Classifier.extractYear(title), -1, "Public domain", "", address));
        }
        return new ArrayList<>(films.values());
    }

    private static Web.Reply open(String film) throws IOException, InterruptedException {
        String torrent = bestTorrent(Web.get(film).body());
        if (torrent == null) throw new IOException("this film has no torrent any more");
        return Web.get(torrent);
    }

    /** The full picture, rather than the small copies made for phones and hand-held players. */
    static String bestTorrent(byte[] page) throws IOException {
        String best = null;
        int bestScore = -1;
        for (Element link : read(page).select("a[href*=.torrent]")) {
            String address = link.absUrl("href"), file = address.toLowerCase();
            if (!address.startsWith("http")) continue;
            int score = file.matches(".*(_psp|_160|_320|pocketpc|_pda|_ipod).*") ? 0 : file.contains(".mp4.") ? 1 : 2;
            if (score <= bestScore) continue;
            best = address;
            bestScore = score;
        }
        return best;
    }

    private static Document read(byte[] page) throws IOException { return Jsoup.parse(new ByteArrayInputStream(page), null, SITE); }
}
