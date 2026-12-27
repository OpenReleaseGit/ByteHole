package app.bytehole.dht;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * The torrents heard of whose description is still to be fetched. The DHT names far more than anyone could look up, so
 * this decides which are worth a try: each only once, the likeliest first, no more at a time and per minute than the
 * user allows, and not again for a long while when nobody had it.
 */
class Harvest {
    /**
     * How a torrent was heard of, likeliest to be fetched first. Someone announcing it is there right now. A sample is
     * what a node holds announcements for. A question is the weakest: libtorrent also asks for made-up torrents to find
     * its way around the DHT, so many of those lead nowhere.
     */
    enum Heard { ANNOUNCED, SAMPLED, ASKED }

    /** A torrent to look up. {@code peer} is the address of whoever announced it, or null. */
    record Lead(String hash, String peer, Heard heard) {}

    private record Miss(long until, int times) {}

    static final int WAITING = 4000, AT_ONCE = 6, REMEMBERED = 50_000;
    /** How long a torrent nobody answered for is left alone. Doubles with every further miss, up to a week. */
    static final long FIRST_REST = 6 * 3_600_000L, LONGEST_REST = 7 * 24 * 3_600_000L;

    private final LongSupplier clock;
    private final Predicate<String> known;
    private final Map<Heard, Deque<Lead>> waiting = new EnumMap<>(Heard.class);
    private final Map<String, Heard> listed = new HashMap<>();
    private final Map<String, Lead> fetching = new HashMap<>();
    private final Map<String, Miss> missed = lru();
    /** Those just fetched: the index learns of them a moment later than this does. */
    private final Map<String, Boolean> fetched = lru();
    private int perMinute = 30;
    private long nextAt;

    /** {@code clock} tells the time in milliseconds, {@code known} whether the index has a torrent already. */
    Harvest(LongSupplier clock, Predicate<String> known) {
        this.clock = clock;
        this.known = known;
        for (Heard heard : Heard.values()) waiting.put(heard, new ArrayDeque<>());
    }

    private static <V> Map<String, V> lru() {
        return new LinkedHashMap<>(256, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, V> eldest) { return size() > REMEMBERED; }
        };
    }

    synchronized void rate(int perMinute) { this.perMinute = Math.max(1, perMinute); }

    /**
     * Takes a torrent in unless it is waiting, being fetched, known, or resting after a miss. One that waits already
     * moves up when it is now heard of in a better way. When the list is full, a likelier one takes the place of the
     * least likely, and a fresh announcement that of the oldest.
     */
    synchronized boolean offer(String hash, String peer, Heard heard) {
        Heard before = listed.get(hash);
        if (before != null) {
            if (heard.compareTo(before) >= 0) return false;
            waiting.get(before).removeIf(lead -> lead.hash().equals(hash));
            listed.remove(hash);
        } else {
            if (fetching.containsKey(hash) || known.test(hash) || fetched.containsKey(hash)) return false;
            Miss miss = missed.get(hash);
            if (miss != null && clock.getAsLong() < miss.until()) return false;
        }
        if (listed.size() >= WAITING && !makeRoom(heard)) return false;
        Lead lead = new Lead(hash, peer, heard);
        if (heard == Heard.ANNOUNCED) waiting.get(heard).addFirst(lead);
        else waiting.get(heard).addLast(lead);
        listed.put(hash, heard);
        return true;
    }

    private boolean makeRoom(Heard heard) {
        Heard[] all = Heard.values();
        for (int i = all.length - 1; i >= heard.ordinal(); i--) {
            if (all[i] == heard && heard != Heard.ANNOUNCED) return false;
            Lead out = waiting.get(all[i]).pollLast();
            if (out != null) {
                listed.remove(out.hash());
                return true;
            }
        }
        return false;
    }

    /**
     * The next torrent to fetch, or null when nothing waits or the limits say not yet. Without {@code cold}, only one
     * that came with a peer is given out. The caller reports back with {@link #done}.
     */
    synchronized Lead next(boolean cold) {
        long now = clock.getAsLong();
        if (fetching.size() >= AT_ONCE || now < nextAt) return null;
        for (Heard heard : Heard.values()) {
            if (!cold && heard != Heard.ANNOUNCED) break;
            Lead lead = waiting.get(heard).pollFirst();
            if (lead == null) continue;
            listed.remove(lead.hash());
            fetching.put(lead.hash(), lead);
            nextAt = now + 60_000L / perMinute;
            return lead;
        }
        return null;
    }

    synchronized void done(String hash, boolean found) {
        if (fetching.remove(hash) == null) return;
        if (found) {
            missed.remove(hash);
            fetched.put(hash, true);
            return;
        }
        Miss before = missed.get(hash);
        int times = before == null ? 1 : before.times() + 1;
        missed.put(hash, new Miss(clock.getAsLong() + Math.min(LONGEST_REST, FIRST_REST << Math.min(6, times - 1)), times));
    }

    /** Puts back what was being fetched when the network went away, so a pause costs nothing. */
    synchronized void release() {
        for (Lead lead : fetching.values()) {
            if (listed.size() < WAITING && listed.putIfAbsent(lead.hash(), lead.heard()) == null) waiting.get(lead.heard()).addFirst(lead);
        }
        fetching.clear();
    }

    /** Forgets what is waiting and what was fetched, for when the index is emptied. Misses stay: those torrents are as dead as before. */
    synchronized void forget() {
        waiting.values().forEach(Deque::clear);
        listed.clear();
        fetched.clear();
    }

    synchronized int queued() { return listed.size(); }

    /** How many wait that are likely to be real, which is what tells whether more need to be looked for. */
    synchronized int likely() { return listed.size() - waiting.get(Heard.ASKED).size(); }

    synchronized int fetching() { return fetching.size(); }
}
