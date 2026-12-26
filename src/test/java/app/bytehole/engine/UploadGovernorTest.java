package app.bytehole.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class UploadGovernorTest {
    @Test
    void staysUnlimitedOnAQuietLine() {
        UploadGovernor g = new UploadGovernor();
        for (int i = 0; i < 50; i++) assertEquals(0, g.update(20 + i % 5, 2_000_000));
    }

    @Test
    void backsOffWhenUploadsQueueUpAndRecovers() {
        UploadGovernor g = new UploadGovernor();
        g.update(20, 1_000_000);
        int first = g.update(300, 1_000_000);
        assertEquals(850_000, first, 1000);
        int second = g.update(300, first);
        assertTrue(second < first);
        int limit = second;
        for (int i = 0; i < 40 && limit != 0; i++) limit = g.update(21, Math.min(limit, 1_000_000));
        assertEquals(0, limit);
    }

    @Test
    void neverStarvesTheUploadsThatEarnDownloads() {
        UploadGovernor g = new UploadGovernor();
        g.update(20, 1_000_000);
        int limit = 1_000_000;
        for (int i = 0; i < 30; i++) limit = g.update(500, limit);
        assertTrue(limit >= 350_000, "cap was " + limit);
    }

    @Test
    void ignoresFailedProbes() {
        UploadGovernor g = new UploadGovernor();
        assertEquals(0, g.update(0, 5_000_000));
    }
}
