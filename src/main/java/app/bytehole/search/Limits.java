package app.bytehole.search;

import app.bytehole.core.Config;
import app.bytehole.core.Settings;
import java.time.Duration;

/** The user's limits for every provider, read afresh each time so that changes count at once. */
record Limits(Config config) {
    /** How long one search may take before the provider is given up on. */
    Duration patience() { return Duration.ofSeconds(Settings.number(config, "providerSeconds")); }

    /** How long a page that was already read is used again. Zero turns that off. */
    Duration keep() { return Duration.ofMinutes(Settings.number(config, "providerCacheMinutes")); }

    /** The least time between two requests to the same provider. */
    Duration gap() { return Duration.ofMillis(Settings.number(config, "providerGapMs")); }
}
