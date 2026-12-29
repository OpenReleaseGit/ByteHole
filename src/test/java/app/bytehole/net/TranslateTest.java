package app.bytehole.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
    void usesTheSelectedSystemLanguageAsTheTarget() {
        AtomicReference<String> language = new AtomicReference<>("es");
        Translate translate = new Translate((texts, target) -> {
            assertEquals("es", target);
            return texts.stream().map(t -> "Guerra y paz").toList();
        }, language::get);
        translate.translateNow(List.of("Война и мир"));
        assertEquals("Guerra y paz", translate.shown("Война и мир"));
        language.set("fr");
        assertEquals("Война и мир", translate.shown("Война и мир"), "a new language must not reuse the old cache entry");
    }

    @Test
    void doesNotTranslateMagnetsHashesFilePathsOrPureNumbers() {
        List<String> asked = new ArrayList<>();
        Translate translate = new Translate((texts, target) -> {
            asked.addAll(texts);
            return texts;
        });
        String magnet = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567";
        String hash = "0123456789abcdef0123456789abcdef01234567";
        String path = "C:\\Downloads\\film.mkv";
        translate.translateNow(List.of(magnet, hash, path, "1080", "Фильм"));
        assertEquals(List.of("Фильм"), asked);
        assertEquals(magnet, translate.shown(magnet));
        assertEquals(hash, translate.shown(hash));
        assertEquals(path, translate.shown(path));
        assertEquals("1080", translate.shown("1080"));
        assertTrue(Translate.skip(magnet));
        assertTrue(Translate.skip(hash));
        assertTrue(Translate.skip(path));
        assertTrue(Translate.skip("1080"));
        assertFalse(Translate.skip("Фильм"));
    }

    @Test
    void skipsAUselessRoundTripWhenTheTextIsAlreadyInTheTargetLanguage() {
        List<String> asked = new ArrayList<>();
        Translate english = new Translate((texts, target) -> {
            asked.addAll(texts);
            return texts;
        }, () -> "en");
        english.translateNow(List.of("Ubuntu Desktop ISO", "Война и мир"));
        assertEquals(List.of("Война и мир"), asked);
        assertTrue(Translate.alreadyIn("Ubuntu Desktop ISO", "en"));
        assertFalse(Translate.alreadyIn("Война и мир", "en"));
        assertTrue(Translate.alreadyIn("Война и мир", "ru"));
    }

    @Test
    void translatesLongDetailsInChunks() {
        AtomicInteger calls = new AtomicInteger();
        Translate translate = new Translate((texts, target) -> {
            calls.incrementAndGet();
            return texts.stream().map(t -> "EN:" + t.substring(0, Math.min(12, t.length()))).toList();
        });
        String details = ("Описание фильма. " + "слово ".repeat(80) + "\n").repeat(8);
        assertTrue(details.length() > Translate.MAX_CHUNK);
        translate.translateNow(List.of(details));
        assertTrue(calls.get() >= 1);
        assertTrue(translate.shown(details).startsWith("EN:"));
        assertFalse(translate.pending(List.of(details)));
    }

    @Test
    void translatesTorrentDetailsIntoTheSelectedLanguage() {
        Translate translate = new Translate((texts, target) -> {
            assertEquals("en", target);
            return texts.stream().map(text -> switch (text) {
                case "Список форумов › Виртуальные инструменты" -> "Forum list › Virtual instruments";
                case "ИЗДАТЕЛЬ" -> "Publisher";
                case "Описание синтезатора" -> "Synthesizer description";
                case "Список расширений" -> "Extension list";
                case "Дополнительные пресеты" -> "Extra presets";
                default -> "EN " + text;
            }).toList();
        });
        PostDetails.Details original = new PostDetails.Details("AudioMaster", "18-Nov-24",
                "Список форумов › Виртуальные инструменты",
                List.of(new String[] {"ИЗДАТЕЛЬ", "reFX"}, new String[] {"Версия", "5.1.2"}),
                "Описание синтезатора",
                List.of(new PostDetails.Spoiler("Список расширений", "Дополнительные пресеты")),
                List.of(new PostDetails.FileEntry("nexus.fxp", 12)),
                "https://rutracker.org/forum/viewtopic.php?t=1", "");
        PostDetails.Details translated = translate.details(original);
        assertEquals("Forum list › Virtual instruments", translated.categoryPath());
        assertEquals("Publisher", translated.fields().getFirst()[0]);
        assertEquals("Synthesizer description", translated.summary());
        assertEquals("Extension list", translated.spoilers().getFirst().title());
        assertEquals("Extra presets", translated.spoilers().getFirst().body());
        assertEquals("AudioMaster", translated.author());
        assertEquals("nexus.fxp", translated.files().getFirst().name());
        assertEquals("5.1.2", translated.fields().get(1)[1]);
    }

    @Test
    void readsGoogleTranslateAnswers() throws IOException {
        List<String> titles = Translate.read("[[\"War and Peace\",\"ru\"],[\"Dune\",\"bg\"]]", 2);
        assertEquals(List.of("War and Peace", "Dune"), titles);
    }

    @Test
    void liveGoogleTranslatesRussianIntoEnglish() throws Exception {
        try {
            List<String> answer = Translate.google(List.of("Война и мир"), "en");
            assumeTrue(answer != null && !answer.isEmpty());
            assertEquals("War and Peace", answer.getFirst());
        } catch (IOException e) {
            assumeTrue(false, "Google Translate is not reachable: " + e.getMessage());
        }
    }
}
