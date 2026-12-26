package app.bytehole.ai;

import app.bytehole.core.Log;
import app.bytehole.win.Windows;
import com.sun.management.OperatingSystemMXBean;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** What kind of PC this is and how busy it is, as far as it matters to downloads. Holds no names or serial numbers. */
final class Computer {
    private static final long KEEP_MILLIS = 600_000;

    private final Path script;
    private Map<String, Object> hardware = Map.of();
    private long readAt;

    Computer(Path data) { this.script = data.resolve("sysinfo.ps1"); }

    synchronized Map<String, Object> describe(Path downloadDir) throws InterruptedException {
        var os = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("system", System.getProperty("os.name") + " " + System.getProperty("os.version"));
        facts.put("cpu_cores", os.getAvailableProcessors());
        facts.put("cpu_load_percent", Math.round(os.getCpuLoad() * 100));
        facts.put("memory_bytes", os.getTotalMemorySize());
        facts.put("memory_free_bytes", os.getFreeMemorySize());
        if (Windows.PRESENT && System.currentTimeMillis() - readAt > KEEP_MILLIS) {
            hardware = read(downloadDir);
            readAt = System.currentTimeMillis();
        }
        facts.putAll(hardware);
        return facts;
    }

    private Map<String, Object> read(Path downloadDir) throws InterruptedException {
        Map<String, Object> values = new LinkedHashMap<>();
        try (InputStream in = Computer.class.getResourceAsStream("/sysinfo.ps1")) {
            Files.copy(in, script, StandardCopyOption.REPLACE_EXISTING);
            Path output = Files.createTempFile("bytehole", ".txt");
            try {
                ProcessBuilder builder = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", script.toString())
                        .redirectErrorStream(true).redirectOutput(output.toFile());
                builder.environment().put("BYTEHOLE_FOLDER", downloadDir.toString());
                Process process = builder.start();
                process.getOutputStream().close();
                if (!process.waitFor(25, TimeUnit.SECONDS)) process.destroyForcibly();
                new String(Files.readAllBytes(output), StandardCharsets.UTF_8).lines().forEach(line -> {
                    int split = line.indexOf('=');
                    if (split > 0 && split < line.length() - 1) values.put(line.substring(0, split).strip(), line.substring(split + 1).strip());
                });
            } finally {
                Files.deleteIfExists(output);
            }
        } catch (IOException e) {
            Log.error("Could not read the system details", e);
        }
        return values;
    }
}
