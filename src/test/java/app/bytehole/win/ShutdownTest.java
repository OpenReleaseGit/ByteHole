package app.bytehole.win;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ShutdownTest {
    @Test
    void waitsAMinuteAndCanBeStopped() {
        List<String> done = new ArrayList<>();
        Shutdown shutdown = new Shutdown(done::add);
        shutdown.begin("sleep", 0);
        shutdown.tick(59_000);
        assertEquals(1, shutdown.secondsLeft(59_000));
        assertTrue(done.isEmpty());
        shutdown.cancel();
        shutdown.tick(61_000);
        assertTrue(done.isEmpty());
        shutdown.begin("shutdown", 100_000);
        shutdown.tick(160_000);
        shutdown.tick(161_000);
        assertEquals(List.of("shutdown"), done);
    }
}
