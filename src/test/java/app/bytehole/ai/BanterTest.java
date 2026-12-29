package app.bytehole.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.ai.Banter.Topic;
import app.bytehole.engine.TorrentView;
import app.bytehole.engine.TorrentView.FileView;
import app.bytehole.engine.TorrentView.Phase;
import app.bytehole.net.Classifier;
import app.bytehole.net.Search;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class BanterTest {
    private final Banter banter = new Banter(new Random(1), id -> List.of());
    private final List<Banter.Joke> heard = new ArrayList<>();
    private final List<Long> times = new ArrayList<>();
    private long now;

    static TorrentView named(String id, String name, Phase phase) {
        TorrentView t = FaultWatchTest.torrent(id, phase, 1e6, 5, 5);
        return new TorrentView(id, name, phase, t.progress(), t.done(), t.wanted(), t.liveRate(), t.trueRate(), t.averageRate(), 0, 100, 100, 100, 0, 5, 3, 5, 10,
                null, null, "/downloads", List.of(), List.of(), t.extra());
    }

    private void run(int seconds, boolean awake, TorrentView... torrents) {
        for (int i = 0; i < seconds; i++, now++) {
            Banter.Joke joke = banter.look(FaultWatchTest.session(false, torrents), awake, now);
            if (joke == null) continue;
            heard.add(joke);
            times.add(now);
        }
    }

    private static Topic of(String name) { return Banter.topic(name, List.of(), null); }

    @Test
    void knowsWhatADownloadIs() {
        assertEquals(Topic.ADULT, of("Some.Studio.XXX.1080p.MP4"));
        assertEquals(Topic.ADULT, of("PornStuff_collection"));
        assertEquals(Topic.ADULT, Banter.topic("clip", List.of(new FileView(0, "clips/brazzers one.mp4", 1, 0, true, false)), null));
        assertEquals(Topic.HENTAI, of("[Group] Something Hentai - 01 [720p]"));
        assertEquals(Topic.MOVIE, of("Big.Buck.Bunny.2008.1080p.BluRay.x264"));
        assertEquals(Topic.MOVIE, of("xXx.2002.1080p.BluRay.x264"));
        assertEquals(Topic.SERIES, of("Some.Show.S02E05.720p.HDTV"));
        assertEquals(Topic.ANIME, of("[SubsPlease] Some Anime - 12 (1080p)"));
        assertEquals(Topic.SYSTEM, of("ubuntu-24.04-desktop-amd64.iso"));
        assertEquals(Topic.MUSIC, of("Some Artist - Some Album (2019) [FLAC]"));
        assertEquals(Topic.OTHER, of("stuff"));
        // Names that only look like it.
        assertEquals(Topic.SERIES, of("Sex.Education.S01E01.1080p.WEB-DL"));
        assertEquals(Topic.OTHER, of("Popcorn"));
    }

    @Test
    void trustsWhatTheSiteFiledItUnder() {
        Classifier.Classification c = Classifier.classify(new Classifier.Hints("Quiet name 1080p", List.of(6000), List.of(), "", "", 0));
        Search.Result result = new Search.Result("Quiet name 1080p", 1, 1, 1, "site", "magnet:", c.type(), c.label(), c.sub(), 0, -1, "", "");
        assertEquals("Adult", c.sub());
        assertEquals(Topic.ADULT, Banter.topic("Quiet name 1080p", List.of(), result));
        run(60, true);
        banter.picked(result);
        run(5, true, named("a", "Quiet name 1080p", Phase.METADATA));
        run(5, true, named("a", "Quiet name 1080p", Phase.DOWNLOADING));
        assertEquals(Topic.ADULT, heard.getFirst().topic());
    }

    @Test
    void staysSilentWhereNothingIsFunny() {
        assertNull(of("shotacon xxx"));
        assertNull(of("underage porn"));
        assertNull(of("child porn"));
        assertNotNull(of("Charlotte 2010 1080p"));
    }

    @Test
    void speaksOnceAboutANewDownloadAndNeverNamesAPrivateOne() {
        run(40, true, named("old", "Old XXX", Phase.DOWNLOADING));
        assertTrue(heard.isEmpty(), "was there at the start");
        run(300, true, named("old", "Old XXX", Phase.DOWNLOADING), named("new", "New XXX", Phase.DOWNLOADING));
        assertEquals(1, heard.size());
        assertEquals(Topic.ADULT, heard.getFirst().topic());
        assertEquals("", heard.getFirst().name());
        // Another one straight after stays quiet.
        run(1, true, named("a", "A XXX", Phase.DOWNLOADING));
        run(10, true, named("a", "A XXX", Phase.DOWNLOADING), named("b", "B XXX", Phase.DOWNLOADING));
        assertEquals(2, heard.size());
    }

    @Test
    void breaksALongSilenceAtRandomButNotAtNight() {
        run(12 * 3600, false);
        assertTrue(heard.isEmpty());
        run(24 * 3600, true);
        assertTrue(heard.size() >= 11 && heard.size() <= 36, heard.size() + " in a day");
        for (int i = 1; i < times.size(); i++) assertTrue(times.get(i) - times.get(i - 1) >= 40 * 60);
        assertTrue(heard.stream().allMatch(j -> j.topic() == Topic.IDLE));
        int all = Topic.IDLE.jokes.size();
        assertEquals(all, new HashSet<>(heard.subList(0, all).stream().map(Banter.Joke::text).toList()).size(), "none twice before all were heard");
    }
}
