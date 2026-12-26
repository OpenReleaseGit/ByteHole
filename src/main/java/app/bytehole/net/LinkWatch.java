package app.bytehole.net;

import app.bytehole.core.Log;
import app.bytehole.win.Windows;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Asks Windows about the active network adapter every half minute. */
public final class LinkWatch {
    private static final long EVERY_MILLIS = 30_000;

    private final Path script;
    private volatile Link link = Link.UNKNOWN;

    public LinkWatch(Path dataDir) {
        this.script = dataDir.resolve("netinfo.ps1");
        if (Windows.PRESENT) Thread.ofVirtual().name("link-watch").start(this::loop);
    }

    public Link link() { return link; }

    private void loop() {
        try (InputStream in = LinkWatch.class.getResourceAsStream("/netinfo.ps1")) {
            Files.copy(in, script, StandardCopyOption.REPLACE_EXISTING);
            while (true) {
                link = read();
                Thread.sleep(EVERY_MILLIS);
            }
        } catch (IOException e) {
            Log.error("Could not read the network adapter", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Link read() throws IOException, InterruptedException {
        Process process = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                "-File", script.toString()).redirectErrorStream(true).start();
        process.getOutputStream().close();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(20, TimeUnit.SECONDS)) process.destroyForcibly();
        Map<String, String> values = new HashMap<>();
        output.lines().forEach(line -> {
            int split = line.indexOf('=');
            if (split > 0) values.put(line.substring(0, split).strip(), line.substring(split + 1).strip());
        });
        return Link.parse(values);
    }
}
