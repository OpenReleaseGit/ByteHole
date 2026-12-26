package app.bytehole.core;

import java.util.Locale;

/** Human-readable sizes, rates and durations. Units are decimal, as line speeds are sold. */
public final class Format {
    private static final String[] UNITS = {"B", "KB", "MB", "GB", "TB", "PB"};

    private Format() {}

    public static String size(long bytes) {
        double value = Math.max(0, bytes);
        int unit = 0;
        while (value >= 999.5 && unit < UNITS.length - 1) {
            value /= 1000;
            unit++;
        }
        int decimals = unit == 0 || value >= 99.95 ? 0 : value >= 9.995 ? 1 : 2;
        return String.format(Locale.ROOT, "%." + decimals + "f %s", value, UNITS[unit]);
    }

    public static String rate(double bytesPerSecond) {
        return size(Math.round(bytesPerSecond)) + "/s";
    }

    public static String duration(long seconds) {
        if (seconds < 0) return "unknown";
        long days = seconds / 86_400, hours = seconds / 3600 % 24, minutes = seconds / 60 % 60;
        if (days > 99) return "over 99 days";
        if (days > 0) return days + "d " + hours + "h";
        if (hours > 0) return hours + "h " + minutes + "m";
        if (minutes > 0) return minutes + "m " + seconds % 60 + "s";
        return seconds + "s";
    }
}
