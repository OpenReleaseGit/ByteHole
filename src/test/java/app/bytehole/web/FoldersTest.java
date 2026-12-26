package app.bytehole.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Config;
import app.bytehole.core.Json;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FoldersTest {
    @TempDir Path temp;

    @Test
    void listsFoldersOnlyAndFallsBackToOneThatExists() throws Exception {
        for (String name : new String[] {"b", "A", ".hidden"}) Files.createDirectory(temp.resolve(name));
        Files.createFile(temp.resolve("file.txt"));
        Map<?, ?> seen = (Map<?, ?>) Json.parse(Folders.list(temp.resolve("gone/deeper").toString()));
        assertEquals(temp.toString(), seen.get("path"));
        assertEquals(List.of("A", "b"), ((List<?>) seen.get("folders")).stream().map(f -> ((Map<?, ?>) f).get("name")).toList());
        assertTrue(!((List<?>) seen.get("drives")).isEmpty());
    }

    @Test
    void makesAFolderButNotOutsideThisOne() {
        assertNull(Folders.create(temp.toString(), "Movies"));
        assertTrue(Files.isDirectory(temp.resolve("Movies")));
        for (String bad : new String[] {"Movies", "", "..", "a/b", "a\\b", "x:y"}) assertNotNull(Folders.create(temp.toString(), bad), bad);
    }

    @Test
    void downloadsAlwaysGetAFolderOfTheirOwn() throws Exception {
        Config config = new Config(temp.resolve("settings"));
        config.downloadDir(temp.resolve("Downloads"));
        assertEquals(temp.resolve("Downloads/ByteHole"), config.downloadDir());
        config.downloadDir(temp.resolve("bytehole"));
        assertEquals(temp.resolve("bytehole"), config.downloadDir());
    }
}
