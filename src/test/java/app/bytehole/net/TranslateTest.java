package app.bytehole.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TranslateTest {
    @Test
    void fallsBackToTheOriginalTitleWhenTranslationFails() {
        Translate translate = new Translate((texts, target) -> {
            throw new IOException("Google is unavailable");
        });
        translate.translateNow(List.of("Война и мир"));
        assertEquals("Война и мир", translate.shown("Война и мир"));
    }

    @Test
    void translatesTitlesWithNoApiKeyAndCachesTheResult() {
        AtomicInteger calls = new AtomicInteger();
        Translate translate = new Translate((texts, target) -> {
            calls.incrementAndGet();
            assertEquals("en", target);
            return texts.stream().map(t -> "War and Peace").toList();
        });
        translate.translateNow(List.of("Война и мир"));
        assertEquals("War and Peace", translate.shown("Война и мир"));
        translate.translateNow(List.of("Война и мир"));
        assertEquals(1, calls.get());
    }

    @Test
    void doesNotTranslateMagnetsHashesOrFilePaths() {
        List<String> asked = new ArrayList<>();
        Translate translate = new Translate((texts, target) -> {
            asked.addAll(texts);
            return texts;
        });
        String magnet = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567";
        String hash = "0123456789abcdef0123456789abcdef01234567";
        String path = "C:\\Downloads\\film.mkv";
        translate.translateNow(List.of(magnet, hash, path, "Фильм"));
        assertEquals(List.of("Фильм"), asked);
        assertEquals(magnet, translate.shown(magnet));
        assertEquals(hash, translate.shown(hash));
        assertEquals(path, translate.shown(path));
        assertTrue(Translate.skip(magnet));
        assertTrue(Translate.skip(hash));
        assertTrue(Translate.skip(path));
        assertFalse(Translate.skip("Фильм"));
    }

    @Test
    void readsGoogleTranslateAnswers() throws IOException {
        List<String> titles = Translate.read("[[\"War and Peace\",\"ru\"],[\"Dune\",\"bg\"]]", 2);
        assertEquals(List.of("War and Peace", "Dune"), titles);
    }
}
