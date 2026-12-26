package app.bytehole.net;

import app.bytehole.core.Config;
import app.bytehole.core.Json;
import app.bytehole.core.Log;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Follows RSS feeds and hands over new items whose title matches the words the user chose. */
public final class Feeds {
    /** {@code words} must all be in a title; a word with a minus in front must not be. Blank takes nothing by itself. */
    public record Feed(String url, String words) {}

    private static final String STORE = "feeds";
    private static final long EVERY_MILLIS = 15 * 60_000;
    private static final int REMEMBERED = 5000;

    private final Config config;
    private final Path seenFile;
    private final Consumer<Rss.Item> grab;
    private final Set<String> seen = new LinkedHashSet<>();
    private final Map<String, List<Rss.Item>> latest = new ConcurrentHashMap<>();
    private final Map<String, String> problems = new ConcurrentHashMap<>();

    public Feeds(Config config, Path dataDir, Consumer<Rss.Item> grab) {
        this.config = config;
        this.seenFile = dataDir.resolve("feeds-seen.txt");
        this.grab = grab;
        try {
            if (Files.exists(seenFile)) seen.addAll(Files.readAllLines(seenFile));
        } catch (IOException e) {
            Log.error("Could not read which feed items were seen", e);
        }
        Thread.ofVirtual().name("feeds").start(this::loop);
    }

    public synchronized List<Feed> feeds() {
        List<Feed> feeds = new ArrayList<>();
        try {
            for (Map<String, Object> o : Json.objects(Json.parse(config.text(STORE, "[]")))) {
                feeds.add(new Feed(String.valueOf(o.get("url")), String.valueOf(o.get("words"))));
            }
        } catch (IllegalArgumentException e) {
            Log.error("Feeds are unreadable", e);
        }
        return feeds;
    }

    /** The newest items of a feed, for choosing by hand. */
    public List<Rss.Item> latest(String url) { return latest.getOrDefault(url, List.of()); }

    public String problem(String url) { return problems.get(url); }

    /** Follows a feed from now on: what it already lists is shown, not downloaded. Returns what went wrong, or null. */
    public String add(String url, String words) {
        String address = url.strip();
        try {
            List<Rss.Item> items = Rss.parse(Web.get(address).body());
            latest.put(address, items);
            synchronized (this) {
                for (Rss.Item item : items) seen.add(line(item));
                saveSeen();
                List<Feed> all = feeds();
                all.removeIf(f -> f.url().equals(address));
                all.add(new Feed(address, words.strip()));
                store(all);
            }
            return null;
        } catch (IOException e) {
            return "That feed could not be added: " + e.getMessage() + ".";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Stopped.";
        }
    }

    public synchronized void remove(int index) {
        List<Feed> all = feeds();
        if (index < 0 || index >= all.size()) return;
        all.remove(index);
        store(all);
    }

    private void store(List<Feed> all) {
        Json j = new Json().array();
        for (Feed f : all) j.object().put("url", f.url()).put("words", f.words()).endObject();
        config.set(STORE, j.endArray().toString());
    }

    private void loop() {
        try {
            while (true) {
                feeds().forEach(this::check);
                Thread.sleep(EVERY_MILLIS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void check(Feed feed) {
        try {
            List<Rss.Item> items = Rss.parse(Web.get(feed.url()).body());
            latest.put(feed.url(), items);
            problems.remove(feed.url());
            List<Rss.Item> fresh = new ArrayList<>();
            synchronized (this) {
                for (Rss.Item item : items) if (seen.add(line(item)) && matches(item.title(), feed.words())) fresh.add(item);
                saveSeen();
            }
            fresh.forEach(grab);
        } catch (IOException | RuntimeException e) {
            problems.put(feed.url(), "Last check failed: " + e.getMessage() + ".");
            Log.info("Feed check failed: " + e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static boolean matches(String title, String words) {
        if (words.isBlank()) return false;
        String text = title.toLowerCase(Locale.ROOT);
        for (String word : words.toLowerCase(Locale.ROOT).strip().split("\\s+")) {
            boolean unwanted = word.length() > 1 && word.startsWith("-");
            if (text.contains(unwanted ? word.substring(1) : word) == unwanted) return false;
        }
        return true;
    }

    private static String line(Rss.Item item) { return item.id().replaceAll("\\s+", " "); }

    private void saveSeen() {
        while (seen.size() > REMEMBERED) seen.remove(seen.iterator().next());
        try {
            Files.write(seenFile, seen);
        } catch (IOException e) {
            Log.error("Could not save which feed items were seen", e);
        }
    }
}
