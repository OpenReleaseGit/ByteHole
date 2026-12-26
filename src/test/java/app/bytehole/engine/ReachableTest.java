package app.bytehole.engine;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ReachableTest {
    @Test
    void onlyInternetPeersProveThePortIsOpen() {
        assertTrue(TorrentEngine.isPublic("84.12.3.4"));
        assertTrue(TorrentEngine.isPublic("2a00:1450::1"));
        for (String local : new String[] {"127.0.0.1", "192.168.1.9", "10.0.0.2", "172.16.4.4", "::1", "fe80::1", "fd00::5", "junk"}) {
            assertFalse(TorrentEngine.isPublic(local), local);
        }
    }
}
