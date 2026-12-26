package app.bytehole.net;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.net.Search.Result;
import app.bytehole.net.Search.Type;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ThumbsTest {
    private static final byte[] PNG = new byte[] {
            (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A,
            0, 0, 0, 13, 'I', 'H', 'D', 'R', 0, 0, 0, 32
    };
    private static final byte[] JPEG = new byte[] {
            (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0,
            0, 16, 'J', 'F', 'I', 'F', 0, 1, 1, 0, 0, 1
    };
    private static final byte[] WEBP = new byte[] {
            'R', 'I', 'F', 'F', 24, 0, 0, 0, 'W', 'E', 'B', 'P', 'V', 'P', '8', ' '
    };

    private HttpServer mock;
    private String base;
    private final AtomicInteger apiHits = new AtomicInteger();

    @BeforeEach
    void start() throws IOException {
        apiHits.set(0);
        mock = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        mock.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        mock.createContext("/", x -> {
            String path = x.getRequestURI().getPath();
            String query = String.valueOf(x.getRequestURI().getRawQuery());
            byte[] body;
            String ct = "application/json";
            int code = 200;
            if (path.equals("/img/ok.png")) {
                ct = "image/png";
                body = PNG;
            } else if (path.equals("/img/ok.jpg") || path.equals("/b/id/4242-L.jpg")) {
                ct = "image/jpeg";
                body = JPEG;
            } else if (path.equals("/img/evil.svg")) {
                ct = "image/svg+xml";
                body = "<svg xmlns='http://www.w3.org/2000/svg'><script>alert(1)</script></svg>".getBytes(StandardCharsets.UTF_8);
            } else if (path.equals("/img/fake.jpg")) {
                ct = "image/jpeg";
                body = "<html>not an image at all</html>".getBytes(StandardCharsets.UTF_8);
            } else if (path.equals("/img/huge.png")) {
                ct = "image/png";
                body = new byte[Thumbs.MAX_BYTES + 64];
                System.arraycopy(PNG, 0, body, 0, PNG.length);
            } else if (path.equals("/search")) {
                apiHits.incrementAndGet();
                if (query.contains("The+Matrix") || query.contains("The%20Matrix")) {
                    body = ("{\"results\":[{\"trackName\":\"The Matrix\",\"releaseDate\":\"1999-03-31T00:00:00Z\",\"artworkUrl100\":\"" + base + "/img/ok.jpg\"}]}").getBytes(StandardCharsets.UTF_8);
                } else if (query.contains("Rumours")) {
                    body = ("{\"results\":[{\"artistName\":\"Fleetwood Mac\",\"collectionName\":\"Rumours\",\"releaseDate\":\"1977-02-04T00:00:00Z\",\"artworkUrl100\":\"" + base + "/img/ok.png\"}]}").getBytes(StandardCharsets.UTF_8);
                } else {
                    body = ("{\"results\":[{\"trackName\":\"Totally Unrelated Movie\",\"releaseDate\":\"2020-01-01T00:00:00Z\",\"artworkUrl100\":\"" + base + "/img/ok.jpg\"}]}").getBytes(StandardCharsets.UTF_8);
                }
            } else if (path.equals("/search/shows")) {
                apiHits.incrementAndGet();
                if (query.contains("Breaking")) {
                    body = ("[{" + "\"show\":{\"name\":\"Breaking Bad\",\"premiered\":\"2008-01-20\",\"image\":{\"original\":\"" + base + "/img/ok.jpg\"}}}]").getBytes(StandardCharsets.UTF_8);
                } else {
                    body = "[]".getBytes(StandardCharsets.UTF_8);
                }
            } else if (path.equals("/search.json")) {
                apiHits.incrementAndGet();
                body = "{\"docs\":[{\"title\":\"Dune\",\"author_name\":[\"Frank Herbert\"],\"first_publish_year\":1965,\"cover_i\":4242}]}".getBytes(StandardCharsets.UTF_8);
            } else if (path.equals("/api/storesearch/")) {
                apiHits.incrementAndGet();
                body = ("{\"items\":[{\"name\":\"Cyberpunk 2077\",\"tiny_image\":\"" + base + "/img/ok.png\"}]}").getBytes(StandardCharsets.UTF_8);
            } else {
                code = 404;
                ct = "text/plain";
                body = "not found".getBytes(StandardCharsets.UTF_8);
            }
            x.getResponseHeaders().set("Content-Type", ct);
            x.sendResponseHeaders(code, body.length);
            x.getResponseBody().write(body);
            x.close();
        });
        mock.start();
        base = "http://127.0.0.1:" + mock.getAddress().getPort();
    }

    @AfterEach
    void stop() { mock.stop(0); }

    private Thumbs thumbs(Thumbs.SameSiteFetcher sameSite) {
        return new Thumbs(new Thumbs.Endpoints(base, base, base, base, base), sameSite);
    }

    @Test
    void validatesRasterMimeAndMagicBytesAndRejectsSvgAndOversize() throws Exception {
        assertEquals("image/png", Thumbs.validImageType("image/png", PNG));
        assertEquals("image/jpeg", Thumbs.validImageType("image/jpeg; charset=binary", JPEG));
        assertEquals("image/webp", Thumbs.validImageType("image/webp", WEBP));
        assertNull(Thumbs.validImageType("image/svg+xml", "<svg xmlns='http://www.w3.org/2000/svg'/>".getBytes(StandardCharsets.UTF_8)));
        assertNull(Thumbs.validImageType("image/jpeg", PNG), "declared MIME must match magic bytes");
        assertNull(Thumbs.validImageType("image/jpeg", "<html>fake</html>".getBytes(StandardCharsets.UTF_8)));

        Thumbs t = thumbs(null);
        Result svg = new Result("Test", 1, 1, 1, "S", "magnet:?a", Type.OTHER, "", "", 0, -1, "", base + "/img/evil.svg");
        assertNull(t.get(svg));
        Result fake = new Result("Test", 1, 1, 1, "S", "magnet:?a", Type.OTHER, "", "", 0, -1, "", base + "/img/fake.jpg");
        assertNull(t.get(fake));
        Result huge = new Result("Test", 1, 1, 1, "S", "magnet:?a", Type.OTHER, "", "", 0, -1, "", base + "/img/huge.png");
        assertNull(t.get(huge));

        Result valid = new Result("Test", 1, 1, 1, "S", "magnet:?a", Type.OTHER, "", "", 0, -1, "", base + "/img/ok.png");
        Thumbs.Image img = t.get(valid);
        assertNotNull(img);
        assertEquals("image/png", img.contentType());
        assertArrayEquals(PNG, img.bytes());
    }

    @Test
    void skipsInternetArchivePlaceholders() {
        URI req = URI.create("https://archive.org/services/img/some-item");
        assertTrue(Thumbs.isInternetArchivePlaceholder(req, URI.create("https://archive.org/images/notfound.png"), new byte[2000]));
        assertTrue(Thumbs.isInternetArchivePlaceholder(req, req, new byte[120]));
        assertFalse(Thumbs.isInternetArchivePlaceholder(req, URI.create("https://ia800100.us.archive.org/1/items/x/__ia_thumb.jpg"), new byte[4000]));
    }

    @Test
    void cleansTorrentTitlesAndScoresSimilarityAccurately() {
        assertEquals("The Matrix", Thumbs.cleanTitle("The.Matrix.1999.2160p.UHD.BluRay.REMUX", Type.VIDEO, "Movie"));
        assertEquals("2001 A Space Odyssey", Thumbs.cleanTitle("2001.A.Space.Odyssey.1968.2160p.BluRay", Type.VIDEO, "Movie"));
        assertEquals("Breaking Bad", Thumbs.cleanTitle("Breaking.Bad.S01E02.1080p.WEB-DL.x265-GRP", Type.VIDEO, "TV Series"));
        assertEquals("Frieren", Thumbs.cleanTitle("[SubsPlease] Frieren - 01 (1080p) [ABCD1234].mkv", Type.VIDEO, "Anime"));
        assertEquals("Cyberpunk 2077", Thumbs.cleanTitle("Cyberpunk 2077 Ultimate Edition [FitGirl Repack]", Type.GAME, "Windows"));
        assertEquals("Fleetwood Mac - Rumours", Thumbs.cleanTitle("Fleetwood Mac - Rumours (1977) [FLAC]", Type.AUDIO, "Album"));

        assertTrue(Thumbs.titleSimilarity("The Matrix", "The Matrix", 1999, 1999) >= 0.9);
        assertTrue(Thumbs.titleSimilarity("The Matrix", "Totally Unrelated Movie", 1999, 2020) < 0.3);
        assertTrue(Thumbs.titleSimilarity("Dune", "Dune", 2021, 2021) > Thumbs.titleSimilarity("Dune", "Dune", 2021, 1984));
    }

    @Test
    void resolvesExternalArtworkByCategoryAndRejectsMismatches() throws Exception {
        Thumbs t = thumbs(null);

        // Movie -> iTunes
        Result movie = new Result("The.Matrix.1999.2160p.BluRay", 1, 1, 1, "P", "magnet:?m", Type.VIDEO, "Movie", "Movie", 1999, -1, "", "");
        Thumbs.Image mImg = t.get(movie);
        assertNotNull(mImg);
        assertEquals("image/jpeg", mImg.contentType());

        // TV Series -> TVMaze
        Result tv = new Result("Breaking.Bad.S01E01.1080p.WEB-DL", 1, 1, 1, "P", "magnet:?t", Type.VIDEO, "TV Series", "TV Series", 2008, -1, "", "");
        Thumbs.Image tvImg = t.get(tv);
        assertNotNull(tvImg);
        assertEquals("image/jpeg", tvImg.contentType());

        // Music Album -> iTunes
        Result album = new Result("Fleetwood Mac - Rumours (1977) [FLAC]", 1, 1, 1, "P", "magnet:?a", Type.AUDIO, "Album", "Album", 1977, -1, "", "");
        Thumbs.Image aImg = t.get(album);
        assertNotNull(aImg);
        assertEquals("image/png", aImg.contentType());

        // eBook -> Open Library + Covers
        Result book = new Result("Dune Frank Herbert.epub", 1, 1, 1, "P", "magnet:?b", Type.BOOK, "eBook", "eBook", 1965, -1, "", "");
        Thumbs.Image bImg = t.get(book);
        assertNotNull(bImg);
        assertEquals("image/jpeg", bImg.contentType());

        // PC Game -> Steam Store
        Result game = new Result("Cyberpunk 2077 Ultimate Edition [FitGirl Repack]", 1, 1, 1, "P", "magnet:?g", Type.GAME, "PC Game", "Windows", 2020, -1, "", "");
        Thumbs.Image gImg = t.get(game);
        assertNotNull(gImg);
        assertEquals("image/png", gImg.contentType());

        // Mismatched external result is rejected and cached as miss
        int hitsBefore = apiHits.get();
        Result unknown = new Result("Obscure Home Video 2024 1080p", 1, 1, 1, "P", "magnet:?u", Type.VIDEO, "Movie", "Movie", 2024, -1, "", "");
        assertNull(t.get(unknown));
        assertEquals(hitsBefore + 1, apiHits.get());
        assertNull(t.get(unknown));
        assertEquals(hitsBefore + 1, apiHits.get(), "negative lookup result should be cached");

        // Non-eligible OS ISO never touches external APIs
        Result os = new Result("Ubuntu 26.04 Desktop amd64.iso", 1, 1, 1, "U", "magnet:?o", Type.SYSTEM, "Linux OS", "Linux", 2026, -1, "", "");
        assertNull(t.get(os));
        assertEquals(hitsBefore + 1, apiHits.get());
    }

    @Test
    void usesSameSiteFetcherOnlyForProviderImages() throws Exception {
        AtomicInteger sameSiteCalls = new AtomicInteger();
        Thumbs t = thumbs((res, uri) -> {
            sameSiteCalls.incrementAndGet();
            return new Thumbs.Raw(PNG, "image/png", uri);
        });
        Result withProviderImg = new Result("Ubuntu", 1, 1, 1, "Site", "magnet:?s", Type.SYSTEM, "Linux OS", "Linux", 2026, -1, "", base + "/img/private.png");
        Thumbs.Image img = t.get(withProviderImg);
        assertNotNull(img);
        assertEquals(1, sameSiteCalls.get());

        // External artwork lookup never passes provider credentials to sameSiteFetcher
        Result externalOnly = new Result("The.Matrix.1999.2160p.BluRay", 1, 1, 1, "Site", "magnet:?m", Type.VIDEO, "Movie", "Movie", 1999, -1, "", "");
        assertNotNull(t.get(externalOnly));
        assertEquals(1, sameSiteCalls.get());
    }
}
