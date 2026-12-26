package app.bytehole.ai;

import app.bytehole.core.Config;
import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.net.Search;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/** Searches the user wants to hear about again. New results are passed on; what was there at the start is not news. */
final class Follows {
    private static final String STORE = "follows";
    private static final int MOST = 20, REMEMBERED = 300;
    private static final long EVERY_SECONDS = 6 * 3600, FIRST_SECONDS = 120;

    private final Config config;
    private final Search search;
    private final BiConsumer<String, List<Search.Result>> news;
    private long next = -1;

    Follows(Config config, Search search, BiConsumer<String, List<Search.Result>> news) {
        this.config = config;
        this.search = search;
        this.news = news;
    }

    synchronized List<String> queries() { return load().stream().map(f -> String.valueOf(f.get("query"))).toList(); }

    /** Returns why it cannot be followed, or null. */
    synchronized String add(String query) {
        List<Map<String, Object>> all = load();
        if (query.isBlank() || query.length() > 100) return "a follow needs a short search phrase";
        if (all.stream().anyMatch(f -> query.equalsIgnoreCase(String.valueOf(f.get("query"))))) return "that is followed already";
        if (all.size() >= MOST) return "there are " + MOST + " already, so one has to go first";
        Map<String, Object> follow = new LinkedHashMap<>();
        follow.put("query", query.strip());
        all.add(follow);
        save(all);
        Thread.ofVirtual().name("follow").start(() -> look(query.strip()));
        return null;
    }

    synchronized void remove(String query) {
        List<Map<String, Object>> all = load();
        all.removeIf(f -> query.equalsIgnoreCase(String.valueOf(f.get("query"))));
        save(all);
    }

    /** Call every second. */
    synchronized void tick(long now) {
        if (next < 0) next = now + FIRST_SECONDS;
        if (now < next) return;
        next = now + EVERY_SECONDS;
        List<String> queries = queries();
        if (!queries.isEmpty()) Thread.ofVirtual().name("follow").start(() -> queries.forEach(this::look));
    }

    private void look(String query) {
        try {
            List<Search.Result> found = search.find(query);
            List<Search.Result> fresh = new ArrayList<>();
            synchronized (this) {
                List<Map<String, Object>> all = load();
                Map<String, Object> follow = all.stream().filter(f -> query.equals(f.get("query"))).findFirst().orElse(null);
                if (follow == null || found.isEmpty()) return;
                boolean first = !(follow.get("seen") instanceof List<?>);
                List<Object> seen = new ArrayList<>(first ? List.of() : (List<?>) follow.get("seen"));
                for (Search.Result r : found) {
                    if (seen.contains(r.title())) continue;
                    seen.add(r.title());
                    if (!first) fresh.add(r);
                }
                follow.put("seen", seen.subList(Math.max(0, seen.size() - REMEMBERED), seen.size()));
                save(all);
            }
            if (!fresh.isEmpty()) news.accept(query, fresh);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private List<Map<String, Object>> load() {
        try {
            return new ArrayList<>(Json.objects(Json.parse(config.text(STORE, "[]"))));
        } catch (IllegalArgumentException e) {
            Log.error("Followed searches are unreadable", e);
            return new ArrayList<>();
        }
    }

    private void save(List<Map<String, Object>> all) { config.set(STORE, Json.write(all)); }
}
