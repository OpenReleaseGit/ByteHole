package app.bytehole.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks GitHub Releases (with SHA-256 verification, modeled on Inkframe Studio) and falls back to the
 * repository's {@code main} branch for newer {@code ByteHole-Setup.exe} builds, streams downloads with
 * live progress, and hands off staged updates cleanly to the Windows launcher.
 */
public final class Updater implements AutoCloseable {
    private static final String REPO = "zodyking/ByteHole";
    private static final String ASSET_NAME = "ByteHole-Setup.exe";
    private static final String DEFAULT_RELEASES_URL = "https://api.github.com/repos/" + REPO + "/releases?per_page=20";
    private static final String OFFICIAL_DOWNLOAD_PREFIX = "https://github.com/" + REPO + "/releases/download/";
    private static final String DEFAULT_MAIN_POM_URL = "https://raw.githubusercontent.com/" + REPO + "/main/pom.xml";
    private static final String DEFAULT_MAIN_EXE_URL = "https://github.com/" + REPO + "/raw/main/" + ASSET_NAME;
    private static final long CHECK_INTERVAL_MS = 10 * 60_000L;
    private static final long LOOK_THROTTLE_MS = 60_000L;
    private static final long RETRY_INTERVAL_MS = 3 * 60_000L;
    private static final long MAX_EXE_BYTES = 250L << 20;
    private static final Pattern SEMVER = Pattern.compile("^v?(\\d+)\\.(\\d+)\\.(\\d+)$");
    private static final Pattern POM_VERSION = Pattern.compile("<version>\\s*(\\d+\\.\\d+\\.\\d+)\\s*</version>");
    private static final Pattern SHA256_DIGEST = Pattern.compile("^sha256:([0-9a-fA-F]{64})$");

    public record Candidate(String version, String url, long size, String sha256, String notes, String source, String publishedAt) {}

    public record Snapshot(
            boolean can,
            String version,
            String state,
            Candidate latest,
            long done,
            String error,
            long checked,
            String problem,
            int holding) {}

    private final Path updateDir;
    private final boolean can;
    private final String currentVersion;
    private final String releasesUrl;
    private final String allowedDownloadPrefix;
    private final String mainPomUrl;
    private final String mainExeUrl;
    private final IntSupplier activeDownloads;
    private final Consumer<Path> launcherHandoff;
    private final HttpClient http;
    private final ScheduledExecutorService scheduler;

    private volatile String state = "idle"; // idle | downloading | ready | restarting
    private volatile Candidate latest;
    private volatile Path stagedFile;
    private volatile Candidate stagedCandidate;
    private volatile long done;
    private volatile String error = "";
    private volatile long checked;
    private volatile long tried;
    private volatile String problem = "";
    private volatile boolean checking;

    public Updater(Path dataDir, IntSupplier activeDownloads) {
        this(
                dataDir.resolve("update"),
                detectCanUpdate(),
                detectCurrentVersion(),
                prop("bytehole.update.feed", "BYTEHOLE_UPDATE_FEED", DEFAULT_RELEASES_URL),
                prop("bytehole.update.mainPom", "BYTEHOLE_UPDATE_MAIN_POM", DEFAULT_MAIN_POM_URL),
                prop("bytehole.update.mainExe", "BYTEHOLE_UPDATE_MAIN_EXE", DEFAULT_MAIN_EXE_URL),
                activeDownloads,
                Updater::emitLauncherUpdate);
    }

    Updater(
            Path updateDir,
            boolean can,
            String currentVersion,
            String releasesUrl,
            String mainPomUrl,
            String mainExeUrl,
            IntSupplier activeDownloads,
            Consumer<Path> launcherHandoff) {
        this.updateDir = updateDir;
        this.can = can;
        this.currentVersion = currentVersion;
        this.releasesUrl = releasesUrl;
        this.allowedDownloadPrefix = releasesUrl.equals(DEFAULT_RELEASES_URL)
                ? OFFICIAL_DOWNLOAD_PREFIX
                : originOf(releasesUrl);
        this.mainPomUrl = mainPomUrl;
        this.mainExeUrl = mainExeUrl;
        this.activeDownloads = activeDownloads == null ? () -> 0 : activeDownloads;
        this.launcherHandoff = launcherHandoff == null ? Updater::emitLauncherUpdate : launcherHandoff;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> Thread.ofVirtual().name("updater").unstarted(r));
        if (can) {
            cleanStaleFiles();
            scheduler.scheduleAtFixedRate(this::periodicCheck, 5, 15, TimeUnit.SECONDS);
        }
    }

    private static String prop(String sysProp, String env, String fallback) {
        String v = System.getProperty(sysProp);
        if (v != null && !v.isBlank()) return v.strip();
        v = System.getenv(env);
        if (v != null && !v.isBlank()) return v.strip();
        return fallback;
    }

    private static boolean detectCanUpdate() {
        return System.getProperty("bytehole.program") != null
                || "true".equalsIgnoreCase(System.getProperty("bytehole.updater"))
                || "1".equals(System.getenv("BYTEHOLE_UPDATER"));
    }

    public static String detectCurrentVersion() {
        String explicit = System.getProperty("bytehole.version", System.getenv("BYTEHOLE_VERSION"));
        if (explicit != null && SEMVER.matcher(explicit.strip()).matches()) return normalizeVersion(explicit);
        try (InputStream in = Updater.class.getResourceAsStream("/META-INF/maven/app.bytehole/bytehole/pom.properties")) {
            if (in != null) {
                Properties props = new Properties();
                props.load(in);
                String v = props.getProperty("version", "").strip();
                if (SEMVER.matcher(v).matches()) return normalizeVersion(v);
            }
        } catch (IOException ignored) {}
        Package pkg = Updater.class.getPackage();
        if (pkg != null && pkg.getImplementationVersion() != null && SEMVER.matcher(pkg.getImplementationVersion().strip()).matches()) {
            return normalizeVersion(pkg.getImplementationVersion());
        }
        try {
            Path pom = Path.of("pom.xml");
            if (Files.isRegularFile(pom)) {
                Matcher m = POM_VERSION.matcher(Files.readString(pom, StandardCharsets.UTF_8));
                if (m.find()) return m.group(1);
            }
        } catch (IOException ignored) {}
        return "0.0.0";
    }

    private static String originOf(String rawUrl) {
        try {
            URI u = URI.create(rawUrl);
            int port = u.getPort();
            return u.getScheme() + "://" + u.getHost() + (port > 0 ? ":" + port : "");
        } catch (IllegalArgumentException e) {
            return OFFICIAL_DOWNLOAD_PREFIX;
        }
    }

    private void cleanStaleFiles() {
        try {
            if (!Files.isDirectory(updateDir)) return;
            try (var stream = Files.list(updateDir)) {
                stream.forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        } catch (IOException ignored) {}
    }

    private void periodicCheck() {
        long elapsed = System.currentTimeMillis() - tried;
        long target = problem.isEmpty() ? CHECK_INTERVAL_MS : RETRY_INTERVAL_MS;
        if (tried == 0 || elapsed >= target) {
            try {
                check();
            } catch (IOException | InterruptedException ignored) {
                if (Thread.currentThread().isInterrupted()) Thread.currentThread().interrupt();
            }
        }
    }

    public static String normalizeVersion(String raw) {
        if (raw == null) return "";
        Matcher m = SEMVER.matcher(raw.strip());
        return m.matches() ? m.group(1) + "." + m.group(2) + "." + m.group(3) : "";
    }

    /** Returns true when semver {@code a} is strictly newer than {@code b}. */
    public static boolean newer(String a, String b) {
        if (a == null || b == null) return false;
        Matcher ma = SEMVER.matcher(a.strip());
        Matcher mb = SEMVER.matcher(b.strip());
        if (!ma.matches() || !mb.matches()) return false;
        for (int i = 1; i <= 3; i++) {
            int x = Integer.parseInt(ma.group(i));
            int y = Integer.parseInt(mb.group(i));
            if (x != y) return x > y;
        }
        return false;
    }

    /** Picks the highest non-draft, non-prerelease GitHub Release that has an uploaded ByteHole-Setup.exe asset. */
    static Candidate pickRelease(Object parsedJson, String allowedPrefix) {
        if (!(parsedJson instanceof List<?> releases)) return null;
        Candidate best = null;
        String lowerPrefix = allowedPrefix.toLowerCase(Locale.ROOT);
        for (Object item : releases) {
            if (!(item instanceof Map<?, ?> rel)) continue;
            if (Boolean.TRUE.equals(rel.get("draft")) || Boolean.TRUE.equals(rel.get("prerelease"))) continue;
            String tag = rel.get("tag_name") instanceof String s ? normalizeVersion(s) : "";
            if (tag.isEmpty()) continue;
            if (!(rel.get("assets") instanceof List<?> assets)) continue;
            for (Object assetObj : assets) {
                if (!(assetObj instanceof Map<?, ?> asset)) continue;
                String name = asset.get("name") instanceof String s ? s : "";
                if (!ASSET_NAME.equals(name)) continue;
                Object assetState = asset.get("state");
                if (assetState != null && !"uploaded".equals(assetState.toString())) continue;
                String dlUrl = asset.get("browser_download_url") instanceof String s ? s : "";
                if (!dlUrl.toLowerCase(Locale.ROOT).startsWith(lowerPrefix)) continue;
                long size = asset.get("size") instanceof Double d ? d.longValue() : -1L;
                if (size <= 0 || size > MAX_EXE_BYTES) continue;
                String digest = asset.get("digest") instanceof String s ? s.strip() : "";
                Matcher dm = SHA256_DIGEST.matcher(digest);
                String sha = dm.matches() ? dm.group(1).toLowerCase(Locale.ROOT) : "";
                String notes = rel.get("body") instanceof String s ? s.strip() : "";
                String published = rel.get("published_at") instanceof String s ? s.strip() : "";
                if (best == null || newer(tag, best.version())) {
                    best = new Candidate(tag, dlUrl, size, sha, notes, "release", published);
                }
            }
        }
        return best;
    }

    public Snapshot status() {
        return new Snapshot(can, currentVersion, state, latest, done, error, checked, problem, Math.max(0, activeDownloads.getAsInt()));
    }

    /** Throttled check triggered when the user focuses the window. */
    public Snapshot look() {
        if (System.currentTimeMillis() - tried > LOOK_THROTTLE_MS) {
            try {
                check();
            } catch (IOException | InterruptedException ignored) {
                if (Thread.currentThread().isInterrupted()) Thread.currentThread().interrupt();
            }
        }
        return status();
    }

    /** Checks GitHub Releases first, falling back to {@code main} branch {@code pom.xml} + {@code ByteHole-Setup.exe}. */
    public synchronized Snapshot check() throws IOException, InterruptedException {
        if (checking) return status();
        checking = true;
        tried = System.currentTimeMillis();
        try {
            Candidate found = null;
            IOException releaseFailure = null;
            try {
                String raw = fetchText(releasesUrl, "application/vnd.github+json");
                Candidate rel = pickRelease(Json.parse(raw), allowedDownloadPrefix);
                if (rel != null && newer(rel.version(), currentVersion)) {
                    found = rel;
                }
            } catch (IOException | IllegalArgumentException e) {
                releaseFailure = e instanceof IOException io ? io : new IOException(e.getMessage(), e);
            }

            if (found == null && mainPomUrl != null && !mainPomUrl.isBlank() && mainExeUrl != null && !mainExeUrl.isBlank()) {
                try {
                    Candidate fromMain = checkMainFallback();
                    if (fromMain != null && newer(fromMain.version(), currentVersion)) {
                        found = fromMain;
                    }
                    releaseFailure = null; // fallback succeeded cleanly
                } catch (IOException e) {
                    if (releaseFailure == null) releaseFailure = e;
                }
            }

            if (releaseFailure != null && found == null) {
                problem = releaseFailure.getMessage();
                Log.info("Update check failed: " + problem);
                throw releaseFailure;
            }

            latest = found;
            checked = System.currentTimeMillis();
            problem = "";
            return status();
        } finally {
            checking = false;
        }
    }

    private Candidate checkMainFallback() throws IOException, InterruptedException {
        String pom = fetchText(mainPomUrl, "text/plain");
        Matcher m = POM_VERSION.matcher(pom);
        if (!m.find()) return null;
        String version = m.group(1);
        if (!newer(version, currentVersion)) return null;
        long size = headContentLength(mainExeUrl);
        return new Candidate(version, mainExeUrl, size, "", "Newer Windows installer available on main branch.", "main", "");
    }

    /** Starts downloading the latest verified installer in the background. */
    public synchronized Snapshot download() throws IOException, InterruptedException {
        if (!can) throw new IOException("In-app updates are available in the installed Windows app.");
        if (state.equals("downloading") || state.equals("restarting")) return status();
        String previous = state;
        state = "downloading";
        error = "";
        done = 0;
        try {
            check();
        } catch (IOException e) {
            state = previous;
            throw e;
        }
        Candidate target = latest;
        if (target == null) {
            state = "idle";
            return status();
        }
        Thread.ofVirtual().name("update-download").start(() -> {
            try {
                Path file = streamDownload(target);
                synchronized (Updater.this) {
                    stagedFile = file;
                    stagedCandidate = target;
                    state = "ready";
                }
            } catch (IOException e) {
                Log.info("Update download failed: " + e.getMessage());
                synchronized (Updater.this) {
                    state = "idle";
                    error = e.getMessage();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                synchronized (Updater.this) {
                    state = "idle";
                    error = "The download was stopped.";
                }
            }
        });
        return status();
    }

    /** Launches the staged installer if no downloads are active (or when {@code force} is true). */
    public synchronized Map<String, Object> installNow(boolean force) throws IOException {
        if (!state.equals("ready") || stagedFile == null || !Files.isRegularFile(stagedFile)) {
            state = "idle";
            throw new IOException("No downloaded update is ready.");
        }
        int active = Math.max(0, activeDownloads.getAsInt());
        if (!force && active > 0) {
            return Map.of("restarting", false, "holding", active);
        }
        // Re-verify SHA-256 right before launching if the release published a digest.
        if (stagedCandidate != null && !stagedCandidate.sha256().isBlank()) {
            String actual = sha256File(stagedFile);
            if (!actual.equalsIgnoreCase(stagedCandidate.sha256())) {
                try { Files.deleteIfExists(stagedFile); } catch (IOException ignored) {}
                stagedFile = null;
                state = "idle";
                throw new IOException("The downloaded installer changed on disk. Try updating again.");
            }
        }
        state = "restarting";
        Path toLaunch = stagedFile;
        scheduler.schedule(() -> launcherHandoff.accept(toLaunch), 500, TimeUnit.MILLISECONDS);
        return Map.of("restarting", true, "holding", 0);
    }

    Path streamDownload(Candidate target) throws IOException, InterruptedException {
        Files.createDirectories(updateDir);
        Path finalFile = updateDir.resolve("ByteHole-Setup-" + target.version() + ".exe");
        Path partFile = updateDir.resolve("ByteHole-Setup-" + target.version() + ".exe.part");
        if (Files.isRegularFile(finalFile) && !target.sha256().isBlank() && sha256File(finalFile).equalsIgnoreCase(target.sha256())) {
            done = Files.size(finalFile);
            return finalFile;
        }
        cleanStaleFiles();

        HttpRequest req = HttpRequest.newBuilder(URI.create(target.url()))
                .timeout(Duration.ofMinutes(10))
                .header("User-Agent", "ByteHole/" + currentVersion)
                .GET().build();
        HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("The download failed (HTTP " + resp.statusCode() + ").");
        }
        long expectedSize = target.size() > 0
                ? target.size()
                : resp.headers().firstValueAsLong("content-length").orElse(-1L);
        if (expectedSize > MAX_EXE_BYTES) {
            throw new IOException("The installer file is unexpectedly large.");
        }
        if (expectedSize > 0 && target.size() <= 0) {
            latest = new Candidate(target.version(), target.url(), expectedSize, target.sha256(), target.notes(), target.source(), target.publishedAt());
        }

        MessageDigest sha = newSha256();
        long written = 0;
        try (InputStream in = resp.body(); OutputStream out = Files.newOutputStream(partFile)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                written += n;
                if (written > MAX_EXE_BYTES || (expectedSize > 0 && written > expectedSize)) {
                    throw new IOException("The download did not match the expected size.");
                }
                out.write(buf, 0, n);
                sha.update(buf, 0, n);
                done = written;
            }
        } catch (IOException e) {
            try { Files.deleteIfExists(partFile); } catch (IOException ignored) {}
            throw e;
        }

        if (written == 0 || (expectedSize > 0 && written != expectedSize)) {
            try { Files.deleteIfExists(partFile); } catch (IOException ignored) {}
            throw new IOException("The download was incomplete.");
        }
        String actualSha = HexFormat.of().formatHex(sha.digest());
        if (!target.sha256().isBlank() && !actualSha.equalsIgnoreCase(target.sha256())) {
            try { Files.deleteIfExists(partFile); } catch (IOException ignored) {}
            throw new IOException("The downloaded file did not match the release checksum.");
        }
        Files.move(partFile, finalFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return finalFile;
    }

    private String fetchText(String url, String accept) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", accept)
                .header("User-Agent", "ByteHole/" + currentVersion)
                .GET().build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("GitHub answered with an error (" + resp.statusCode() + ").");
        }
        return resp.body();
    }

    private long headContentLength(String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", "ByteHole/" + currentVersion)
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<Void> resp = http.send(req, HttpResponse.BodyHandlers.discarding());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("Installer file not reachable on main (HTTP " + resp.statusCode() + ").");
        }
        return resp.headers().firstValueAsLong("content-length").orElse(-1L);
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256File(Path file) throws IOException {
        MessageDigest sha = newSha256();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) >= 0) if (n > 0) sha.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(sha.digest());
    }

    private static void emitLauncherUpdate(Path stagedExe) {
        String encoded = Base64.getEncoder().encodeToString(stagedExe.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("BYTEHOLE_UPDATE " + encoded);
        System.out.flush();
    }

    public String toJson() {
        Snapshot s = status();
        Json j = new Json().object()
                .put("can", s.can())
                .put("version", s.version())
                .put("state", s.state())
                .put("done", s.done())
                .put("error", s.error())
                .put("checked", s.checked())
                .put("problem", s.problem())
                .put("holding", s.holding());
        if (s.latest() != null) {
            j.key("latest").object()
                    .put("version", s.latest().version())
                    .put("size", s.latest().size())
                    .put("notes", s.latest().notes())
                    .put("source", s.latest().source())
                    .put("publishedAt", s.latest().publishedAt())
                    .endObject();
        }
        return j.endObject().toString();
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
