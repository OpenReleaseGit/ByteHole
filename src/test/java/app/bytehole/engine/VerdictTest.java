package app.bytehole.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.engine.Verdict.Facts;
import org.junit.jupiter.api.Test;

class VerdictTest {
    private static Facts facts(int connected, int seeds, int offering, float copies, double live, double peak, double disk, boolean reachable) {
        return new Facts(true, connected, seeds, offering, offering, seeds, copies, live, live, peak, disk, reachable, 600, Verdict.Line.UNKNOWN);
    }

    @Test
    void namesTheActualBottleneck() {
        assertEquals("No peers reachable", Verdict.of(facts(0, 0, 0, 0, 0, 0, 0, true)).headline());
        assertEquals("Your drive is the bottleneck", Verdict.of(facts(50, 9, 20, 9, 1e8, 1e8, 0.95, true)).headline());
        assertEquals("No complete copy online", Verdict.of(facts(50, 0, 20, 0.7f, 1e6, 9e6, 0, true)).headline());
        assertEquals("At full pull", Verdict.of(facts(50, 9, 20, 9, 9.5e6, 1e7, 0, true)).headline());
        assertEquals("Nobody can connect to you", Verdict.of(facts(50, 9, 20, 9, 1e6, 1e7, 0, false)).headline());
        assertEquals("The swarm is the bottleneck", Verdict.of(facts(147, 9, 20, 9, 1e6, 1e7, 0, true)).headline());
        assertTrue(Verdict.of(facts(147, 9, 0, 9, 0, 1e7, 0, true)).headline().contains("147 peers"));
    }
}
