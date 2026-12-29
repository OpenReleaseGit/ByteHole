package app.bytehole.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SettingsTest {
    @Test
    void onlyKnownSettingsWithAllowedValuesAreSaved(@TempDir Path dir) {
        Config config = new Config(dir.resolve("settings.properties"));
        assertEquals(1500, Settings.number(config, "maxConnections"));
        assertTrue(Settings.set(config, "maxConnections", "400"));
        assertFalse(Settings.set(config, "maxConnections", "9"));
        assertFalse(Settings.set(config, "maxConnections", "many"));
        assertFalse(Settings.set(config, "encryption", "maybe"));
        assertFalse(Settings.set(config, "downloadDir", "C:\\"));
        assertTrue(Settings.set(config, "encryption", "require"));
        Config reopened = new Config(dir.resolve("settings.properties"));
        assertEquals(400, Settings.number(reopened, "maxConnections"));
        assertEquals("require", Settings.get(reopened, "encryption"));
        assertTrue(Settings.on(reopened, "closeToTray"));
    }

    @Test
    void languageDefaultsToEnglishAndTheChoiceIsSaved(@TempDir Path dir) {
        Config config = new Config(dir.resolve("settings.properties"));
        assertEquals("en", Settings.get(config, "language"));
        assertTrue(Settings.set(config, "language", "es"));
        assertFalse(Settings.set(config, "language", "klingon"));
        Config reopened = new Config(dir.resolve("settings.properties"));
        assertEquals("es", Settings.get(reopened, "language"));
        assertEquals("en", Settings.ALL.get("language").fallback());
        assertTrue(Settings.set(config, "language", "ru"));
        assertEquals("ru", Settings.get(config, "language"));
        assertTrue(Settings.set(config, "language", "zh-CN"));
        assertEquals("zh-CN", Settings.get(new Config(dir.resolve("settings.properties")), "language"));
    }

    @Test
    void jsonEscapesWhatTorrentNamesCanContain() {
        String json = new Json().object().put("name", "a\"b\\c\n\u0001").put("n", 1.5).put("whole", 3.0).put("none", (String) null)
                .key("list").array().value(true).value("x").endArray().endObject().toString();
        assertEquals("{\"name\":\"a\\\"b\\\\c\\n\\u0001\",\"n\":1.5,\"whole\":3,\"none\":null,\"list\":[true,\"x\"]}", json);
    }
}
