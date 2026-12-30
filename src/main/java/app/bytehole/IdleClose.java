package app.bytehole;

import java.util.function.Consumer;

/**
 * Closes the app when it has had nothing to do for half an hour: turns Overdrive off, counts down from ten to one, out
 * loud when the voice is on, and leaves. Any sign of the user, or of a download, calls it off.
 */
public final class IdleClose {
    /** What it needs from the rest of the app. Tests put their own in its place. */
    public interface Ship {
        boolean overdriveOn();

        boolean overdriveBusy();

        void overdriveOff();

        /** Says it aloud and reports whether all of it was heard. */
        void speak(String text, Consumer<Boolean> done);

        void hush();

        /** Shows it, also when the window is hidden. */
        void tell(String text);

        void quit();
    }

    private enum Stage { WATCHING, OVERDRIVE, SPEAKING, COUNTING, LEAVING }

    static final long IDLE_MILLIS = 30 * 60_000L;
    /** A clock that jumps this far means that the PC slept. That was not half an hour of idling. */
    private static final long SLEPT_MILLIS = 60_000, LONGEST_SPEECH_MILLIS = 90_000, LEAVING_MILLIS = 60_000;
    static final int FROM = 10;
    private static final String COUNT = " Ending transmission in, T minus, , ten, , nine, , eight, , seven, , six, , five, , four, , three, , two, , one";

    private final Ship ship;
    private Stage stage = Stage.WATCHING;
    private long idleSince = -1, lastTick, stageSince;
    private int countdown;                  // tells an old countdown's end from this one's
    private Boolean heard;
    private boolean touched;

    public IdleClose(Ship ship) { this.ship = ship; }

    /** The user did something. */
    public synchronized void touch() {
        touched = true;
        if (stage == Stage.SPEAKING) ship.hush();
    }

    /** Whether it is about to close. */
    public synchronized boolean isClosing() { return stage == Stage.SPEAKING || stage == Stage.COUNTING; }

    /** Seconds to go, or -1 when the voice does the counting. */
    public synchronized int secondsLeft(long now) {
        return stage == Stage.COUNTING ? (int) Math.clamp(FROM - (now - stageSince) / 1000, 1, FROM) : -1;
    }

    /** Call about twice a second. {@code busy} is true while something downloads or waits to, {@code on} is the user's setting. */
    public synchronized void tick(boolean busy, boolean on, long now) {
        boolean slept = now - lastTick > SLEPT_MILLIS || now < lastTick;
        lastTick = now;
        if (touched || busy || !on || slept || idleSince < 0) {
            if (stage == Stage.SPEAKING) ship.hush();
            touched = false;
            idleSince = now;
            enter(Stage.WATCHING, now);
            return;
        }
        long here = now - stageSince;
        switch (stage) {
            case WATCHING -> {
                if (now - idleSince < IDLE_MILLIS) return;
                if (!ship.overdriveOn()) {
                    count(now);
                    return;
                }
                ship.tell("ByteHole has been idle for 30 minutes. Allow the Windows prompt to turn Overdrive off, and it will close.");
                ship.overdriveOff();
                enter(Stage.OVERDRIVE, now);
            }
            case OVERDRIVE -> { if (!ship.overdriveBusy()) count(now); }
            case SPEAKING -> {
                if (Boolean.TRUE.equals(heard) || here > LONGEST_SPEECH_MILLIS) leave(now);
                else if (heard != null) {
                    ship.tell("ByteHole has been idle for 30 minutes and is closing. Open it to stop that.");
                    enter(Stage.COUNTING, now);
                }
            }
            case COUNTING -> { if (here >= FROM * 1000L) leave(now); }
            case LEAVING -> {
                // Still here: the window did not hear it. Try again after another quiet half hour.
                if (here > LEAVING_MILLIS) {
                    idleSince = now;
                    enter(Stage.WATCHING, now);
                }
            }
        }
    }

    private void count(long now) {
        enter(Stage.SPEAKING, now);
        heard = null;
        int mine = ++countdown;
        // Nothing may claim that Overdrive is off when Windows was not allowed to change it.
        ship.speak("Setting thrusters to idle, , Overdrive " + (ship.overdriveOn() ? "is still on." : "deactivated.") + COUNT, all -> finished(mine, all));
    }

    private synchronized void finished(int which, boolean all) { if (which == countdown) heard = all; }

    private void leave(long now) {
        enter(Stage.LEAVING, now);
        ship.quit();
    }

    private void enter(Stage next, long now) {
        stage = next;
        stageSince = now;
    }
}
