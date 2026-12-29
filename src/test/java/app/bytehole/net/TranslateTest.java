package app.bytehole.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Config;
import app.bytehole.core.Settings;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TranslateTest {
    @TempDir Path dir;

    @Test
    void fallsBackToTheOriginalTitleWhenTranslationFails() {
        Config config = keyed();
        Translate translate = new Translate(config, (texts, target, key) -> {
            throw new IOException("Google is unavailable");
        });
        translate.translateNow(List.of("Война и мир"));
        assertEquals("Война и мир", translate.shown("Война и мир"));
    }

    @Test
    void translatesTitlesWhenGoogleAnswersAndCachesTheResult() {
        Config config = keyed();
        AtomicInteger calls = new AtomicInteger();
        Translate translate = new Translate(config, (texts, target, key) -> {
            calls.incrementAndGet();
            assertEquals("en", target);
            assertEquals("test-key", key);
            return texts.stream().map(t -> "War and Peace").toList();
        });
        translate.translateNow(List.of("Война и мир"));
        assertEquals("War and Peace", translate.shown("Война и мир"));
        translate.translateNow(List.of("Война и мир"));
        assertEquals(1, calls.get());
    }

    @Test
    void leavesOriginalTitlesWhenNoApiKeyIsSaved() {
        Config config = new Config(dir.resolve("settings.properties"));
        AtomicInteger calls = new AtomicInteger();
        Translate translate = new Translate(config, (texts, target, key) -> {
            calls.incrementAndGet();
            return List.of("should not run");
        });
        translate.translateNow(List.of("Война и мир"));
        assertEquals(0, calls.get());
        assertEquals("Война и мир", translate.shown("Война и мир"));
    }

    @Test
    void doesNotTranslateMagnetsHashesOrFilePaths() {
        Config config = keyed();
        List<String> asked = new ArrayList<>();
        Translate translate = new Translate(config, (texts, target, key) -> {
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
        List<String> titles = Translate.read("{\"data\":{\"translations\":[{\"translatedText\":\"War and Peace\"},{\"translatedText\":\"Dune\"}]}}", 2);
        assertEquals(List.of("War and Peace", "Dune"), titles);
    }

    private Config keyed() {
        Config config = new Config(dir.resolve("settings.properties"));
        assertTrue(Settings.set(config, "translateKey", "test-key"));
        return config;
    }
}
