package app.bytehole;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class IdleCloseTest {
    private final List<String> log = new ArrayList<>();
    private boolean overdrive, prompt, busy, on = true;
    private Consumer<Boolean> speech;
    private long now = 1_000_000;
    private final IdleClose idle = new IdleClose(new IdleClose.Ship() {
        @Override public boolean overdriveOn() { return overdrive; }
        @Override public boolean overdriveBusy() { return prompt; }
        @Override public void overdriveOff() { log.add("off"); prompt = true; }
        @Override public void speak(String text, Consumer<Boolean> done) { log.add(text); speech = done; }
        @Override public void hush() { log.add("hush"); }
        @Override public void tell(String text) { log.add("tell"); }
        @Override public void quit() { log.add("quit"); }
    });

    private void pass(int seconds) {
        for (int i = 0; i < seconds * 2; i++) idle.tick(busy, on, now += 500);
    }

    @Test
    void turnsOverdriveOffCountsDownAndLeavesAfterOne() {
        overdrive = true;
        pass(30 * 60 - 5);
        assertTrue(log.isEmpty());
        pass(10);
        assertEquals(List.of("tell", "off"), log);
        overdrive = prompt = false;
        pass(1);
        assertTrue(log.getLast().startsWith("Setting thrusters to idle, , Overdrive deactivated. Ending transmission in"), log.getLast());
        assertTrue(log.getLast().endsWith("two, , one"));
        assertFalse(log.getLast().contains("zero"));
        pass(15);
        assertFalse(log.contains("quit"), "waits for the voice");
        speech.accept(true);
        pass(1);
        assertEquals("quit", log.getLast());
        pass(30);
        assertEquals(1, log.stream().filter("quit"::equals).count());
    }

    @Test
    void saysSoWhenWindowsKeptOverdriveOn() {
        overdrive = true;
        pass(30 * 60 + 5);
        prompt = false;
        pass(1);
        assertTrue(log.getLast().contains("Overdrive is still on."));
    }

    @Test
    void countsOnScreenWithoutAVoice() {
        pass(30 * 60 + 1);
        speech.accept(false);
        pass(1);
        assertEquals(10, idle.secondsLeft(now));
        pass(9);
        assertEquals(1, idle.secondsLeft(now));
        assertFalse(log.contains("quit"));
        pass(1);
        assertEquals("quit", log.getLast());
    }

    @Test
    void theUserOrADownloadCallsItOff() {
        pass(30 * 60 + 1);
        assertTrue(idle.isClosing());
        Consumer<Boolean> old = speech;
        idle.touch();
        old.accept(false);
        pass(20 * 60);
        assertFalse(idle.isClosing());
        busy = true;
        pass(20 * 60);
        busy = false;
        pass(29 * 60);
        assertFalse(idle.isClosing());
        on = false;
        pass(3600);
        now += 8 * 3_600_000;           // the PC slept
        on = true;
        pass(29 * 60);
        assertFalse(idle.isClosing());
        assertFalse(log.contains("quit"));
    }
}
