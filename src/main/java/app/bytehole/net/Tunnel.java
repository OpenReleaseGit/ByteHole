package app.bytehole.net;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.win.Windows;
import java.io.BufferedReader;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A free Cloudflare "quick tunnel": a public https address that leads to one port on this PC, without an account and
 * without opening the router or the firewall. Cloudflare's own program, cloudflared, keeps it open. It is fetched from
 * Cloudflare's GitHub releases the first time. Cloudflare picks a new random address every time that program starts.
 */
public final class Tunnel {
    private static final String RELEASE = "https://api.github.com/repos/cloudflare/cloudflared/releases/latest";
    private static final String ASSET = "cloudflared-windows-amd64.exe", FROM = "https://github.com/cloudflare/cloudflared/releases/download/";
    private static final Pattern ADDRESS = Pattern.compile("https://(?!api\\.)[a-z0-9-]+\\.trycloudflare\\.com(?![\\w.-])");
    private static final Pattern METRICS = Pattern.compile("Starting metrics server on (127\\.0\\.0\\.1:\\d+)");
    private static final Duration PATIENCE = Duration.ofSeconds(60);
    /** A dropped line comes back with the same address, so a phone's page survives a router restart. */
    private static final Duration LOST = Duration.ofMinutes(10);
    /** Cloudflare supports a version for one year. */
    private static final Duration STALE = Duration.ofDays(60);
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private final Path folder;
    private final List<String> given;
    private Thread keeper;
    private volatile String address;
    private volatile boolean failing;

    public Tunnel(Path folder) {
        // For trying it on other systems: the program to run instead of the fetched one.
        this(folder, System.getProperty("bytehole.cloudflared") == null ? null : List.of(System.getProperty("bytehole.cloudflared")));
    }

    Tunnel(Path folder, List<String> given) {
        this.folder = folder;
        this.given = given;
    }

    /** Opens the way to a port on this PC, and keeps it open until {@link #stop}. */
    public synchronized void start(int port) {
        stop();
        keeper = Thread.ofVirtual().name("tunnel").start(() -> keep(port));
    }

    public synchronized void stop() {
        if (keeper == null) return;
        keeper.interrupt();
        try {
            keeper.join(Duration.ofSeconds(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        keeper = null;
        address = null;
        failing = false;
    }

    /** The public address, or null while there is none that works. */
    public String address() { return address; }

    /** True when the last try did not work. Another one follows by itself. */
    public boolean isFailing() { return failing; }

    private void keep(int port) {
        long pause = 5;
        try {
            while (true) {
                Instant began = Instant.now();
                try {
                    run(port);
                } catch (IOException e) {
                    Log.info("Cloudflare Tunnel: " + e.getMessage());
                }
                address = null;
                failing = true;
                pause = Duration.between(began, Instant.now()).compareTo(LOST) > 0 ? 5 : Math.min(pause * 2, 300);
                Thread.sleep(Duration.ofSeconds(pause));
            }
        } catch (InterruptedException e) {
            // Switched off.
        }
    }

    /** Runs the program once. Returns only by failing. */
    private void run(int port) throws IOException, InterruptedException {
        Files.createDirectories(folder);
        endLeftover();
        List<String> command = new ArrayList<>(given != null ? given : List.of(program().toString()));
        // An empty settings file, because the user's own one for cloudflared would take the place of this tunnel.
        Path settings = folder.resolve("tunnel.yml");
        Files.writeString(settings, "{}\n");
        command.addAll(List.of("tunnel", "--config", settings.toString(), "--no-autoupdate", "--metrics", "127.0.0.1:0", "--url", "http://127.0.0.1:" + port));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().keySet().removeIf(name -> name.toUpperCase(java.util.Locale.ROOT).startsWith("TUNNEL_"));
        Process process = builder.start();
        Said said = new Said();
        try {
            Files.writeString(leftover(), Long.toString(process.pid()));
            Thread.ofVirtual().name("tunnel-output").start(() -> read(process, said));
            Instant works = Instant.now();
            boolean worked = false;
            while (true) {
                if (!process.isAlive()) throw new IOException("the program stopped. " + said.last);
                Duration without = Duration.between(works, Instant.now());
                if (said.address != null && said.metrics != null && isReady(said.metrics)) {
                    works = Instant.now();
                    worked = true;
                    failing = false;
                    address = said.address;
                } else if (without.compareTo(worked ? LOST : PATIENCE) > 0) {
                    throw new IOException("no connection. " + said.last);
                } else if (without.compareTo(PATIENCE) > 0) {
                    address = null;
                    failing = true;
                }
                Thread.sleep(worked ? 5000 : 500);
            }
        } finally {
            process.destroy();
            // Its file can only be replaced or deleted once it is gone.
            process.onExit().completeOnTimeout(process, 2, java.util.concurrent.TimeUnit.SECONDS).join();
            if (process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(leftover());
        }
    }

    /** What the program has written so far. */
    private static final class Said {
        volatile String address, metrics, last = "";
    }

    private static void read(Process process, Said said) {
        try (BufferedReader lines = process.inputReader(StandardCharsets.UTF_8)) {
            for (String line; (line = lines.readLine()) != null; ) {
                if (said.address == null) said.address = address(line);
                Matcher metrics = METRICS.matcher(line);
                if (metrics.find()) said.metrics = metrics.group(1);
                if (line.contains(" ERR ") || line.startsWith("failed") || line.contains("provisioning failed")) said.last = line;
            }
        } catch (IOException e) {
            // The program was stopped.
        }
    }

    static String address(String line) {
        Matcher m = ADDRESS.matcher(line);
        return m.find() ? m.group() : null;
    }

    /** Asks the program whether it is connected to Cloudflare. */
    private static boolean isReady(String metrics) throws InterruptedException {
        try {
            HttpRequest ask = HttpRequest.newBuilder(URI.create("http://" + metrics + "/ready")).timeout(Duration.ofSeconds(3)).build();
            return CLIENT.send(ask, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (IOException e) {
            return false;
        }
    }

    private Path leftover() { return folder.resolve("tunnel.pid"); }

    /** Ends the program of an earlier run that ended without closing it. */
    private void endLeftover() throws IOException {
        if (!Files.exists(leftover())) return;
        try {
            ProcessHandle.of(Long.parseLong(Files.readString(leftover()).strip()))
                    .filter(p -> p.info().command().map(c -> Path.of(c).getFileName().toString().startsWith("cloudflared")).orElse(false))
                    .ifPresent(ProcessHandle::destroyForcibly);
        } catch (NumberFormatException e) {
            // An unfinished note; there is nothing to end.
        }
        Files.deleteIfExists(leftover());
    }

    // ---- Cloudflare's program ----

    record Release(String url, String sha256) {}

    private Path program() throws IOException, InterruptedException {
        if (!Windows.PRESENT) throw new IOException("cloudflared is only fetched on Windows");
        Path file = folder.resolve("cloudflared.exe");
        boolean have = Files.isRegularFile(file);
        if (have && Files.getLastModifiedTime(file).toInstant().isAfter(Instant.now().minus(STALE))) return file;
        try {
            fetch(file);
        } catch (IOException e) {
            if (!have) throw new IOException("the program could not be fetched: " + e.getMessage(), e);
            Log.info("Keeping the present cloudflared: " + e.getMessage());
        }
        return file;
    }

    private void fetch(Path file) throws IOException, InterruptedException {
        Release release = release(Json.parse(Web.get(RELEASE).text()));
        Path part = folder.resolve("cloudflared.part");
        try {
            Web.save(release.url(), part);
            if (!release.sha256().equalsIgnoreCase(sha256(part))) throw new IOException("the file does not match Cloudflare's checksum");
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /** Finds the Windows program in GitHub's answer. Without a checksum to compare, it is not used. */
    static Release release(Object answer) throws IOException {
        if (answer instanceof Map<?, ?> latest && latest.get("assets") instanceof List<?> assets) {
            for (Object one : assets) {
                if (one instanceof Map<?, ?> asset && ASSET.equals(asset.get("name")) && asset.get("browser_download_url") instanceof String url
                        && url.startsWith(FROM) && asset.get("digest") instanceof String digest && digest.matches("sha256:[0-9a-fA-F]{64}")) {
                    return new Release(url, digest.substring(7));
                }
            }
        }
        throw new IOException("GitHub lists no Windows program with a checksum");
    }

    static String sha256(Path file) throws IOException {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            try (DigestInputStream in = new DigestInputStream(Files.newInputStream(file), sha)) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
