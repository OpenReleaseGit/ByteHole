package app.bytehole.dht;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import app.bytehole.core.Config;
import app.bytehole.core.Home;
import app.bytehole.core.Settings;
import app.bytehole.engine.TorrentEngine;
import app.bytehole.engine.TorrentView.Phase;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.TorrentBuilder;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.swig.settings_pack.bool_types;
import org.libtorrent4j.swig.settings_pack.int_types;
import org.libtorrent4j.swig.settings_pack.string_types;
import org.libtorrent4j.swig.string_int_pair;

/**
 * A real engine shares a small torrent over loopback and the crawler is pointed at it. There is no DHT on loopback, so
 * this covers what happens once a torrent is known: the description is fetched and nothing else.
 */
class CrawlerTest {
    @TempDir Path temp;

    @Test
    void fetchesTheDescriptionAndNotOneByteOfTheFiles() throws Exception {
        Path seedDir = Files.createDirectories(temp.resolve("seed/ByteHole")), folder = Files.createDirectories(seedDir.resolve("Holiday.Film.2019.1080p"));
        byte[] film = new byte[3 << 20];
        new Random(5).nextBytes(film);
        Files.write(folder.resolve("holiday.film.mkv"), film);
        Files.writeString(Files.createDirectories(folder.resolve("Subs")).resolve("english.srt"), "1\n00:00:01,000 --> 00:00:02,000\nHello\n".repeat(400));
        Path torrent = temp.resolve("film.torrent");
        Files.write(torrent, new TorrentBuilder().path(folder.toFile()).generate().entry().bencode());
        String hash = new TorrentInfo(torrent.toFile()).infoHash().toHex();

        Config seedConfig = new Config(Home.at(temp.resolve("a")).config());
        seedConfig.downloadDir(seedDir);
        seedConfig.guardUplink(false);
        // The torrent is not private, as the ones on the DHT are not, so everything that would reach outside is switched off.
        for (String key : List.of("extraTrackers", "dht", "lsd", "portMapping")) Settings.set(seedConfig, key, "false");

        Config config = new Config(Files.createDirectories(temp.resolve("b")).resolve("settings.properties"));
        Settings.set(config, "portMapping", "false");
        Path dir = temp.resolve("b/dht");
        List<Index.Torrent> found = new CopyOnWriteArrayList<>();
        Harvest harvest = new Harvest(System::currentTimeMillis, h -> false);
        Crawler crawler = new Crawler(dir, config, freePort(), harvest, found::add);

        try (TorrentEngine seeder = new TorrentEngine(Home.at(temp.resolve("a")), seedConfig); Index index = new Index(dir.resolve("index.db"))) {
            seeder.addFile(torrent, false);
            await(() -> !seeder.view().torrents().isEmpty() && seeder.view().torrents().getFirst().phase() == Phase.SEEDING);

            crawler.open(new Pause.Bound("127.0.0.1:" + freePort(), ""));
            try {
                assertTrue(crawler.isOpen());
                assertTrue(harvest.offer(hash, "127.0.0.1:" + seedConfig.listenPort(), Harvest.Heard.ANNOUNCED));
                await(() -> {
                    crawler.tick(240);
                    return !found.isEmpty();
                });

                Index.Torrent got = found.getFirst();
                assertEquals(hash, got.hash());
                assertEquals("Holiday.Film.2019.1080p", got.name());
                assertEquals(List.of("Holiday.Film.2019.1080p/Subs/english.srt", "Holiday.Film.2019.1080p/holiday.film.mkv"), got.files().stream().sorted().toList());
                assertEquals(film.length + Files.size(folder.resolve("Subs/english.srt")), got.size());

                index.add(got);
                index.flush();
                assertEquals(hash, index.search("holiday film", 10).getFirst().hash());
                assertEquals(hash, index.search("english srt", 10).getFirst().hash());

                // Long enough for a piece to arrive, had one been asked for.
                for (int i = 0; i < 3; i++) {
                    Thread.sleep(400);
                    crawler.tick(240);
                }
                await(() -> {
                    crawler.tick(240);
                    return crawler.fetching() == 0 && harvest.fetching() == 0;
                });
                assertEquals(0, crawler.payloadBytes(), "no content was downloaded");
                assertEquals(0, seeder.view().torrents().getFirst().extra().uploaded(), "and the other side sent none");
                assertEquals(1, found.size());
                assertFalse(harvest.offer(hash, null, Harvest.Heard.SAMPLED), "a fetched torrent is not fetched again");
            } finally {
                crawler.close();
            }
            assertFalse(crawler.isOpen());
            try (Stream<Path> left = Files.exists(dir.resolve("scratch")) ? Files.walk(dir.resolve("scratch")) : Stream.empty()) {
                assertEquals(List.of(), left.filter(Files::isRegularFile).toList(), "nothing was written to disk");
            }
            assertTrue(Files.size(dir.resolve("session.state")) > 0, "what it knows of the DHT is kept for next time");
        }
    }

    /**
     * A DHT of three on this machine's own network address, closed to the real one: a plain libtorrent session that has
     * a torrent and announces it, a crawler that hears the announcement, and a second crawler that knows nothing but the
     * first and has to find the torrent by asking it for a sample.
     */
    @Test
    void findsATorrentByHearingItAnnouncedAndBySamplingAnotherNode() throws Exception {
        String lan = lanAddress();
        assumeTrue(lan != null, "needs a network address other than loopback: libtorrent runs no DHT there");

        Path folder = Files.createDirectories(temp.resolve("seed/Field.Recordings.2021.FLAC"));
        byte[] audio = new byte[1 << 20];
        new Random(11).nextBytes(audio);
        Files.write(folder.resolve("01.dawn.chorus.flac"), audio);
        Files.writeString(folder.resolve("notes.txt"), "Recorded at the lake.\n".repeat(200));
        TorrentInfo info = new TorrentInfo(new TorrentBuilder().path(folder.toFile()).generate().entry().bencode());
        String hash = info.infoHash().toHex();

        Config config = new Config(Files.createDirectories(temp.resolve("b")).resolve("settings.properties"));
        Settings.set(config, "portMapping", "false");
        int seedPort = freePort(), firstPort = freePort(), secondPort = freePort();
        List<Index.Torrent> heardOf = new CopyOnWriteArrayList<>(), sampled = new CopyOnWriteArrayList<>();
        List<Harvest.Heard> firstHeard = new CopyOnWriteArrayList<>(), secondHeard = new CopyOnWriteArrayList<>();
        Harvest firstHarvest = noting(hash, firstHeard), secondHarvest = noting(hash, secondHeard);
        Crawler first = new Crawler(temp.resolve("b/first"), config, firstPort, firstHarvest, heardOf::add, settings -> closed(settings, ""));
        Crawler second = new Crawler(temp.resolve("b/second"), config, secondPort, secondHarvest, sampled::add, settings -> closed(settings, lan + ":" + firstPort));
        SessionManager seeder = new SessionManager(false);
        try {
            SettingsPack alone = SettingsPack.defaultSettings();
            alone.listenInterfaces(lan + ":" + seedPort);
            closed(alone, "");
            alone.setBoolean(bool_types.enable_dht.swigValue(), true);
            for (bool_types off : List.of(bool_types.enable_lsd, bool_types.enable_upnp, bool_types.enable_natpmp)) alone.setBoolean(off.swigValue(), false);
            seeder.start(new SessionParams(alone));
            // The torrent keeps off the DHT by itself, so the one announcement below is all anyone hears of it.
            seeder.download(info, temp.resolve("seed").toFile(), null, null, null, TorrentFlags.DISABLE_DHT.or_(TorrentFlags.DISABLE_LSD));
            await(() -> seeder.find(info.infoHash()) != null && seeder.find(info.infoHash()).status().isSeeding());

            first.open(new Pause.Bound(lan + ":" + firstPort, ""));
            seeder.swig().add_dht_node(new string_int_pair(lan, firstPort));
            int[] turns = {0};
            await(() -> {
                first.tick(240);
                // Repeated because an announcement only goes out once the seeder's DHT has met the crawler.
                if (turns[0]++ % 10 == 5) seeder.swig().dht_announce_ex(info.infoHash().swig(), seedPort);
                return !heardOf.isEmpty();
            });
            assertTrue(firstHeard.contains(Harvest.Heard.ANNOUNCED), "heard as " + firstHeard);
            assertEquals("Field.Recordings.2021.FLAC", heardOf.getFirst().name());

            second.open(new Pause.Bound(lan + ":" + secondPort, ""));
            await(() -> {
                first.tick(240);
                second.tick(240);
                return !sampled.isEmpty();
            });
            assertEquals(List.of(Harvest.Heard.SAMPLED), secondHeard.stream().distinct().toList(), "nobody told it: it asked for a sample");
            Index.Torrent got = sampled.getFirst();
            assertEquals(hash, got.hash());
            assertEquals("Field.Recordings.2021.FLAC", got.name());
            assertEquals(List.of("Field.Recordings.2021.FLAC/01.dawn.chorus.flac", "Field.Recordings.2021.FLAC/notes.txt"), got.files().stream().sorted().toList());

            for (int i = 0; i < 5; i++) {
                Thread.sleep(200);
                first.tick(240);
                second.tick(240);
            }
            assertEquals(0, first.payloadBytes() + second.payloadBytes(), "no content was downloaded");
            assertEquals(0, seeder.find(info.infoHash()).status().totalPayloadUpload(), "and the other side sent none");
        } finally {
            second.close();
            first.close();
            seeder.stop();
        }
    }

    /**
     * Keeps a session to the nodes named here. All three share one address, and a node stops listening to an address
     * that sends it more than a few messages a second, so that limit is lifted as well.
     */
    private static void closed(SettingsPack settings, String routers) {
        settings.setString(string_types.dht_bootstrap_nodes.swigValue(), routers);
        settings.setInteger(int_types.dht_block_ratelimit.swigValue(), 10_000);
    }

    private static Harvest noting(String hash, List<Harvest.Heard> heard) {
        return new Harvest(System::currentTimeMillis, h -> false) {
            @Override
            synchronized boolean offer(String offered, String peer, Heard how) {
                if (offered.equals(hash)) heard.add(how);
                return super.offer(offered, peer, how);
            }
        };
    }

    private static String lanAddress() throws Exception {
        for (NetworkInterface each : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!each.isUp() || each.isLoopback()) continue;
            for (InetAddress address : Collections.list(each.getInetAddresses())) {
                if (address instanceof Inet4Address && address.isSiteLocalAddress()) return address.getHostAddress();
            }
        }
        return null;
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out");
    }
}
