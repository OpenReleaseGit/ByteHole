package app.bytehole.dht;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Config;
import app.bytehole.core.Settings;
import app.bytehole.net.Search;
import app.bytehole.net.Search.Result;
import app.bytehole.search.InfoHash;
import app.bytehole.search.Provider;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DhtProviderTest {
    private static final String UBUNTU = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa1", SHOW = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb2";

    @TempDir Path dir;
    private Index index;

    @AfterEach
    void close() {
        if (index != null) index.close();
    }

    private Index filled() throws Exception {
        index = new Index(dir.resolve("index.db"));
        index.add(new Index.Torrent(UBUNTU, "ubuntu-26.04-desktop-amd64.iso", 6_100_000_000L, List.of("ubuntu-26.04-desktop-amd64.iso")));
        index.add(new Index.Torrent(SHOW, "Some.Show.S01.1080p.WEB-DL.x265-GROUP", 14_000_000_000L,
                List.of("Some.Show.S01E01.mkv", "Some.Show.S01E02.mkv", "extras/ubuntu-wallpaper.jpg")));
        index.flush();
        return index;
    }

    @Test
    void answersLikeAnySite() throws Exception {
        Index filled = filled();
        Provider provider = new DhtProvider(() -> filled);

        assertEquals("dht", provider.id());
        assertEquals("DHT index", provider.name());
        assertEquals("Torrents found on the DHT network by this PC", provider.about());
        assertTrue(provider.settings().isEmpty());

        List<Result> found = provider.search("ubuntu");
        assertEquals(2, found.size());
        Result first = found.getFirst();
        assertEquals("ubuntu-26.04-desktop-amd64.iso", first.title(), "a match in the name comes before one in a file");
        assertEquals(6_100_000_000L, first.size());
        assertEquals(-1, first.seeds());
        assertEquals(-1, first.peers());
        assertEquals(-1, first.popularity());
        assertEquals("DHT index", first.source());
        assertEquals("magnet:?xt=urn:btih:" + UBUNTU + "&dn=ubuntu-26.04-desktop-amd64.iso", first.link());
        assertEquals(UBUNTU, InfoHash.of(first.link()));
        assertEquals(Search.Type.SYSTEM, first.type());
        assertEquals("Linux OS", first.label());

        Result show = provider.search("some show s01e02").getFirst();
        assertEquals("Some.Show.S01.1080p.WEB-DL.x265-GROUP", show.title());
        assertEquals(Search.Type.VIDEO, show.type());
        assertEquals(app.bytehole.net.Classifier.classify(show.title()).label(), show.label());
        assertEquals(SHOW, InfoHash.of(show.link()));
        assertEquals(provider.search("ubuntu"), provider.search("ubuntu", "movies"), "it has no categories of its own");
    }

    @Test
    void answersNothingWhenThereIsNoIndexOrNothingInIt() throws Exception {
        assertEquals(List.of(), new DhtProvider(() -> null).search("ubuntu"));

        index = new Index(dir.resolve("empty.db"));
        Index empty = index;
        assertEquals(List.of(), new DhtProvider(() -> empty).search("ubuntu"));
        assertEquals(List.of(), new DhtProvider(() -> empty).search(""));

        Index closed = filled();
        closed.close();
        assertEquals(List.of(), new DhtProvider(() -> closed).search("ubuntu"), "a closed index is an empty answer, not an error");
    }

    @Test
    void isAskedBySearchOnlyWhileTheIndexIsOn() throws Exception {
        Index filled = filled();
        Config config = new Config(dir.resolve("settings.properties"));
        Search search = new Search(config, new DhtProvider(() -> filled));
        assertTrue(search.providers().list().stream().anyMatch(l -> l.provider().id().equals("dht")), "listed with the sites");
        // The sites that need the internet are turned off: only the index is of interest here.
        search.providers().list().forEach(l -> search.providers().turn(l.provider().id(), l.provider().id().equals("dht")));

        assertEquals(List.of(), search.everything("ubuntu"), "off until the user turns it on");
        Settings.set(config, "dhtIndex", "true");
        assertEquals(List.of("ubuntu-26.04-desktop-amd64.iso", "Some.Show.S01.1080p.WEB-DL.x265-GROUP"),
                search.everything("ubuntu").stream().map(Result::title).toList());
        assertEquals("ubuntu-26.04-desktop-amd64.iso", search.find("ubuntu desktop").getFirst().title());
    }
}
