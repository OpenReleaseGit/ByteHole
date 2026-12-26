package app.bytehole.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Config;
import app.bytehole.core.Home;
import app.bytehole.engine.TorrentView.Phase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.libtorrent4j.TorrentBuilder;

/** Moves real data between two engines over loopback. */
class EngineTransferTest {
    private static final int SIZE = 96 << 20;

    @TempDir Path temp;

    @Test
    void downloadsVerifiesAndRemembersAcrossRestart() throws Exception {
        Path seedDir = Files.createDirectories(temp.resolve("seed"));
        byte[] content = new byte[SIZE];
        new Random(7).nextBytes(content);
        Path folder = Files.createDirectories(seedDir.resolve("payload"));
        Files.write(folder.resolve("big.bin"), content);
        Files.writeString(folder.resolve("skip-me.txt"), "x".repeat(300_000));
        Path torrent = temp.resolve("payload.torrent");
        // Private keeps the test off public trackers and the DHT.
        Files.write(torrent, new TorrentBuilder().path(folder.toFile()).setPrivate(true).generate().entry().bencode());

        Config seedConfig = config("a", seedDir), leechConfig = config("b", temp.resolve("got"));
        Home leechHome = Home.at(temp.resolve("b"));
        try (TorrentEngine seeder = new TorrentEngine(Home.at(temp.resolve("a")), seedConfig)) {
            seeder.addFile(torrent, false);
            await(seeder, t -> t.phase() == Phase.SEEDING);

            String id;
            try (TorrentEngine leecher = new TorrentEngine(leechHome, leechConfig)) {
                leecher.addFile(torrent, false);
                id = await(leecher, t -> true).id();
                leecher.connectPeer(id, "127.0.0.1", seedConfig.listenPort());
                TorrentView done = await(leecher, t -> t.phase() == Phase.SEEDING);
                assertTrue(Math.abs(System.currentTimeMillis() - done.extra().finishedAt()) < 60_000, "finished at " + done.extra().finishedAt());
                await(seeder, t -> t.extra().uploaded() >= done.wanted());
                assertEquals(done.wanted(), done.done());
                assertEquals(-1, Files.mismatch(folder.resolve("big.bin"), temp.resolve("got/payload/big.bin")));
            }

            try (TorrentEngine again = new TorrentEngine(leechHome, leechConfig)) {
                TorrentView restored = await(again, t -> t.phase() == Phase.SEEDING);
                assertEquals(id, restored.id());
                again.pause(id);
                await(again, t -> t.phase() == Phase.DONE);
                again.remove(id, true);
                long deadline = System.nanoTime() + 10_000_000_000L;
                while (Files.exists(temp.resolve("got/payload/big.bin")) && System.nanoTime() < deadline) Thread.sleep(50);
                assertFalse(Files.exists(temp.resolve("got/payload/big.bin")));
            }
            try (TorrentEngine empty = new TorrentEngine(leechHome, leechConfig)) {
                Thread.sleep(1500);
                assertTrue(empty.view().torrents().isEmpty(), "a removed torrent must not come back");
            }
        }
    }

    @Test
    void waitsForTheChoiceThenTakesOnlyThoseFiles() throws Exception {
        Path seedDir = Files.createDirectories(temp.resolve("seed")), folder = Files.createDirectories(seedDir.resolve("pack"));
        byte[] film = new byte[24 << 20];
        new Random(3).nextBytes(film);
        Files.write(folder.resolve("a-film.mkv"), film);
        Files.write(folder.resolve("z-setup.exe"), new byte[9 << 20]);
        Path torrent = temp.resolve("pack.torrent");
        Files.write(torrent, new TorrentBuilder().path(folder.toFile()).setPrivate(true).generate().entry().bencode());

        Config seedConfig = config("c", seedDir), config = config("d", temp.resolve("got"));
        app.bytehole.core.Settings.set(config, "autoSort", "true");
        try (TorrentEngine seeder = new TorrentEngine(Home.at(temp.resolve("c")), seedConfig);
             TorrentEngine leecher = new TorrentEngine(Home.at(temp.resolve("d")), config)) {
            seeder.addFile(torrent, false);
            await(seeder, t -> t.phase() == Phase.SEEDING);
            leecher.addFile(torrent, true);
            TorrentView asked = await(leecher, t -> t.phase() == Phase.REVIEW && t.files().size() == 2);
            assertTrue(asked.extra().warning().contains("program"));
            assertEquals(film.length + (9 << 20), asked.wanted());
            leecher.connectPeer(asked.id(), "127.0.0.1", seedConfig.listenPort());
            Thread.sleep(2500);
            assertEquals(0, leecher.view().torrents().getFirst().done(), "nothing downloads before the choice");

            leecher.accept(asked.id(), java.util.Set.of(0), true);
            await(leecher, t -> t.phase() == Phase.SEEDING && t.saveDir().endsWith("Videos"));
            assertEquals("pack", leecher.pollFinished().name());
            assertEquals(-1, Files.mismatch(folder.resolve("a-film.mkv"), temp.resolve("got/Videos/pack/a-film.mkv")));
            assertFalse(Files.exists(temp.resolve("got/Videos/pack/z-setup.exe")));
        }
    }

    private Config config(String name, Path downloads) throws Exception {
        Config config = new Config(Home.at(temp.resolve(name)).config());
        config.downloadDir(downloads);
        config.guardUplink(false);
        return config;
    }

    private static TorrentView await(TorrentEngine engine, Predicate<TorrentView> condition) throws InterruptedException {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (System.nanoTime() < deadline) {
            var torrents = engine.view().torrents();
            if (!torrents.isEmpty() && condition.test(torrents.getFirst())) return torrents.getFirst();
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out. Last view: " + engine.view().torrents() + " notice: " + engine.pollNotice());
    }
}
