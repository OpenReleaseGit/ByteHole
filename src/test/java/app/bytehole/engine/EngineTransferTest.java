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
            seeder.addFile(torrent);
            await(seeder, t -> t.phase() == Phase.SEEDING);

            String id;
            try (TorrentEngine leecher = new TorrentEngine(leechHome, leechConfig)) {
                leecher.addFile(torrent);
                id = await(leecher, t -> true).id();
                leecher.connectPeer(id, "127.0.0.1", seedConfig.listenPort());
                TorrentView done = await(leecher, t -> t.phase() == Phase.SEEDING);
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
