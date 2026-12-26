package app.bytehole.ai;

import app.bytehole.core.Config;
import app.bytehole.core.Format;
import app.bytehole.core.Settings;
import app.bytehole.engine.Downloads;
import app.bytehole.engine.SessionView;
import app.bytehole.engine.TorrentView;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Tries connection settings and keeps them only if they pay off. The speed before is measured first; if the speed
 * after is not clearly better, or anything else changed meanwhile, the old settings return. Until a trial is won,
 * nothing is saved, so a guess cannot outlive a restart either.
 */
public final class Tuner {
    /** What may be tried, and the safe range for each number. */
    static final Map<String, int[]> RANGES = Map.of("maxConnections", new int[] {100, 3000}, "requestQueue", new int[] {500, 5000}, "connectRate", new int[] {30, 300});
    private static final int BEFORE = 60, SETTLE = 40, MEASURE = 60;
    private static final double BETTER = 1.05, MOVING = 20_000;

    private record Trial(Map<String, String> values, Map<String, String> old, Set<String> running, double before, long started) {}

    private final Downloads downloads;
    private final Config config;
    private final Consumer<String> report;
    private final Deque<Map<String, Object>> results = new ArrayDeque<>();
    private Trial trial;

    Tuner(Downloads downloads, Config config, Consumer<String> report) {
        this.downloads = downloads;
        this.config = config;
        this.report = report;
    }

    /** Returns why the trial cannot start, or null when it did. */
    synchronized String start(Map<String, String> wanted, long now) {
        if (trial != null) return "another trial is still running";
        Map<String, String> values = new LinkedHashMap<>(), old = new LinkedHashMap<>();
        for (var e : wanted.entrySet()) {
            String key = e.getKey(), value = e.getValue();
            int[] range = RANGES.get(key);
            if (range != null) {
                try {
                    value = Integer.toString(Math.clamp(Integer.parseInt(value), range[0], range[1]));
                } catch (NumberFormatException x) {
                    return key + " needs a whole number";
                }
            } else if (!key.equals("utp") || !Settings.ALL.get(key).allowed().test(value)) {
                return "there is no setting " + key + " with that value";
            }
            if (value.equals(Settings.get(config, key))) continue;
            values.put(key, value);
            old.put(key, Settings.get(config, key));
        }
        if (values.isEmpty()) return "those values are in use already";
        SessionView s = downloads.view();
        Set<String> running = running(s);
        if (running.isEmpty()) return "nothing is downloading";
        trial = new Trial(values, old, running, mean(s.history(), BEFORE), now);
        downloads.tryOut(values);
        return null;
    }

    synchronized boolean isBusy() { return trial != null; }

    /** What was tried lately, newest last, so the same guess is not made twice. */
    synchronized List<Map<String, Object>> results() { return List.copyOf(results); }

    /** Call every second. {@code disturbed} is true while something else holds the speed back. */
    synchronized void tick(boolean disturbed, long now) {
        if (trial == null) return;
        SessionView s = downloads.view();
        if (disturbed || s.guarded() || !running(s).equals(trial.running)) {
            end(false, -1, "something else changed during the test");
        } else if (now - trial.started >= SETTLE + MEASURE) {
            double after = mean(s.history(), MEASURE);
            boolean better = after > trial.before * BETTER && after > MOVING;
            end(better, after, better ? "faster" : "not faster");
        }
    }

    private void end(boolean keep, double after, String why) {
        Trial done = trial;
        trial = null;
        if (keep) done.values.forEach((k, v) -> Settings.set(config, k, v));
        downloads.tryOut(Map.of());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tried", done.values);
        result.put("instead_of", done.old);
        result.put("kept", keep);
        result.put("reason", why);
        result.put("before_bytes_per_second", done.before);
        result.put("after_bytes_per_second", after < 0 ? null : after);
        results.addLast(result);
        if (results.size() > 8) results.removeFirst();
        report.accept(keep ? "That helped: " + Format.rate(done.before) + " became " + Format.rate(after) + ", so I kept it."
                : after < 0 ? "I put the old connection settings back, because something else changed during the test."
                : "That did not make it faster, so I put the old settings back.");
    }

    private static Set<String> running(SessionView s) {
        return s.torrents().stream().filter(t -> t.phase() == TorrentView.Phase.DOWNLOADING).map(TorrentView::id).collect(Collectors.toSet());
    }

    static double mean(float[] history, int seconds) {
        int n = Math.min(seconds, history.length);
        double sum = 0;
        for (int i = history.length - n; i < history.length; i++) sum += history[i];
        return n == 0 ? 0 : sum / n;
    }
}
