package app.bytehole.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
        Path seedDir = Files.createDirectories(temp.resolve("seed/ByteHole"));
        byte[] content = new byte[SIZE];
        new Random(7).nextBytes(content);
        Path folder = Files.createDirectories(seedDir.resolve("payload"));
        Files.write(folder.resolve("big.bin"), content);
        Files.writeString(folder.resolve("skip-me.txt"), "x".repeat(300_000));
        Path torrent = temp.resolve("payload.torrent");
        // Private keeps the test off public trackers and the DHT.
        Files.write(torrent, new TorrentBuilder().path(folder.toFile()).setPrivate(true).generate().entry().bencode());

        Config seedConfig = config("a", seedDir), leechConfig = config("b", temp.resolve("got/ByteHole"));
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
                assertEquals(-1, Files.mismatch(folder.resolve("big.bin"), temp.resolve("got/ByteHole/payload/big.bin")));
            }

            try (TorrentEngine again = new TorrentEngine(leechHome, leechConfig)) {
                TorrentView restored = await(again, t -> t.phase() == Phase.SEEDING);
                assertEquals(id, restored.id());
                again.pause(id);
                await(again, t -> t.phase() == Phase.DONE);
                again.remove(id, true);
                long deadline = System.nanoTime() + 10_000_000_000L;
                while (Files.exists(temp.resolve("got/ByteHole/payload/big.bin")) && System.nanoTime() < deadline) Thread.sleep(50);
                assertFalse(Files.exists(temp.resolve("got/ByteHole/payload/big.bin")));
            }
            try (TorrentEngine empty = new TorrentEngine(leechHome, leechConfig)) {
                Thread.sleep(1500);
                assertTrue(empty.view().torrents().isEmpty(), "a removed torrent must not come back");
            }
        }
    }

    @Test
    void waitsForTheChoiceThenTakesOnlyThoseFiles() throws Exception {
        Path seedDir = Files.createDirectories(temp.resolve("seed/ByteHole")), folder = Files.createDirectories(seedDir.resolve("pack"));
        byte[] film = new byte[24 << 20];
        new Random(3).nextBytes(film);
        Files.write(folder.resolve("a-film.mkv"), film);
        Files.write(folder.resolve("z-setup.exe"), new byte[9 << 20]);
        Path torrent = temp.resolve("pack.torrent");
        Files.write(torrent, new TorrentBuilder().path(folder.toFile()).setPrivate(true).generate().entry().bencode());

        Config seedConfig = config("c", seedDir), config = config("d", temp.resolve("got/ByteHole"));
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
            assertEquals(-1, Files.mismatch(folder.resolve("a-film.mkv"), temp.resolve("got/ByteHole/Videos/pack/a-film.mkv")));
            assertFalse(Files.exists(temp.resolve("got/ByteHole/Videos/pack/z-setup.exe")));
        }
    }

    @Test
    void aBigDownloadIsClaimedInFullAlsoFromAMagnetLink() throws Exception {
        long before = TorrentEngine.bigFileBytes;
        TorrentEngine.bigFileBytes = 8 << 20;
        Path seedDir = Files.createDirectories(temp.resolve("seed/ByteHole"));
        byte[] content = new byte[40 << 20];
        new Random(5).nextBytes(content);
        Files.write(seedDir.resolve("huge.bin"), content);
        Path torrent = temp.resolve("huge.torrent");
        Files.write(torrent, new TorrentBuilder().path(seedDir.resolve("huge.bin").toFile()).generate().entry().bencode());
        Config seedConfig = offline("e", seedDir), fileConfig = offline("f", temp.resolve("file/ByteHole")), magnetConfig = offline("g", temp.resolve("magnet/ByteHole"));
        try (TorrentEngine seeder = new TorrentEngine(Home.at(temp.resolve("e")), seedConfig);
             TorrentEngine byFile = new TorrentEngine(Home.at(temp.resolve("f")), fileConfig);
             TorrentEngine byMagnet = new TorrentEngine(Home.at(temp.resolve("g")), magnetConfig)) {
            seeder.addFile(torrent, false);
            await(seeder, t -> t.phase() == Phase.SEEDING);
            byFile.addFile(torrent, false);
            byMagnet.addMagnet(magnet(torrent) + "&tr=http://127.0.0.1:9/announce", false);
            for (TorrentEngine engine : new TorrentEngine[] {byFile, byMagnet}) {
                await(engine, t -> true);
                long deadline = System.nanoTime() + 60_000_000_000L;
                while (engine.view().torrents().stream().noneMatch(t -> t.phase() == Phase.SEEDING) && System.nanoTime() < deadline) {
                    // A magnet link is added again once its file list is known, which drops its peers.
                    engine.view().torrents().stream().findFirst().ifPresent(t -> engine.connectPeer(t.id(), "127.0.0.1", seedConfig.listenPort()));
                    Thread.sleep(500);
                }
                await(engine, t -> t.phase() == Phase.SEEDING);
            }
        } finally {
            TorrentEngine.bigFileBytes = before;
        }
        for (String name : new String[] {"f", "g"}) {
            assertEquals(-1, Files.mismatch(seedDir.resolve("huge.bin"), temp.resolve(name.equals("f") ? "file/ByteHole" : "magnet/ByteHole").resolve("huge.bin")));
            try (var saved = Files.list(temp.resolve(name).resolve("torrents"))) {
                Path resume = saved.filter(p -> p.toString().endsWith(".resume")).findFirst().orElseThrow();
                assertTrue(new String(Files.readAllBytes(resume), java.nio.charset.StandardCharsets.ISO_8859_1).contains("10:allocation8:allocate"), name);
            }
        }
    }

    @Test
    void repairsAFileInTheMiddleOfADownloadAndCarriesOn() throws Exception {
        Path seedDir = Files.createDirectories(temp.resolve("seed/ByteHole"));
        byte[] content = new byte[400 << 20];
        new Random(9).nextBytes(content);
        Files.write(seedDir.resolve("huge.bin"), content);
        Path torrent = temp.resolve("huge.torrent");
        Files.write(torrent, new TorrentBuilder().path(seedDir.resolve("huge.bin").toFile()).setPrivate(true).generate().entry().bencode());
        Config seedConfig = config("h", seedDir), config = config("i", temp.resolve("got/ByteHole"));
        try (TorrentEngine seeder = new TorrentEngine(Home.at(temp.resolve("h")), seedConfig);
             TorrentEngine leecher = new TorrentEngine(Home.at(temp.resolve("i")), config)) {
            seeder.addFile(torrent, false);
            String id = await(seeder, t -> t.phase() == Phase.SEEDING).id();
            leecher.addFile(torrent, false);
            await(leecher, t -> true);
            leecher.connectPeer(id, "127.0.0.1", seedConfig.listenPort());
            long held = await(leecher, t -> t.done() > 0).done();
            leecher.rebuild(id, "huge.bin");
            assertTrue(held < content.length, "the download must still be under way");
            String notice = "";
            for (int i = 0; i < 600 && !notice.startsWith("The file is repaired"); i++) {
                Thread.sleep(50);
                notice = java.util.Objects.requireNonNullElse(leecher.pollNotice(), "");
            }
            assertEquals("The file is repaired. The download carries on.", notice);
            TorrentView after = await(leecher, t -> t.phase() != Phase.REBUILDING);
            assertTrue(after.done() >= held, "nothing is lost");
            assertEquals(content.length, Files.size(temp.resolve("got/ByteHole/huge.bin")));
            await(leecher, t -> t.phase() == Phase.DOWNLOADING || t.phase() == Phase.SEEDING);
            leecher.connectPeer(id, "127.0.0.1", seedConfig.listenPort());
            await(leecher, t -> t.phase() == Phase.SEEDING);
            assertEquals(-1, Files.mismatch(seedDir.resolve("huge.bin"), temp.resolve("got/ByteHole/huge.bin")));
            assertFalse(Files.exists(temp.resolve("got/ByteHole/huge.bin" + Rebuild.SUFFIX)));
        }
    }

    @Test
    void movesADownloadToTheNewFolderWithoutTouchingWhatIsThere() throws Exception {
        Path seedDir = Files.createDirectories(temp.resolve("seed/ByteHole")), folder = Files.createDirectories(seedDir.resolve("pack"));
        byte[] content = new byte[300 << 20];
        new Random(11).nextBytes(content);
        Files.write(folder.resolve("big.bin"), content);
        Files.writeString(folder.resolve("note.txt"), "hello".repeat(50_000));
        // Another file system, as another drive would be.
        Path torrent = temp.resolve("pack.torrent"), old = temp.resolve("old/ByteHole"), fresh = Files.createTempDirectory(Path.of("/dev/shm"), "bytehole");
        Files.write(torrent, new TorrentBuilder().path(folder.toFile()).setPrivate(true).generate().entry().bencode());
        Path others = Files.createDirectories(fresh.resolve("ByteHole/pack")).resolve("big.bin");
        Files.writeString(others, "from another torrent app");
        Config seedConfig = config("k", seedDir), config = config("l", old);
        try (TorrentEngine seeder = new TorrentEngine(Home.at(temp.resolve("k")), seedConfig);
             TorrentEngine leecher = new TorrentEngine(Home.at(temp.resolve("l")), config)) {
            seeder.addFile(torrent, false);
            String id = await(seeder, t -> t.phase() == Phase.SEEDING).id();
            leecher.addFile(torrent, false);
            await(leecher, t -> true);
            leecher.connectPeer(id, "127.0.0.1", seedConfig.listenPort());
            await(leecher, t -> t.done() > 0);
            Files.writeString(old.resolve("pack/mine.txt"), "not part of the torrent");
            config.downloadDir(fresh);
            leecher.relocate(id);
            Path now = fresh.resolve("ByteHole/Moved 1");
            await(leecher, t -> Path.of(t.saveDir()).equals(now) && t.done() > 0 && t.extra().oldCopy() != null);
            assertTrue(Files.exists(old.resolve("pack/big.bin")), "the original stays until the user says so");
            leecher.connectPeer(id, "127.0.0.1", seedConfig.listenPort());
            await(leecher, t -> t.phase() == Phase.SEEDING && t.progress() == 1);
            assertEquals(-1, Files.mismatch(folder.resolve("big.bin"), now.resolve("pack/big.bin")));
            assertEquals("from another torrent app", Files.readString(others));

            leecher.deleteOldCopy(id);
            await(leecher, t -> t.extra().oldCopy() == null);
            assertFalse(Files.exists(old.resolve("pack/big.bin")));
            assertTrue(Files.exists(old.resolve("pack/mine.txt")));
            assertTrue(Files.exists(now.resolve("pack/big.bin")));
        } finally {
            try (var files = Files.walk(fresh)) {
                for (Path path : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    @Test
    void aRunningDownloadFollowsTheFolderAndIsWrittenNowhereElse() throws Exception {
        Path seedDir = Files.createDirectories(temp.resolve("seed/ByteHole")), folder = Files.createDirectories(seedDir.resolve("pack"));
        byte[] content = new byte[40 << 20];
        new Random(12).nextBytes(content);
        Files.write(folder.resolve("big.bin"), content);
        Path torrent = temp.resolve("pack.torrent"), chosen = temp.resolve("chosen");
        Files.write(torrent, new TorrentBuilder().path(folder.toFile()).setPrivate(true).generate().entry().bencode());
        // The first peer only has half, so the download is sure to be under way when the folder changes.
        Path halfDir = temp.resolve("half/ByteHole");
        Files.write(Files.createDirectories(halfDir.resolve("pack")).resolve("big.bin"), java.util.Arrays.copyOf(java.util.Arrays.copyOf(content, content.length / 2), content.length));
        Config halfConfig = config("h", halfDir), seedConfig = config("m", seedDir), config = config("n", temp.resolve("first"));
        try (TorrentEngine half = new TorrentEngine(Home.at(temp.resolve("h")), halfConfig);
             TorrentEngine seeder = new TorrentEngine(Home.at(temp.resolve("m")), seedConfig);
             TorrentEngine leecher = new TorrentEngine(Home.at(temp.resolve("n")), config)) {
            seeder.addFile(torrent, false);
            String id = await(seeder, t -> t.phase() == Phase.SEEDING).id();
            half.addFile(torrent, false);
            await(half, t -> t.done() > 0 && t.phase() == Phase.DOWNLOADING);
            leecher.addFile(torrent, false);
            await(leecher, t -> t.saveDir().equals(temp.resolve("first/ByteHole").toString()));
            leecher.connectPeer(id, "127.0.0.1", halfConfig.listenPort());
            long held = await(leecher, t -> t.done() > 0).done();
            leecher.pause(id);
            assertTrue(await(leecher, t -> t.phase() == Phase.PAUSED).done() < content.length, "the download must still be under way");
            config.downloadDir(chosen);
            leecher.resume(id);
            TorrentView moved = await(leecher, t -> t.saveDir().equals(chosen.resolve("ByteHole").toString()) && t.done() > 0);
            assertTrue(moved.done() >= held, "nothing is lost");
            assertFalse(Files.exists(temp.resolve("first/ByteHole/pack")));
            leecher.connectPeer(id, "127.0.0.1", seedConfig.listenPort());
            await(leecher, t -> t.phase() == Phase.SEEDING);
            assertEquals(-1, Files.mismatch(folder.resolve("big.bin"), chosen.resolve("ByteHole/pack/big.bin")));
            assertFalse(Files.exists(temp.resolve("first/ByteHole/pack")));
        }
    }

    @Test
    void aFinishedAndPausedDownloadIsMovedOnRequestAndStaysAsItWas() throws Exception {
        Path old = Files.createDirectories(temp.resolve("old/ByteHole")), folder = Files.createDirectories(old.resolve("pack"));
        byte[] content = new byte[40 << 20];
        new Random(13).nextBytes(content);
        Files.write(folder.resolve("big.bin"), content);
        Path torrent = temp.resolve("pack.torrent"), otherDrive = Files.createTempDirectory(Path.of("/dev/shm"), "bytehole"), sameDrive = temp.resolve("same");
        Files.write(torrent, new TorrentBuilder().path(folder.toFile()).setPrivate(true).generate().entry().bencode());
        Config config = config("o", old);
        try (TorrentEngine engine = new TorrentEngine(Home.at(temp.resolve("o")), config)) {
            engine.addFile(torrent, false);
            String id = await(engine, t -> t.phase() == Phase.SEEDING && !t.extra().outside()).id();
            engine.pause(id);
            await(engine, t -> t.phase() == Phase.DONE);

            config.downloadDir(otherDrive);
            await(engine, t -> t.extra().outside());
            engine.relocate(id);
            Path copied = otherDrive.resolve("ByteHole");
            TorrentView moved = await(engine, t -> t.saveDir().equals(copied.toString()) && t.extra().oldCopy() != null);
            assertEquals(1, moved.progress());
            await(engine, t -> t.phase() == Phase.DONE && !t.extra().outside());
            assertArrayEquals(content, Files.readAllBytes(copied.resolve("pack/big.bin")));
            engine.deleteOldCopy(id);
            await(engine, t -> t.extra().oldCopy() == null);
            assertFalse(Files.exists(folder));

            engine.resume(id);
            await(engine, t -> t.phase() == Phase.SEEDING);
            config.downloadDir(sameDrive);
            await(engine, t -> t.extra().outside());
            engine.relocate(id);
            await(engine, t -> t.saveDir().equals(sameDrive.resolve("ByteHole").toString()) && t.phase() == Phase.SEEDING);
            assertArrayEquals(content, Files.readAllBytes(sameDrive.resolve("ByteHole/pack/big.bin")));
        } finally {
            try (var files = Files.walk(otherDrive)) {
                for (Path path : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    @Test
    void skipsAndTakesSeveralFilesAtOnceAndGivesTheMagnetLink() throws Exception {
        Path folder = Files.createDirectories(temp.resolve("seed/ByteHole/pack"));
        Files.write(folder.resolve("a-film.mkv"), new byte[3 << 20]);
        Files.write(folder.resolve("b-notes.txt"), new byte[1 << 20]);
        Files.write(folder.resolve("c-cover.jpg"), new byte[1 << 20]);
        Path torrent = temp.resolve("pack.torrent");
        Files.write(torrent, new TorrentBuilder().path(folder.toFile()).setPrivate(true).generate().entry().bencode());
        try (TorrentEngine engine = new TorrentEngine(Home.at(temp.resolve("p")), config("p", temp.resolve("seed/ByteHole")))) {
            engine.addFile(torrent, false);
            TorrentView all = await(engine, t -> t.phase() == Phase.SEEDING);
            assertEquals(3, engine.files(all.id()).size());
            assertTrue(all.extra().playable() != null && all.extra().playable().endsWith("a-film.mkv"), all.extra().playable());

            engine.setFilesWanted(all.id(), java.util.Set.of(0, 2, 9), false);
            await(engine, t -> t.extra().playable() == null);
            assertEquals(java.util.List.of(false, true, false), engine.files(all.id()).stream().map(TorrentView.FileView::wanted).toList());

            engine.setFilesWanted(all.id(), java.util.Set.of(0, 2), true);
            await(engine, t -> t.extra().playable() != null);
            assertTrue(engine.files(all.id()).stream().allMatch(TorrentView.FileView::wanted));

            assertTrue(engine.magnet(all.id()).startsWith("magnet:?xt=urn:bt") && engine.magnet(all.id()).contains("dn=pack"), engine.magnet(all.id()));
            assertEquals("", engine.magnet("no such download"));
        }
    }

    @Test
    void aTestHoldsTransfersAndLetsThemGoAgain() throws Exception {
        try (TorrentEngine engine = new TorrentEngine(Home.at(temp.resolve("j")), config("j", temp))) {
            engine.quiet(true);
            awaitCap(engine, 8 << 10);
            engine.quiet(false);
            awaitCap(engine, 0);
        }
    }

    private static String magnet(Path torrent) throws Exception {
        return org.libtorrent4j.swig.libtorrent.make_magnet_uri(org.libtorrent4j.swig.add_torrent_params.load_torrent_buffer(
                org.libtorrent4j.Vectors.bytes2byte_vector(Files.readAllBytes(torrent)), new org.libtorrent4j.swig.error_code()));
    }

    private static void awaitCap(TorrentEngine engine, int cap) throws InterruptedException {
        for (int i = 0; i < 100 && engine.view().uploadCap() != cap; i++) Thread.sleep(50);
        assertEquals(cap, engine.view().uploadCap());
    }

    /** For torrents that are not private: keeps the test off public trackers and the DHT. */
    private Config offline(String name, Path downloads) throws Exception {
        Config config = config(name, downloads);
        for (String on : new String[] {"extraTrackers", "dht", "lsd", "portMapping"}) app.bytehole.core.Settings.set(config, on, "false");
        return config;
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
