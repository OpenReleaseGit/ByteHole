package app.bytehole.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.net.Search.Result;
import app.bytehole.net.Search.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ResultFilesTest {
    /** Two files in a folder, written out by hand. */
    private static byte[] torrent() {
        String pieces = "01234567890123456789";
        return ("d4:infod5:filesld6:lengthi700e4:pathl4:docs8:read.txteed6:lengthi300e4:pathl9:setup.exeeee4:name4:pack12:piece lengthi16384e6:pieces20:" + pieces + "ee")
                .getBytes(StandardCharsets.ISO_8859_1);
    }

    private static Result result(String link) {
        return new Result("pack", 1000, 3, 1, "site", link, Type.SOFTWARE, "", "", 0, 0, "", "", "");
    }

    @Test
    void listsTheFilesOfATorrentFile() throws Exception {
        AtomicInteger asked = new AtomicInteger();
        ResultFiles files = new ResultFiles(r -> { asked.incrementAndGet(); return new Web.Reply(torrent(), null); });
        ResultFiles.Listing listing = files.get(result("https://example.org/pack.torrent"));
        assertEquals(List.of(new ResultFiles.Entry("pack/docs/read.txt", 700), new ResultFiles.Entry("pack/setup.exe", 300)), listing.files());
        assertEquals(1000, listing.total());
        assertTrue(listing.toJson().contains("\"name\":\"pack/setup.exe\""), listing.toJson());
        files.get(result("https://example.org/pack.torrent"));
        assertEquals(1, asked.get(), "a list is fetched once");
    }

    @Test
    void asksPeersAboutAMagnetLinkAndSaysWhenNobodyAnswers() throws Exception {
        String magnet = "magnet:?xt=urn:btih:08ada5a7a6183aae1e09d831df6748d566095a10";
        ResultFiles files = new ResultFiles(r -> new Web.Reply(null, r.link()));
        ResultFiles.Listing none = files.get(result(magnet));
        assertTrue(none.files().isEmpty());
        assertFalse(none.note().isBlank());

        files.peek((link, seconds) -> link.equals(magnet) ? torrent() : null);
        assertEquals(2, files.get(result(magnet)).files().size(), "an empty answer is not remembered");
    }

    @Test
    void saysSoWhenTheSiteGivesSomethingElse() throws Exception {
        ResultFiles files = new ResultFiles(r -> new Web.Reply("<html>Sign in</html>".getBytes(StandardCharsets.UTF_8), null));
        ResultFiles.Listing listing = files.get(result("https://example.org/x.torrent"));
        assertTrue(listing.files().isEmpty());
        assertFalse(listing.note().isBlank());
    }
}
