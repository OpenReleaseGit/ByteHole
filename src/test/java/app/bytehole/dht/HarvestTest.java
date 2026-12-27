package app.bytehole.dht;

import static app.bytehole.dht.Harvest.Heard.ANNOUNCED;
import static app.bytehole.dht.Harvest.Heard.ASKED;
import static app.bytehole.dht.Harvest.Heard.SAMPLED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class HarvestTest {
    private final AtomicLong now = new AtomicLong(1_000_000);
    private final Set<String> indexed = new HashSet<>();
    private final Harvest harvest = new Harvest(now::get, indexed::contains);

    private static String hash(int n) { return String.format("%040x", n); }

    @Test
    void takesEachTorrentOnlyOnce() {
        indexed.add(hash(9));

        assertTrue(harvest.offer(hash(1), null, SAMPLED));
        assertFalse(harvest.offer(hash(1), null, SAMPLED), "already waiting");
        assertFalse(harvest.offer(hash(1), null, ASKED), "already waiting, whoever names it");
        assertFalse(harvest.offer(hash(9), null, SAMPLED), "already in the index");
        assertEquals(1, harvest.queued());

        assertEquals(hash(1), harvest.next(true).hash());
        assertFalse(harvest.offer(hash(1), null, SAMPLED), "being fetched");
        harvest.done(hash(1), true);
        assertFalse(harvest.offer(hash(1), null, SAMPLED), "just fetched, even before the index has written it");
        assertEquals(0, harvest.queued());
    }

    @Test
    void startsNoMorePerMinuteThanAllowed() {
        harvest.rate(60);
        for (int i = 0; i < 5; i++) harvest.offer(hash(i), null, SAMPLED);

        assertNotNull(harvest.next(true));
        assertNull(harvest.next(true), "the second has to wait a second");
        now.addAndGet(999);
        assertNull(harvest.next(true));
        now.addAndGet(1);
        assertNotNull(harvest.next(true));

        harvest.rate(6);
        now.addAndGet(1_000);
        assertNotNull(harvest.next(true), "the old pace still applied to this one");
        now.addAndGet(9_999);
        assertNull(harvest.next(true), "six a minute is one every ten seconds");
        now.addAndGet(1);
        assertNotNull(harvest.next(true));
    }

    @Test
    void fetchesOnlyAFewAtATime() {
        harvest.rate(240);
        for (int i = 0; i < Harvest.AT_ONCE + 2; i++) harvest.offer(hash(i), null, SAMPLED);
        for (int i = 0; i < Harvest.AT_ONCE; i++) {
            assertNotNull(harvest.next(true));
            now.addAndGet(1_000);
        }
        assertNull(harvest.next(true), "all places are taken");
        assertEquals(Harvest.AT_ONCE, harvest.fetching());

        harvest.done(hash(0), false);
        assertNotNull(harvest.next(true));
    }

    @Test
    void leavesADeadTorrentAloneForLongerEachTime() {
        harvest.rate(240);
        harvest.offer(hash(1), null, SAMPLED);
        harvest.next(true);
        harvest.done(hash(1), false);

        assertFalse(harvest.offer(hash(1), null, SAMPLED), "nobody had it a moment ago");
        now.addAndGet(Harvest.FIRST_REST - 1);
        assertFalse(harvest.offer(hash(1), "10.0.0.1:6881", ANNOUNCED));
        now.addAndGet(1);
        assertTrue(harvest.offer(hash(1), null, SAMPLED), "worth another try after a rest");

        harvest.next(true);
        harvest.done(hash(1), false);
        now.addAndGet(Harvest.FIRST_REST);
        assertFalse(harvest.offer(hash(1), null, SAMPLED), "the second rest is twice as long");
        now.addAndGet(Harvest.FIRST_REST);
        assertTrue(harvest.offer(hash(1), null, SAMPLED));

        for (int i = 0; i < 20; i++) {
            now.addAndGet(1_000);
            harvest.next(true);
            harvest.done(hash(1), false);
            now.addAndGet(Harvest.LONGEST_REST);
            assertTrue(harvest.offer(hash(1), null, SAMPLED), "a rest never lasts longer than a week");
        }
    }

    @Test
    void holdsNoMoreThanItsLimitAndPrefersTorrentsWithAPeer() {
        for (int i = 0; i < Harvest.WAITING + 50; i++) harvest.offer(hash(i), null, SAMPLED);
        assertEquals(Harvest.WAITING, harvest.queued());
        assertFalse(harvest.offer(hash(90_000), null, SAMPLED), "full");

        assertTrue(harvest.offer(hash(90_001), "10.0.0.1:6881", ANNOUNCED), "one that comes with a peer still gets in");
        assertEquals(Harvest.WAITING, harvest.queued());
        assertEquals(new Harvest.Lead(hash(90_001), "10.0.0.1:6881", ANNOUNCED), harvest.next(true), "and goes first");
        assertTrue(harvest.offer(hash(Harvest.WAITING - 1), null, SAMPLED), "the last one waiting made room for it");
    }

    @Test
    void triesTheLikeliestFirst() {
        harvest.rate(240);
        assertTrue(harvest.offer(hash(1), null, ASKED));
        assertTrue(harvest.offer(hash(2), null, ASKED));
        assertTrue(harvest.offer(hash(3), null, SAMPLED));
        assertTrue(harvest.offer(hash(4), "10.0.0.1:6881", ANNOUNCED));
        assertTrue(harvest.offer(hash(5), "10.0.0.2:6881", ANNOUNCED));
        assertFalse(harvest.offer(hash(3), null, ASKED), "waiting already, and no better than before");
        assertTrue(harvest.offer(hash(2), "10.0.0.3:6881", ANNOUNCED), "someone has it after all, so it moves up");
        assertEquals(5, harvest.queued());
        assertEquals(4, harvest.likely());

        StringBuilder order = new StringBuilder();
        for (Harvest.Lead lead; (lead = harvest.next(true)) != null; now.addAndGet(1_000)) {
            order.append(Integer.parseInt(lead.hash(), 16));
            harvest.done(lead.hash(), true);
        }
        assertEquals("25431", order.toString(), "the newest announcement, then the samples, then what was only asked about");
    }

    @Test
    void aFullListDropsWhatWasOnlyAskedAboutFirst() {
        for (int i = 0; i < Harvest.WAITING; i++) harvest.offer(hash(i), null, i % 2 == 0 ? SAMPLED : ASKED);
        assertFalse(harvest.offer(hash(90_000), null, ASKED), "full");
        assertTrue(harvest.offer(hash(90_001), null, SAMPLED), "a sample is worth more than a question");
        assertEquals(Harvest.WAITING, harvest.queued());
        assertEquals(Harvest.WAITING / 2 + 1, harvest.likely());
        assertTrue(harvest.offer(hash(Harvest.WAITING - 1), null, SAMPLED), "the last question made room");
    }

    @Test
    void withoutTheDhtOnlyATorrentWithAPeerIsGivenOut() {
        harvest.rate(240);
        harvest.offer(hash(1), null, SAMPLED);
        assertNull(harvest.next(false), "nobody to ask who has it");
        harvest.offer(hash(2), "10.0.0.1:6881", ANNOUNCED);
        assertEquals(hash(2), harvest.next(false).hash());
        now.addAndGet(1_000);
        assertNull(harvest.next(false));
        assertEquals(hash(1), harvest.next(true).hash());
    }

    @Test
    void aPauseGivesBackWhatWasBeingFetched() {
        harvest.rate(240);
        harvest.offer(hash(1), null, SAMPLED);
        harvest.offer(hash(2), null, SAMPLED);
        harvest.next(true);
        assertEquals(1, harvest.queued());

        harvest.release();
        assertEquals(2, harvest.queued());
        assertEquals(0, harvest.fetching());
        harvest.done(hash(1), false);
        now.addAndGet(1_000);
        assertEquals(hash(1), harvest.next(true).hash(), "it was not written off");

        harvest.forget();
        assertEquals(0, harvest.queued());
    }
}
