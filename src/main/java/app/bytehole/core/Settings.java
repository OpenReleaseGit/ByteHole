package app.bytehole.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;

/** Every setting the interface may read or change: its name, its default, and what values are allowed. */
public final class Settings {
    public record Spec(String fallback, Predicate<String> allowed) {}

    public static final Map<String, Spec> ALL = new LinkedHashMap<>();

    static {
        for (String on : new String[] {"seedAfter", "extraTrackers", "keepAwake", "guardUplink", "dht", "lsd", "portMapping", "closeToTray",
                "reviewAdds", "folderGuard", "fileLock", "folderLock", "programBlock", "internetMark", "defenderAlerts", "notifyDone", "topDock", "aiWatch", "aiActs", "swarmMerge"}) flag(on, true);
        for (String off : new String[] {"sequential", "preallocate", "antivirusSkip", "setupDone",
                "vpnGuard", "autoSort", "defenderScan", "watchFolder", "clipboard", "phoneRemote", "voice", "aiWelcomed"}) flag(off, false);
        // The search index built from the DHT: off until the user has been asked, which dhtAsked remembers.
        flag("dhtIndex", false);
        flag("dhtAsked", false);
        range("dhtIndexMb", 512, 64, 8192);
        range("dhtFetchPerMinute", 30, 5, 240);
        range("maxConnections", 1500, 50, 5000);
        range("requestQueue", 2000, 250, 5000);
        range("connectRate", 150, 20, 400);
        range("downLimitKb", 0, 0, 10_000_000);
        range("upLimitKb", 0, 0, 10_000_000);
        range("seedRatioPercent", 0, 0, 10_000);
        range("listenPort", 0, 1024, 65535);
        range("activeDownloads", 5, 0, 100);
        range("gentleDownKb", 2000, 0, 10_000_000);
        range("gentleUpKb", 200, 0, 10_000_000);
        range("providerSeconds", 45, 5, 120);
        range("providerCacheMinutes", 15, 0, 1440);
        range("providerGapMs", 500, 0, 60_000);
        time("gentleFrom", "08:00");
        time("gentleTo", "23:00");
        text("vpnName", 80);
        text("watchDir", 400);
        text("aiModel", 80);
        choice("gentle", "off", "hours", "using");
        choice("view", "orbit", "list");
        choice("dockShows", "cycle", "overall");
        choice("whenDone", "nothing", "sleep", "shutdown");
        choice("encryption", "allow", "require", "off");
        choice("voiceName", "clara", "mia", "grace", "ruby", "lily", "leo", "marcus", "james", "noah", "henry");
        choice("utp", "auto", "on", "off");
    }

    private Settings() {}

    public static String get(Config config, String key) {
        return config.text(key, ALL.get(key).fallback());
    }

    public static boolean on(Config config, String key) { return Boolean.parseBoolean(get(config, key)); }

    public static int number(Config config, String key) { return config.number(key, Integer.parseInt(ALL.get(key).fallback())); }

    /** Saves the value if the setting exists and accepts it. */
    public static boolean set(Config config, String key, String value) {
        Spec spec = ALL.get(key);
        if (spec == null || value == null || !spec.allowed().test(value)) return false;
        config.set(key, value);
        return true;
    }

    private static void flag(String key, boolean fallback) {
        ALL.put(key, new Spec(Boolean.toString(fallback), v -> v.equals("true") || v.equals("false")));
    }

    private static void range(String key, int fallback, int min, int max) {
        ALL.put(key, new Spec(Integer.toString(fallback), v -> {
            try {
                int n = Integer.parseInt(v);
                return n >= min && n <= max;
            } catch (NumberFormatException e) {
                return false;
            }
        }));
    }

    /** A time of day, as 24-hour HH:MM. */
    private static void time(String key, String fallback) {
        ALL.put(key, new Spec(fallback, v -> v.matches("([01]\\d|2[0-3]):[0-5]\\d")));
    }

    private static void text(String key, int longest) {
        ALL.put(key, new Spec("", v -> v.length() <= longest && v.chars().noneMatch(Character::isISOControl)));
    }

    private static void choice(String key, String... options) {
        ALL.put(key, new Spec(options[0], v -> java.util.List.of(options).contains(v)));
    }
}
