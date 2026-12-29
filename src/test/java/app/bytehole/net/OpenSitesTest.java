package app.bytehole.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.net.Search.Result;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Reads answers laid out as the real sites lay them out; the sites themselves are not asked. */
class OpenSitesTest {
    @Test
    void readsModelsFromHuggingFace() throws Exception {
        List<Result> found = OpenModels.readFace("HF", """
                [{"id":"aitorrent/dolphin-2.9.3-qwen2-0.5b-GGUF-torrent","lastModified":"2024-06-16T14:09:48.000Z","downloads":0,"tags":["torrent","license:apache-2.0"],
                "siblings":[{"rfilename":"README.md"},{"rfilename":"dolphin-2.9.3-qwen2-0.5b.Q8_0.gguf.torrent"}]}]""");
        assertEquals(1, found.size());
        Result r = found.getFirst();
        assertEquals("dolphin-2.9.3-qwen2-0.5b.Q8_0", r.title());
        assertEquals("https://huggingface.co/aitorrent/dolphin-2.9.3-qwen2-0.5b-GGUF-torrent/resolve/main/dolphin-2.9.3-qwen2-0.5b.Q8_0.gguf.torrent", r.link());
        assertEquals("https://huggingface.co/aitorrent/dolphin-2.9.3-qwen2-0.5b-GGUF-torrent", r.page());
        assertEquals("apache-2.0", r.license());
        assertEquals(2024, r.year());
    }

    @Test
    void readsModelsFromLlamaTor() throws Exception {
        List<Result> found = OpenModels.readTree("LlamaTor", """
                {"truncated":false,"tree":[{"path":"README.md"},{"path":"torrents"},{"path":"torrents/TheBloke_CodeLlama-13B-GGUF.torrent"}]}""");
        assertEquals(1, found.size());
        assertEquals("CodeLlama-13B-GGUF (TheBloke)", found.getFirst().title());
        assertEquals("https://raw.githubusercontent.com/Nondzu/LlamaTor/torrents/torrents/TheBloke_CodeLlama-13B-GGUF.torrent", found.getFirst().link());
        assertEquals("https://huggingface.co/TheBloke/CodeLlama-13B-GGUF", found.getFirst().page());
    }

    @Test
    void readsPublicDomainFilms() throws Exception {
        List<Result> films = PublicDomainFilms.readList("""
                <a href="nshowmovie.html?movieid=836"><img src="a.gif"></a><a href="nshowmovie.html?movieid=836">A Bucket of Blood</a>
                <a href="nshowmovie.html?movieid=374">Abilene Town</a><a href="nshowcat.html?category=war">War</a>""".getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of("A Bucket of Blood", "Abilene Town"), films.stream().map(Result::title).toList());
        assertEquals("https://www.publicdomaintorrents.info/nshowmovie.html?movieid=836", films.getFirst().link());
        assertEquals("http://www.publicdomaintorrents.com/bt/btdownload.php?type=torrent&file=Jekyll.avi.torrent", PublicDomainFilms.bestTorrent("""
                <a href="http://www.publicdomaintorrents.com/bt/btdownload.php?type=torrent&file=Jekyll_PSP.MP4.torrent">PSP</a>
                <a href="http://www.publicdomaintorrents.com/bt/btdownload.php?type=torrent&file=Jekyll.mp4.torrent">iPod</a>
                <a href="http://www.publicdomaintorrents.com/bt/btdownload.php?type=torrent&file=Jekyll.avi.torrent">Divx</a>""".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void fetchesAListOnceAndSearchesItHere() throws Exception {
        AtomicInteger loads = new AtomicInteger();
        ShelfProvider shelf = new ShelfProvider("s", "S", "", "ai model", () -> {
            loads.incrementAndGet();
            return OpenModels.readTree("S", "{\"tree\":[{\"path\":\"torrents/A_Mistral-7B.torrent\"},{\"path\":\"torrents/A_Llama.torrent\"}]}");
        }, null);
        assertEquals("Mistral-7B (A)", shelf.search("mistral").getFirst().title());
        assertEquals(2, shelf.search("ai model").size());
        assertTrue(shelf.search("ubuntu").isEmpty());
        assertEquals(1, loads.get());
        assertThrows(IOException.class, () -> new ShelfProvider("e", "E", "", "", List::of, null).search("x"));
    }
}
