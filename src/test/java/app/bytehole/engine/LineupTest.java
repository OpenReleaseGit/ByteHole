package app.bytehole.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.engine.Lineup.Slot;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LineupTest {
    @Test
    void runsTheFirstInLine() {
        List<Slot> slots = List.of(new Slot("a", false, false), new Slot("b", true, false), new Slot("c", true, false));
        assertEquals(Set.of("a", "b"), Lineup.choose(slots, 2));
        assertEquals(Set.of("a", "b", "c"), Lineup.choose(slots, 0));
    }

    @Test
    void aStuckDownloadGivesItsPlaceAwayButKeepsTrying() {
        assertEquals(Set.of("stuck", "next"), Lineup.choose(List.of(new Slot("stuck", true, true), new Slot("next", false, false), new Slot("last", false, false)), 1));
    }

    @Test
    void historyCoversAnyLengthAndSurvivesSaving() {
        SpeedHistory history = new SpeedHistory();
        for (int i = 0; i < 40_000; i++) history.add(1000);
        assertTrue(history.points().length <= SpeedHistory.POINTS);
        assertEquals(40_000, history.points().length * (double) history.step(), history.step() * 2.0);
        assertEquals(1000, history.points()[3], 1);
        SpeedHistory read = SpeedHistory.parse(history.toString());
        assertEquals(history.step(), read.step());
        assertArrayEquals(history.points(), read.points(), 1);
    }
}
