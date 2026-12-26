package app.bytehole.core;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import java.util.concurrent.ThreadLocalRandom;

/** User settings, saved on every change. */
public final class Config {
    private static final String FOLDER = "ByteHole";

    private final Path file;
    private final Properties values = new Properties();

    public Config(Path file) {
        this.file = file;
        if (Files.exists(file)) {
            try (Reader in = Files.newBufferedReader(file)) {
                values.load(in);
            } catch (IOException | IllegalArgumentException e) {
                Log.error("Settings file is unreadable, using defaults", e);
            }
        }
    }

    /** A file in the same folder as the settings. */
    public Path beside(String name) { return file.resolveSibling(name); }

    /** The folder of the app's own, inside the one the user chose. Every download is written here and nowhere else. */
    public Path downloadDir() {
        Path chosen = chosenDir(), name = chosen.getFileName();
        return name != null && name.toString().equalsIgnoreCase(FOLDER) ? chosen : chosen.resolve(FOLDER);
    }

    /** The folder the user chose. */
    public synchronized Path chosenDir() {
        String saved = values.getProperty("downloadDir");
        return saved != null ? Path.of(saved) : Path.of(System.getProperty("user.home"), "Downloads");
    }

    public void downloadDir(Path dir) { put("downloadDir", dir.toString()); }

    /** Keep uploading after a download finishes. */
    public boolean seedAfter() { return flag("seedAfter", true); }
    public void seedAfter(boolean on) { put("seedAfter", Boolean.toString(on)); }

    /** Add well-known public trackers to public torrents. */
    public boolean extraTrackers() { return flag("extraTrackers", true); }
    public void extraTrackers(boolean on) { put("extraTrackers", Boolean.toString(on)); }

    /** Hold the PC awake while something is downloading. */
    public boolean keepAwake() { return flag("keepAwake", true); }
    public void keepAwake(boolean on) { put("keepAwake", Boolean.toString(on)); }

    /** Trim uploads when they start to delay download acknowledgements. */
    public boolean guardUplink() { return flag("guardUplink", true); }
    public void guardUplink(boolean on) { put("guardUplink", Boolean.toString(on)); }

    /** Any other setting, by name. {@link Settings} lists the names and what they accept. */
    public synchronized String text(String key, String fallback) { return values.getProperty(key, fallback); }

    public synchronized int number(String key, int fallback) {
        try {
            return Integer.parseInt(values.getProperty(key, ""));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public boolean flag(String key) { return flag(key, false); }

    public void set(String key, String value) { put(key, value); }

    /** One random high port per install, so router mappings and firewall rules stay valid between runs. */
    public synchronized int listenPort() {
        try {
            int saved = Integer.parseInt(values.getProperty("listenPort", "0"));
            if (saved >= 1024 && saved <= 65535) return saved;
        } catch (NumberFormatException e) {
            Log.info("Ignoring invalid listenPort in settings");
        }
        int port = ThreadLocalRandom.current().nextInt(20_000, 49_000);
        put("listenPort", Integer.toString(port));
        return port;
    }

    public synchronized boolean flag(String key, boolean fallback) {
        return Boolean.parseBoolean(values.getProperty(key, Boolean.toString(fallback)));
    }

    private synchronized void put(String key, String value) {
        values.setProperty(key, value);
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            try (Writer out = Files.newBufferedWriter(temp)) {
                values.store(out, "ByteHole");
            }
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Log.error("Could not save settings", e);
        }
    }
}
