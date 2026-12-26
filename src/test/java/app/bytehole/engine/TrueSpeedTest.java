package app.bytehole.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class TrueSpeedTest {
    private static final long SECOND = 1_000_000_000L;

    @Test
    void saysNothingUntilThereIsEnoughHistory() {
        TrueSpeed speed = new TrueSpeed();
        for (int s = 0; s < 10; s++) speed.add(s * SECOND, s * 1000L);
        assertEquals(-1, speed.bytesPerSecond());
    }

    @Test
    void averagesOverBurstsAndStalls() {
        TrueSpeed speed = new TrueSpeed();
        long held = 0;
        // Ten seconds at 6 MB/s, then forty stalled: a live reading would boast 6 MB/s.
        for (int s = 0; s <= 100; s++) {
            speed.add(s * SECOND, held);
            if (s % 50 < 10) held += 6_000_000;
        }
        assertEquals(1_200_000, speed.bytesPerSecond(), 1);
    }

    @Test
    void dataThatFailsItsHashCheckDoesNotCount() {
        TrueSpeed speed = new TrueSpeed();
        for (int s = 0; s <= 20; s++) speed.add(s * SECOND, s * 1_000_000L);
        speed.add(21 * SECOND, 10_500_000L);
        assertEquals(500_000, speed.bytesPerSecond(), 1);
    }

    @Test
    void forgetsAnythingOlderThanTheWindow() {
        TrueSpeed speed = new TrueSpeed();
        for (int s = 0; s <= 100; s++) speed.add(s * SECOND, s * 9_000_000L);
        for (int s = 101; s <= 500; s++) speed.add(s * SECOND, 900_000_000L);
        assertEquals(0, speed.bytesPerSecond());
    }

    @Test
    void timeLeft() {
        assertEquals(0, TrueSpeed.secondsLeft(0, -1));
        assertEquals(-1, TrueSpeed.secondsLeft(5, -1));
        assertEquals(100, TrueSpeed.secondsLeft(1000, 10));
    }
}
