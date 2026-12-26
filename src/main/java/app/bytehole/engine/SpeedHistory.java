package app.bytehole.engine;

import java.util.Arrays;

/**
 * A download's speed over its whole life in a fixed number of points. When they run out, neighbours are averaged and
 * each point covers twice the time.
 */
public final class SpeedHistory {
    static final int POINTS = 240;

    private final float[] points = new float[POINTS];
    private int count;
    private int step = 5;       // seconds each point covers
    private double sum;
    private int seconds;

    /** Call once a second while downloading. */
    void add(double bytesPerSecond) {
        sum += bytesPerSecond;
        if (++seconds < step) return;
        if (count == POINTS) {
            for (int i = 0; i < POINTS / 2; i++) points[i] = (points[2 * i] + points[2 * i + 1]) / 2;
            count = POINTS / 2;
            step *= 2;
            return;             // this sample keeps filling, now to twice the length
        }
        points[count++] = (float) (sum / seconds);
        sum = 0;
        seconds = 0;
    }

    public int step() { return step; }

    public float[] points() { return Arrays.copyOf(points, count); }

    @Override
    public String toString() {
        StringBuilder out = new StringBuilder().append(step);
        for (int i = 0; i < count; i++) out.append(' ').append(Math.round(points[i]));
        return out.toString();
    }

    static SpeedHistory parse(String text) {
        SpeedHistory history = new SpeedHistory();
        if (text.isBlank()) return history;
        String[] parts = text.strip().split(" ");
        history.step = Math.max(1, Integer.parseInt(parts[0]));
        history.count = Math.min(POINTS, parts.length - 1);
        for (int i = 0; i < history.count; i++) history.points[i] = Long.parseLong(parts[i + 1]);
        return history;
    }
}
