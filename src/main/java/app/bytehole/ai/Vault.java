package app.bytehole.ai;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.win.Windows;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Keeps the ChatGPT sign-in, encrypted by Windows for this account. Where that is not possible it stays in memory
 * only, and the user signs in again next time.
 */
final class Vault {
    private final Path file;
    private Map<String, String> values = new LinkedHashMap<>();

    Vault(Path file) {
        this.file = file;
        if (!Windows.PRESENT || !Files.exists(file)) return;
        try {
            if (Json.parse(new String(Windows.unprotect(Files.readAllBytes(file)), StandardCharsets.UTF_8)) instanceof Map<?, ?> saved) {
                saved.forEach((k, v) -> values.put(k.toString(), String.valueOf(v)));
            }
        } catch (IOException | IllegalArgumentException e) {
            Log.info("The saved ChatGPT sign-in is unreadable: " + e.getClass().getSimpleName());
        }
    }

    synchronized String get(String key) { return values.getOrDefault(key, ""); }

    /** Changes several values at once; an empty value removes one. */
    synchronized void put(Map<String, String> changes) {
        changes.forEach((k, v) -> {
            if (v == null || v.isEmpty()) values.remove(k);
            else values.put(k, v);
        });
        try {
            if (!Windows.PRESENT) return;
            byte[] sealed;
            try {
                sealed = Windows.protect(Json.write(values).getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                Files.deleteIfExists(file);     // an old sign-in must not outlive a new one
                throw e;
            }
            Path draft = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(draft, sealed);
            Files.move(draft, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Log.error("Could not save the ChatGPT sign-in", e);
        }
    }
}
