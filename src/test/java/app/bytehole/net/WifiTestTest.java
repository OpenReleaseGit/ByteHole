package app.bytehole.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.net.WifiTest.State;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class WifiTestTest {
    @Test
    void judgesHowSteadyTheRouterAnswers() {
        List<Double> quick = Collections.nCopies(50, 2.6);
        assertEquals(new WifiTest.Result(State.GOOD, "Steady. Router answers in 3 ms, nothing lost."), WifiTest.judge(quick, 50, 96));
        assertEquals(State.FAIR, WifiTest.judge(quick.subList(0, 49), 50, 96).state());
        assertEquals(State.POOR, WifiTest.judge(quick.subList(0, 40), 50, 96).state());
        assertTrue(WifiTest.judge(quick.subList(0, 40), 50, 96).text().contains("20% lost"));
        assertEquals(State.POOR, WifiTest.judge(quick, 50, 41).state());
        assertEquals(State.FAILED, WifiTest.judge(List.of(), 4, 96).state());
    }
}
