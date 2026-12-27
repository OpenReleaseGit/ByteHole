package app.bytehole.dht;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.dht.Index.Hit;
import app.bytehole.dht.Index.Torrent;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IndexTest {
    @TempDir Path dir;
    private final AtomicLong now = new AtomicLong(1_000);
    private Index index;

    @AfterEach
    void close() {
        if (index != null) index.close();
    }

    private Index open() throws IOException { return index = new Index(dir.resolve("dht/index.db"), now::get); }

    private static String hash(int n) { return String.format("%040x", n); }

    private static List<String> names(List<Hit> hits) { return hits.stream().map(Hit::name).toList(); }

    @Test
    void findsATorrentByItsNameAndCountsWhatItHolds() throws IOException {
        open().add(new Torrent(hash(1), "Ubuntu 26.10 Desktop amd64", 6_100_000_000L, List.of("ubuntu-26.10-desktop-amd64.iso")));
        index.add(new Torrent(hash(2), "Debian 14.2 netinst", 740_000_000L, List.of("debian-14.2.0-amd64-netinst.iso", "SHA256SUMS")));
        index.flush();

        List<Hit> hits = index.search("ubuntu desktop", 10);
        assertEquals(List.of("Ubuntu 26.10 Desktop amd64"), names(hits));
        assertEquals(new Hit(hash(1), "Ubuntu 26.10 Desktop amd64", 6_100_000_000L, 1, 1_000, 1_000, 1, true), hits.getFirst());
        assertEquals(2, index.stats().torrents());
        assertEquals(3, index.stats().files());
        assertTrue(index.stats().bytes() > 0);
        assertTrue(index.knows(hash(2)));
        assertFalse(index.knows(hash(3)));
    }

    @Test
    void findsATorrentByAFileInsideIt() throws IOException {
        open().add(new Torrent(hash(1), "Open Movies Collection", 48_000_000_000L,
                List.of("Open Movies Collection/Sintel (2010)/sintel-2048-surround.mkv", "Open Movies Collection/Tears of Steel/tears_of_steel_1080p.mov")));
        index.flush();

        List<Hit> hits = index.search("sintel surround", 10);
        assertEquals(List.of("Open Movies Collection"), names(hits));
        assertFalse(hits.getFirst().byName());
        assertEquals(1, index.search("tears steel", 10).size(), "underscores part words");
        assertEquals(1, index.search("collection sintel", 10).size(), "one word from the name, one from a file");
        assertTrue(index.search("sintel bunny", 10).isEmpty(), "every word has to be there");
    }

    @Test
    void readsReleaseNamesAndWordsStillBeingTyped() throws IOException {
        open().add(new Torrent(hash(1), "Some.Show.S01E02.1080p.WEB-DL.x265-GROUP", 1_400_000_000L, List.of("Some.Show.S01E02.1080p.WEB-DL.x265-GROUP.mkv")));
        index.add(new Torrent(hash(2), "Señor_Café-Live_2024", 90_000_000L, List.of("01 - Intro.flac")));
        index.flush();

        assertEquals(1, index.search("some show s01e02", 10).size(), "dots part words");
        assertEquals(1, index.search("web dl group", 10).size(), "dashes part words");
        assertEquals(1, index.search("Some.Show.S01E02", 10).size(), "typed the way it is written");
        assertEquals(1, index.search("some sho", 10).size(), "the start of a word");
        assertEquals(1, index.search("s01e", 10).size());
        assertEquals(1, index.search("senor cafe", 10).size(), "accents do not matter");
        assertTrue(index.search("ome show", 10).isEmpty(), "the middle of a word is not a match");
        assertTrue(index.search("  ...  ", 10).isEmpty());
        assertTrue(index.search("\"quoted\" OR (", 10).isEmpty(), "what is typed is never read as a query language");
    }

    @Test
    void ranksANameMatchAboveAFileMatch() throws IOException {
        open().add(new Torrent(hash(1), "Linux ISO pack", 9_000_000_000L, List.of("isos/arch.iso", "isos/blender-tutorial.iso")));
        index.add(new Torrent(hash(2), "Blender 4.5 Windows x64", 400_000_000L, List.of("blender-4.5-windows-x64.msi")));
        index.add(new Torrent(hash(3), "Blender Foundation Open Movies", 20_000_000_000L, List.of("sintel.mkv")));
        for (int i = 0; i < 5; i++) index.seen(hash(1));
        index.flush();

        List<Hit> hits = index.search("blender", 10);
        assertEquals(3, hits.size());
        assertEquals("Linux ISO pack", hits.getLast().name(), "a match in a file name comes last, however often it was seen");
        assertTrue(hits.get(0).byName() && hits.get(1).byName() && !hits.get(2).byName());
        assertEquals(2, index.search("blender", 2).size());
    }

    @Test
    void aTorrentSeenAgainIsNotAddedTwice() throws IOException {
        open().add(new Torrent(hash(1), "Big Buck Bunny 1080p", 920_000_000L, List.of("bbb.mp4")));
        index.flush();
        now.set(5_000);
        index.add(new Torrent(hash(1), "Big Buck Bunny 1080p (renamed)", 1, List.of("other.mp4", "more.mp4")));
        now.set(9_000);
        index.seen(hash(1));
        index.seen(hash(7));
        index.seen("not a hash");
        index.flush();

        List<Hit> hits = index.search("bunny", 10);
        assertEquals(1, hits.size());
        assertEquals(new Hit(hash(1), "Big Buck Bunny 1080p", 920_000_000L, 1, 1_000, 9_000, 3, true), hits.getFirst());
        assertEquals(1, index.stats().torrents());
        assertEquals(1, index.stats().files());
    }

    @Test
    void makesRoomByDroppingTheLeastSeenAndOldest() throws IOException {
        open();
        for (int i = 0; i < 3000; i++) {
            now.set(1_000 + i);
            index.add(new Torrent(hash(i), "Release number" + i + " unique" + (i * 7919) + " word" + (i * 104729), 1000L + i,
                    List.of("folder" + i + "/file-" + (i * 31) + ".bin", "folder" + i + "/notes-" + (i * 17) + ".txt")));
        }
        for (int i = 0; i < 10; i++) index.seen(hash(i));     // old, but asked for again and again
        index.flush();
        long full = index.stats().bytes();
        assertEquals(3000, index.stats().torrents());

        index.cap(full / 2);
        index.flush();

        Index.Stats after = index.stats();
        assertTrue(after.bytes() <= full / 2, after.bytes() + " of " + full);
        assertTrue(after.torrents() > 300 && after.torrents() < 2000, "kept " + after.torrents());
        assertEquals(after.torrents() * 2, after.files());
        assertTrue(index.knows(hash(3)), "a popular torrent stays");
        assertEquals(1, index.search("number3", 10).stream().filter(h -> h.hash().equals(hash(3))).count());
        assertFalse(index.knows(hash(10)), "the oldest of those seen once goes first");
        assertTrue(index.search("number10", 10).stream().noneMatch(h -> h.hash().equals(hash(10))), "and is no longer found");
        assertTrue(index.knows(hash(2999)), "the newest stays");

        index.add(new Torrent(hash(5000), "Added after making room", 5, List.of("a.bin")));
        index.flush();
        assertEquals(1, index.search("after making room", 10).size());
    }

    @Test
    void clearForgetsEverything() throws IOException {
        open();
        for (int i = 0; i < 200; i++) index.add(new Torrent(hash(i), "Torrent " + i, i, List.of("file" + i)));
        index.flush();
        index.clear();
        index.flush();

        assertEquals(new Index.Stats(0, 0, 0), index.stats());
        assertTrue(index.search("torrent", 10).isEmpty());
        assertFalse(index.knows(hash(1)));
        index.add(new Torrent(hash(1), "Torrent again", 1, List.of("file")));
        index.flush();
        assertEquals(1, index.search("torrent", 10).size());
    }

    @Test
    void survivesBeingClosedAndOpenedAgain() throws IOException {
        open().add(new Torrent(hash(1), "Wikipedia English 2026-12", 2_300_000_000L, List.of("wikipedia_en_all_nopic_2026-12.zim")));
        index.add(new Torrent("nonsense", "Never stored", 1, List.of()));
        index.close();

        open();
        assertEquals(1, index.stats().torrents());
        assertEquals(1, index.stats().files());
        assertEquals(List.of("Wikipedia English 2026-12"), names(index.search("wikipedia nopic", 10)));
        assertEquals(List.of("Wikipedia English 2026-12"), names(index.search("wiki", 10)));
    }
}
