package app.bytehole.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Config;
import app.bytehole.core.Home;
import app.bytehole.core.Settings;
import app.bytehole.engine.TorrentView.Phase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.libtorrent4j.TorrentBuilder;

/** One download, no seeds of its own, and another torrent that holds the same file at a different place. */
class MergerTest {
    private static final long KEPT = Merger.mostKept;

    @TempDir Path temp;
    private Config switched;

    @AfterEach
    void reset() { Merger.mostKept = KEPT; }

    /** Builds the user's torrent and one from someone else, whose film is {@code theirs}, then returns how the download ended up. */
    private void run(byte[] film, byte[] theirs, boolean magnet, Check check) throws Exception {
        Path mine = Files.createDirectories(temp.resolve("mine/Film (2020)")), other = Files.createDirectories(temp.resolve("other/ByteHole/film.2020.repack"));
        Files.write(mine.resolve("film.mkv"), film);
        Files.write(other.resolve("a-sample.bin"), new byte[3_333_333]);        // shifts every byte of the film
        Files.write(other.resolve("The Film.mkv"), theirs);
        byte[] wanted = torrent(mine, 1 << 20), offered = torrent(other, 1 << 18);
        Config seedConfig = config("seed", temp.resolve("other")), config = config("leech", temp.resolve("got/ByteHole"));
        switched = config;
        try (TorrentEngine seeder = new TorrentEngine(Home.at(temp.resolve("seed")), seedConfig);
             TorrentEngine leecher = new TorrentEngine(Home.at(temp.resolve("leech")), config)) {
            seeder.addBytes(offered, "other", false);
            String otherId = await(seeder, t -> t.phase() == Phase.SEEDING).id();
            leecher.addBytes(wanted, "mine", false);
            String id = await(leecher, t -> t.phase() == Phase.DOWNLOADING).id();
            String link = "magnet:?xt=urn:btih:" + otherId + "&tr=http://127.0.0.1:9/announce";
            leecher.merge(id, magnet ? link.getBytes() : offered, magnet);
            Thread dial = Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        leecher.connectHelper(otherId, "127.0.0.1", seedConfig.listenPort());
                        Thread.sleep(1000);
                    }
                } catch (InterruptedException e) {
                    // The test is over.
                }
            });
            check.on(leecher);
            dial.interrupt();
        }
        if (!Files.exists(temp.resolve("leech/merging"))) return;
        try (var left = Files.list(temp.resolve("leech/merging"))) {
            assertEquals(0, left.filter(p -> p.toFile().listFiles().length > 0).count(), "helpers clean up after themselves");
        }
    }

    private interface Check { void on(TorrentEngine leecher) throws Exception; }

    @Test
    void fillsADownloadWithoutSeedsFromAnotherTorrent() throws Exception {
        byte[] film = bytes(90 << 20, 1);
        Merger.mostKept = 24 << 20;     // so that it has to start afresh along the way
        run(film, film, false, leecher -> {
            TorrentView done = await(leecher, t -> t.phase() == Phase.SEEDING);
            assertEquals(film.length, done.done());
            assertEquals(film.length, done.extra().merge().bytes());
            assertEquals(1, leecher.view().torrents().size(), "the helper is never shown");
            assertEquals(-1, Files.mismatch(temp.resolve("mine/Film (2020)/film.mkv"), temp.resolve("got/ByteHole/Film (2020)/film.mkv")));
        });
    }

    @Test
    void worksFromAMagnetLink() throws Exception {
        byte[] film = bytes(20 << 20, 2);
        run(film, film, true, leecher -> await(leecher, t -> t.phase() == Phase.SEEDING));
    }

    @Test
    void takesNothingFromAFileThatOnlyHasTheSameSize() throws Exception {
        run(bytes(20 << 20, 3), bytes(20 << 20, 4), false, leecher -> {
            await(leecher, t -> t.extra().merge().checking() == 1);
            TorrentView after = await(leecher, t -> t.extra().merge().checking() == 0);
            assertEquals(0, after.done());
            assertEquals(0, after.extra().merge().helping());
            assertEquals(0, after.wasted());
        });
    }

    @Test
    void doesNothingWhenSwitchedOff() throws Exception {
        byte[] film = bytes(20 << 20, 6);
        run(film, film, false, leecher -> {
            await(leecher, t -> t.done() > 0);
            Settings.set(switched, "swarmMerge", "false");
            await(leecher, t -> t.extra().merge().helping() == 0 && t.extra().merge().checking() == 0);
        });
    }

    @Test
    void ignoresTorrentsWithoutAMatchingFile() throws Exception {
        run(bytes(20 << 20, 5), bytes((20 << 20) + 1, 5), false, leecher -> {
            Thread.sleep(2500);
            assertEquals(0, leecher.view().torrents().getFirst().extra().merge().checking());
        });
    }

    private static byte[] bytes(int size, int seed) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    private static byte[] torrent(Path folder, int pieceSize) throws Exception { return new TorrentBuilder().path(folder.toFile()).pieceSize(pieceSize).generate().entry().bencode(); }

    private Config config(String name, Path downloads) throws Exception {
        Config config = new Config(Home.at(temp.resolve(name)).config());
        config.downloadDir(downloads);
        config.guardUplink(false);
        for (String off : new String[] {"extraTrackers", "dht", "lsd", "portMapping"}) Settings.set(config, off, "false");
        return config;
    }

    private static TorrentView await(TorrentEngine engine, Predicate<TorrentView> done) throws InterruptedException {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (System.nanoTime() < deadline) {
            for (TorrentView t : engine.view().torrents()) if (done.test(t)) return t;
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out: " + engine.view().torrents());
    }
}
