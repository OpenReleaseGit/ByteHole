package app.bytehole.engine;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Decides which downloads run when only so many may run at once. */
final class Lineup {
    /** One download that wants to run, in queue order. {@code slow} means it has been getting almost nothing. */
    record Slot(String id, boolean running, boolean slow) {}

    private Lineup() {}

    /** The downloads that should be running. A stuck one keeps running but gives its place to the next in line. */
    static Set<String> choose(List<Slot> wanting, int limit) {
        Set<String> chosen = new HashSet<>();
        int used = 0;
        for (Slot slot : wanting) {
            if (limit == 0 || used < limit) {
                chosen.add(slot.id());
                if (!(slot.running() && slot.slow())) used++;
            }
        }
        return chosen;
    }
}
