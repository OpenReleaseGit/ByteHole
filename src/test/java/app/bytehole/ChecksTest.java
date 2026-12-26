package app.bytehole;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import app.bytehole.core.Config;
import app.bytehole.engine.Downloads;
import app.bytehole.engine.SessionView;
import app.bytehole.net.Link;
import app.bytehole.net.WifiTest;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChecksTest {
    @TempDir Path temp;

    @Test
    void holdsDownloadsForATestAndAlwaysLetsGo() throws Exception {
        List<Object> calls = new CopyOnWriteArrayList<>();
        Downloads downloads = (Downloads) Proxy.newProxyInstance(Downloads.class.getClassLoader(), new Class<?>[] {Downloads.class}, (p, method, args) -> {
            if (method.getName().equals("quiet")) calls.add(args[0]);
            return method.getName().equals("view") ? SessionView.EMPTY : null;
        });
        Checks checks = new Checks(downloads, new Config(temp.resolve("settings")), () -> Link.UNKNOWN, message -> { });
        checks.start(Checks.Kind.WIFI);
        for (int i = 0; i < 100 && checks.running() != null; i++) Thread.sleep(50);
        assertNull(checks.running());
        assertEquals(List.of(true, false), calls);
        assertEquals(WifiTest.State.FAILED, checks.wifi.result().state());

        Checks broken = new Checks(downloads, new Config(temp.resolve("settings")), () -> { throw new IllegalStateException("test"); }, message -> { });
        broken.start(Checks.Kind.WIFI);
        for (int i = 0; i < 100 && broken.running() != null; i++) Thread.sleep(50);
        assertEquals(List.of(true, false, true, false), calls);
    }
}
