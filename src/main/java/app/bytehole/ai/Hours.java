package app.bytehole.ai;

import app.bytehole.core.Config;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;

/** Learns at which hours of the day this connection downloads fastest. */
final class Hours {
    private static final String STORE = "hourRates";
    private static final double BLEND = 0.3;
    private static final int ENOUGH_SECONDS = 600, ENOUGH_HOURS = 4;

    private final Config config;
    private final double[] rates = new double[24];
    private int hour = -1, seconds;
    private double sum;

    Hours(Config config) {
        this.config = config;
        String[] saved = config.text(STORE, "").split(",");
        for (int i = 0; i < 24 && saved.length == 24; i++) {
            try {
                rates[i] = Double.parseDouble(saved[i]);
            } catch (NumberFormatException e) {
                rates[i] = 0;
            }
        }
    }

    /** Call every second while something downloads without a limit. */
    synchronized void add(int hourNow, double rate) {
        if (hourNow != hour) {
            // Ten minutes of downloading say something about an hour; less does not.
            if (hour >= 0 && seconds >= ENOUGH_SECONDS) {
                double mean = sum / seconds;
                rates[hour] = rates[hour] == 0 ? mean : rates[hour] + (mean - rates[hour]) * BLEND;
                config.set(STORE, String.join(",", IntStream.range(0, 24).mapToObj(i -> Long.toString(Math.round(rates[i]))).toList()));
            }
            hour = hourNow;
            seconds = 0;
            sum = 0;
        }
        seconds++;
        sum += rate;
    }

    /** The three fastest hours, best first, once enough of the day is known. */
    synchronized List<Integer> best() {
        List<Integer> known = new ArrayList<>(IntStream.range(0, 24).filter(i -> rates[i] > 0).boxed().toList());
        if (known.size() < ENOUGH_HOURS) return List.of();
        known.sort(Comparator.comparingDouble(i -> -rates[i]));
        return known.subList(0, 3);
    }
}
