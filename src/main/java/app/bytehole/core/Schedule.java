package app.bytehole.core;

import java.time.LocalTime;

/** Decides when downloads should hold back so the PC and the line stay pleasant to use. */
public final class Schedule {
    /** Without input for this long, nobody is at the PC. */
    static final int AWAY_SECONDS = 300;

    private Schedule() {}

    /** Whether the gentle limits apply now. {@code idleSeconds} is the time since the last key press or mouse move. */
    public static boolean isGentle(Config config, LocalTime now, long idleSeconds) {
        return switch (Settings.get(config, "gentle")) {
            case "hours" -> within(now, LocalTime.parse(Settings.get(config, "gentleFrom")), LocalTime.parse(Settings.get(config, "gentleTo")));
            case "using" -> idleSeconds < AWAY_SECONDS;
            default -> false;
        };
    }

    /** Works across midnight too: 22:00 to 06:00 is one night. Equal times mean the whole day. */
    static boolean within(LocalTime now, LocalTime from, LocalTime to) {
        if (from.equals(to)) return true;
        boolean afterStart = !now.isBefore(from), beforeEnd = now.isBefore(to);
        return from.isBefore(to) ? afterStart && beforeEnd : afterStart || beforeEnd;
    }

    /** The tighter of two limits, where 0 means none. */
    public static int tighter(int a, int b) { return a == 0 ? b : b == 0 ? a : Math.min(a, b); }
}
