package app.bytehole.engine;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Measures download speed as data actually gained on disk over the last few minutes.
 *
 * <p>Most clients show a few-second reading of bytes on the wire. That number swings wildly, ignores stalls, and counts
 * data that later fails its hash check and is thrown away. This one is fed the engine's count of wanted data it holds,
 * which goes back down when a piece is rejected.
 */
public final class TrueSpeed {
    static final long WINDOW_NANOS = 300_000_000_000L;
    static final long MIN_SPAN_NANOS = 15_000_000_000L;
    private static final long SAMPLE_GAP_NANOS = 900_000_000L;

    private record Sample(long nanos, long bytes) {}

    private final Deque<Sample> samples = new ArrayDeque<>();

    public void add(long nanos, long bytesHeld) {
        Sample last = samples.peekLast();
        if (last != null && nanos - last.nanos < SAMPLE_GAP_NANOS) return;
        samples.addLast(new Sample(nanos, bytesHeld));
        while (samples.size() > 2 && nanos - samples.peekFirst().nanos > WINDOW_NANOS) samples.removeFirst();
    }

    /** Forget history, for example across a pause or a recheck, when bytes held says nothing about download speed. */
    public void reset() {
        samples.clear();
    }

    /** Bytes per second, or -1 until there is enough history to be honest about it. */
    public double bytesPerSecond() {
        if (samples.size() < 2) return -1;
        Sample first = samples.peekFirst(), last = samples.peekLast();
        long span = last.nanos - first.nanos;
        if (span < MIN_SPAN_NANOS) return -1;
        return Math.max(0, last.bytes - first.bytes) * 1e9 / span;
    }

    /** Seconds left at the given speed, or -1 when that cannot be said. */
    public static long secondsLeft(long remainingBytes, double bytesPerSecond) {
        if (remainingBytes <= 0) return 0;
        if (bytesPerSecond < 1) return -1;
        return Math.round(remainingBytes / bytesPerSecond);
    }
}
