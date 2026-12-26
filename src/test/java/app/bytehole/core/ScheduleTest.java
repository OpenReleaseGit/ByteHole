package app.bytehole.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.LocalTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScheduleTest {
    @TempDir Path temp;

    @Test
    void hoursCanCrossMidnight() {
        LocalTime ten = LocalTime.of(22, 0), six = LocalTime.of(6, 0);
        assertTrue(Schedule.within(LocalTime.of(23, 30), ten, six));
        assertTrue(Schedule.within(LocalTime.of(2, 0), ten, six));
        assertFalse(Schedule.within(LocalTime.of(6, 0), ten, six));
        assertFalse(Schedule.within(LocalTime.of(12, 0), ten, six));
        assertTrue(Schedule.within(LocalTime.of(12, 0), six, ten));
    }

    @Test
    void followsTheChosenMode() {
        Config config = new Config(temp.resolve("s.properties"));
        LocalTime noon = LocalTime.NOON;
        assertFalse(Schedule.isGentle(config, noon, 0));
        assertTrue(Settings.set(config, "gentle", "using"));
        assertTrue(Schedule.isGentle(config, noon, 10));
        assertFalse(Schedule.isGentle(config, noon, 900));
        assertTrue(Settings.set(config, "gentle", "hours"));
        assertTrue(Schedule.isGentle(config, noon, 900));
        assertFalse(Schedule.isGentle(config, LocalTime.of(3, 0), 0));
        assertFalse(Settings.set(config, "gentleFrom", "25:00"));
    }

    @Test
    void zeroIsNoLimit() {
        assertEquals(5, Schedule.tighter(0, 5));
        assertEquals(5, Schedule.tighter(5, 0));
        assertEquals(3, Schedule.tighter(3, 5));
        assertEquals(0, Schedule.tighter(0, 0));
    }

    @Test
    void theDefenderScanIsOffUntilAskedFor() {
        assertFalse(Settings.on(new Config(temp.resolve("new.properties")), "defenderScan"));
    }
}
