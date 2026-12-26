package app.bytehole;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Config;
import app.bytehole.engine.Downloads;
import app.bytehole.engine.SessionView;
import app.bytehole.engine.TorrentView;
import app.bytehole.win.DefenderWatch;
import java.lang.reflect.Proxy;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SecurityAlertsTest {
    @TempDir Path temp;
    private final List<Object> letGo = new ArrayList<>();
    private final List<String> alerts = new ArrayList<>();

    @Test
    void tellsOnceAboutAFileOfADownloadAndRemembersIt() throws Exception {
        Path pack = Files.createDirectories(temp.resolve("files/pack"));
        Path kept = Files.writeString(pack.resolve("kept.exe"), "x"), gone = pack.resolve("gone.exe");
        Security security = security();
        List<DefenderWatch.Finding> findings = List.of(new DefenderWatch.Finding(Instant.EPOCH, "Bad", List.of(kept, gone, temp.resolve("elsewhere.exe"))));
        security.hear(findings);
        security.hear(findings);
        assertEquals(2, alerts.size(), alerts::toString);
        assertTrue(alerts.get(0).startsWith("Defender blocked kept.exe") && alerts.get(1).startsWith("Defender removed gone.exe"), alerts::toString);
        assertEquals(Set.of(kept, gone), letGo.getFirst());
        assertEquals(Set.copyOf(security.alerts()), Set.copyOf(security().alerts()));
        security.dismiss("t1");
        assertTrue(security().alerts().isEmpty());
    }

    @Test
    void marksAFinishedDownloadOnceItHasSettled() throws Exception {
        Files.writeString(Files.createDirectories(temp.resolve("files/pack")).resolve("a.txt"), "x");
        Security security = security();
        List<TorrentView> torrents = List.of(torrent());
        security.markFinished(torrents, 1000);
        assertFalse(Files.exists(temp.resolve("marked.txt")));
        security.markFinished(torrents, 20_000);
        assertEquals("t1", Files.readString(temp.resolve("marked.txt")));
    }

    private Security security() {
        SessionView view = with(SessionView.EMPTY, Map.of("torrents", List.of(torrent())));
        Downloads downloads = (Downloads) Proxy.newProxyInstance(Downloads.class.getClassLoader(), new Class<?>[] {Downloads.class}, (p, method, args) -> {
            if (method.getName().equals("letGo")) letGo.add(args[0]);
            return method.getName().equals("view") ? view : null;
        });
        return new Security(temp, new Config(temp.resolve("settings")), downloads, text -> { }, alerts::add);
    }

    private TorrentView torrent() {
        return new TorrentView("t1", "pack", TorrentView.Phase.SEEDING, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                null, null, temp.resolve("files").toString(), List.of(), List.of(), null);
    }

    /** A copy of a record with some of its values replaced. */
    @SuppressWarnings("unchecked")
    private static <T extends Record> T with(T record, Map<String, Object> changes) {
        try {
            RecordComponent[] parts = record.getClass().getRecordComponents();
            Object[] values = new Object[parts.length];
            Class<?>[] types = new Class<?>[parts.length];
            for (int i = 0; i < parts.length; i++) {
                types[i] = parts[i].getType();
                values[i] = changes.containsKey(parts[i].getName()) ? changes.get(parts[i].getName()) : parts[i].getAccessor().invoke(record);
            }
            return (T) record.getClass().getDeclaredConstructor(types).newInstance(values);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
