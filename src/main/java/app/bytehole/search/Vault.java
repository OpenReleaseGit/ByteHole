package app.bytehole.search;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.win.Windows;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;

/**
 * Sign-in details and sessions. On Windows they are encrypted for the signed-in user before they reach the disk; on
 * other systems, which are only used to build and test, they stay in memory.
 */
final class Vault {
    private final Path file;
    private final Map<String, Map<String, String>> entries = new HashMap<>();

    Vault(Path file) {
        this.file = file;
        if (!Windows.PRESENT || !Files.exists(file)) return;
        try {
            Object read = Json.parse(new String(Windows.unprotect(Files.readAllBytes(file)), StandardCharsets.UTF_8));
            Definition.map(read).forEach((id, values) -> {
                Map<String, String> entry = new HashMap<>();
                Definition.map(values).forEach((k, v) -> entry.put(k, v.toString()));
                entries.put(id, entry);
            });
        } catch (IOException | IllegalArgumentException e) {
            Log.error("Saved sign-ins are unreadable, so sites will ask again", e);
        }
    }

    synchronized Map<String, String> get(String id) { return Map.copyOf(entries.getOrDefault(id, Map.of())); }

    synchronized void put(String id, Map<String, String> values) {
        if (values.equals(entries.get(id))) return;
        if (values.isEmpty()) entries.remove(id);
        else entries.put(id, Map.copyOf(values));
        if (!Windows.PRESENT) return;
        Json j = new Json().object();
        entries.forEach((key, entry) -> {
            j.key(key).object();
            entry.forEach(j::put);
            j.endObject();
        });
        try {
            Path draft = file.resolveSibling(file.getFileName() + ".new.state");
            Files.write(draft, Windows.protect(j.endObject().toString().getBytes(StandardCharsets.UTF_8)));
            Files.move(draft, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Log.error("Could not save sign-ins", e);
        }
    }
}
