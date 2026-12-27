package app.bytehole.search;

import app.bytehole.core.Config;
import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.net.Classifier;
import app.bytehole.net.Search;
import app.bytehole.net.Search.Result;
import app.bytehole.net.Search.Type;
import app.bytehole.net.Web;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Manages qBittorrent-compatible Python search plugins (nova3 format: {@code novaprinter.prettyPrinter},
 * {@code helpers.retrieve_url}, {@code search(what, cat)}, and optional {@code download_torrent(info)}).
 */
public final class PythonPlugins {
    public static final List<String> CATEGORIES = List.of("all", "movies", "tv", "music", "games", "anime", "software", "books");
    private static final String STORE = "pythonPlugins";
    private static final int MAX_PLUGIN_BYTES = 2 << 20;
    private static final int INSPECT_TIMEOUT_SECONDS = 15;
    private static final int SEARCH_TIMEOUT_SECONDS = 45;
    private static final int DOWNLOAD_TIMEOUT_SECONDS = 45;
    private static final List<String> RUNTIME_FILES = List.of("novaprinter.py", "helpers.py", "runner.py");

    public record Plugin(String id, String name, String url, String sourceUrl, boolean enabled, List<String> categories, boolean hasDownload) {}

    public record RuntimeInfo(boolean available, boolean bundled, String version, List<String> command) {}

    public record Outcome(boolean ok, String message, Plugin plugin) {}

    private final Config config;
    private final Path rootDir;
    private final Path novaDir;
    private final Path enginesDir;
    private volatile RuntimeInfo runtime;
    private boolean runtimeExtracted;

    public PythonPlugins(Config config) {
        this.config = config;
        this.rootDir = config.beside("plugins");
        this.novaDir = rootDir.resolve("nova");
        this.enginesDir = rootDir.resolve("engines");
    }

    /** Detects bundled Windows Python first, then system Python 3. */
    public RuntimeInfo runtime() {
        RuntimeInfo cached = runtime;
        if (cached != null) return cached;
        synchronized (this) {
            if (runtime != null) return runtime;
            runtime = detectRuntime();
            return runtime;
        }
    }

    private static RuntimeInfo detectRuntime() {
        List<List<String>> candidates = new ArrayList<>();
        List<Boolean> bundledFlags = new ArrayList<>();

        String explicit = System.getProperty("bytehole.python", System.getenv("BYTEHOLE_PYTHON"));
        if (explicit != null && !explicit.isBlank()) {
            Path p = Path.of(explicit.strip());
            if (Files.isRegularFile(p)) {
                candidates.add(List.of(p.toAbsolutePath().toString()));
                bundledFlags.add(true);
            }
        }
        String program = System.getProperty("bytehole.program");
        if (program != null && !program.isBlank()) {
            Path bundledExe = Path.of(program).resolve("python").resolve("python.exe");
            if (Files.isRegularFile(bundledExe)) {
                candidates.add(List.of(bundledExe.toAbsolutePath().toString()));
                bundledFlags.add(true);
            }
        }
        candidates.add(List.of("python3"));
        bundledFlags.add(false);
        candidates.add(List.of("python"));
        bundledFlags.add(false);
        candidates.add(List.of("py", "-3"));
        bundledFlags.add(false);

        for (int i = 0; i < candidates.size(); i++) {
            List<String> cmd = candidates.get(i);
            String version = probePython(cmd);
            if (version != null) {
                return new RuntimeInfo(true, bundledFlags.get(i), version, cmd);
            }
        }
        return new RuntimeInfo(false, false, "", List.of());
    }

    private static String probePython(List<String> baseCmd) {
        try {
            List<String> cmd = new ArrayList<>(baseCmd);
            cmd.add("-c");
            cmd.add("import sys; assert sys.version_info >= (3, 8); print(f'{sys.version_info.major}.{sys.version_info.minor}.{sys.version_info.micro}')");
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0 && out.matches("\\d+\\.\\d+\\.\\d+")) {
                return out;
            }
            p.destroyForcibly();
        } catch (IOException e) {
            // Candidate not installed.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    private synchronized void ensureRuntimeFiles() throws IOException {
        if (runtimeExtracted && Files.isRegularFile(novaDir.resolve("runner.py"))) return;
        Files.createDirectories(novaDir);
        Files.createDirectories(enginesDir);
        for (String name : RUNTIME_FILES) {
            try (InputStream in = PythonPlugins.class.getResourceAsStream("/python/" + name)) {
                if (in == null) throw new IOException("Bundled Python runner resource missing: " + name);
                Files.write(novaDir.resolve(name), in.readAllBytes());
            }
        }
        runtimeExtracted = true;
    }

    public synchronized List<Plugin> list() {
        List<Plugin> out = new ArrayList<>();
        try {
            for (Map<String, Object> o : Json.objects(Json.parse(config.text(STORE, "[]")))) {
                String id = Definition.text(o.get("id"));
                if (!id.matches("[a-z0-9_-]{1,60}") || !Files.isRegularFile(enginesDir.resolve(id + ".py"))) continue;
                List<String> cats = new ArrayList<>();
                for (Object c : Definition.list(o.get("categories"))) cats.add(Definition.text(c));
                if (cats.isEmpty()) cats.add("all");
                out.add(new Plugin(
                        id,
                        Definition.text(o.get("name")),
                        Definition.text(o.get("url")),
                        Definition.text(o.get("sourceUrl")),
                        Boolean.TRUE.equals(o.get("enabled")),
                        List.copyOf(cats),
                        Boolean.TRUE.equals(o.get("hasDownload"))));
            }
        } catch (IllegalArgumentException e) {
            Log.error("Python plugin list is unreadable", e);
        }
        return List.copyOf(out);
    }

    private synchronized void save(List<Plugin> plugins) {
        Json j = new Json().array();
        for (Plugin p : plugins) {
            j.object()
                    .put("id", p.id())
                    .put("name", p.name())
                    .put("url", p.url())
                    .put("sourceUrl", p.sourceUrl())
                    .put("enabled", p.enabled())
                    .put("hasDownload", p.hasDownload())
                    .key("categories").array();
            for (String c : p.categories()) j.value(c);
            j.endArray().endObject();
        }
        config.set(STORE, j.endArray().toString());
    }

    /** Installs a qBittorrent Python plugin from an HTTP(S) URL. */
    public Outcome installFromUrl(String rawUrl) {
        String clean = rawUrl == null ? "" : rawUrl.strip();
        if (clean.isEmpty()) return new Outcome(false, "Paste the web address of a .py search plugin first.", null);
        try {
            URI uri = URI.create(clean);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https") || uri.getHost() == null) {
                return new Outcome(false, "That is not a valid http:// or https:// plugin URL.", null);
            }
            Web.Reply reply = Web.get(clean);
            byte[] body = reply.body();
            if (body == null || body.length == 0) return new Outcome(false, "The plugin file was empty.", null);
            String path = uri.getPath() == null ? "" : uri.getPath();
            String fileName = path.contains("/") ? path.substring(path.lastIndexOf('/') + 1) : path;
            if (fileName.isBlank()) fileName = "plugin.py";
            return installFromSource(fileName, body, clean);
        } catch (IOException | IllegalArgumentException e) {
            return new Outcome(false, "Could not download plugin: " + Providers.reason(e) + ".", null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Outcome(false, "Stopped.", null);
        }
    }

    /** Validates and installs a qBittorrent Python plugin from raw .py source bytes. */
    public Outcome installFromSource(String fileName, byte[] source, String sourceUrl) {
        RuntimeInfo py = runtime();
        if (!py.available()) {
            return new Outcome(false, "Python 3 is not available on this PC, so Python search plugins cannot run.", null);
        }
        if (source == null || source.length == 0) return new Outcome(false, "The plugin file is empty.", null);
        if (source.length > MAX_PLUGIN_BYTES) return new Outcome(false, "That plugin file is too large (limit 2 MB).", null);
        Path tmp = null;
        try {
            ensureRuntimeFiles();
            tmp = Files.createTempFile(enginesDir, "install-", ".py");
            Files.write(tmp, source);
            ExecResult inspected = runPython(py, List.of(novaDir.resolve("runner.py").toString(), "inspect", tmp.toString()), INSPECT_TIMEOUT_SECONDS);
            if (inspected.exitCode() != 0) {
                String err = lastLine(inspected.stderr());
                return new Outcome(false, "Plugin check failed" + (err.isBlank() ? "." : ": " + err), null);
            }
            Map<String, Object> meta = Definition.map(Json.parse(inspected.stdout().strip()));
            String name = Definition.text(meta.get("name"));
            String url = Definition.text(meta.get("url"));
            if (name.isBlank()) return new Outcome(false, "That Python file does not define a qBittorrent search plugin.", null);
            List<String> cats = new ArrayList<>();
            for (Object c : Definition.list(meta.get("categories"))) {
                String s = Definition.text(c).toLowerCase(Locale.ROOT);
                if (!s.isBlank()) cats.add(s);
            }
            if (cats.isEmpty()) cats.add("all");
            boolean hasDownload = Boolean.TRUE.equals(meta.get("hasDownload"));

            String id = slug(fileName, name);
            Path target = enginesDir.resolve(id + ".py");
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            tmp = null;

            Plugin installed = new Plugin(id, name, url, sourceUrl == null ? "" : sourceUrl.strip(), true, List.copyOf(cats), hasDownload);
            synchronized (this) {
                List<Plugin> all = new ArrayList<>(list());
                all.removeIf(p -> p.id().equals(id));
                all.add(installed);
                save(all);
            }
            return new Outcome(true, "Installed Python plugin " + name + ".", installed);
        } catch (IOException | IllegalArgumentException e) {
            return new Outcome(false, "Could not install plugin: " + Providers.reason(e) + ".", null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Outcome(false, "Stopped.", null);
        } finally {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
        }
    }

    public synchronized void toggle(String id, boolean enabled) {
        List<Plugin> all = new ArrayList<>(list());
        boolean changed = false;
        for (int i = 0; i < all.size(); i++) {
            Plugin p = all.get(i);
            if (p.id().equals(id)) {
                all.set(i, new Plugin(p.id(), p.name(), p.url(), p.sourceUrl(), enabled, p.categories(), p.hasDownload()));
                changed = true;
            }
        }
        if (changed) save(all);
    }

    public synchronized void remove(String id) {
        List<Plugin> all = new ArrayList<>(list());
        if (!all.removeIf(p -> p.id().equals(id))) return;
        save(all);
        try {
            Files.deleteIfExists(enginesDir.resolve(id + ".py"));
        } catch (IOException e) {
            Log.info("Could not delete plugin file for " + id + ": " + e);
        }
    }

    /** Re-downloads every plugin that was installed from a URL and replaces any that changed. */
    public String updateAll() {
        List<Plugin> current = list();
        int checked = 0, updated = 0, failed = 0;
        for (Plugin p : current) {
            if (p.sourceUrl().isBlank()) continue;
            checked++;
            try {
                byte[] existing = Files.readAllBytes(enginesDir.resolve(p.id() + ".py"));
                Web.Reply reply = Web.get(p.sourceUrl());
                byte[] fresh = reply.body();
                if (fresh == null || fresh.length == 0 || Arrays.equals(existing, fresh)) continue;
                Outcome out = installFromSource(p.id() + ".py", fresh, p.sourceUrl());
                if (out.ok()) {
                    if (!p.enabled()) toggle(out.plugin().id(), false);
                    updated++;
                } else {
                    failed++;
                }
            } catch (IOException e) {
                failed++;
                Log.info("Python plugin update failed for " + p.name() + ": " + e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "Stopped.";
            }
        }
        if (checked == 0) return "No URL-installed Python plugins to update.";
        if (updated > 0) return "Updated " + updated + " Python " + (updated == 1 ? "plugin" : "plugins") + (failed > 0 ? " (" + failed + " failed)." : ".");
        if (failed > 0) return "Could not update " + failed + " Python " + (failed == 1 ? "plugin" : "plugins") + ".";
        return "All Python plugins are up to date.";
    }

    public List<Provider> activeProviders() {
        if (!runtime().available()) return List.of();
        return list().stream().filter(Plugin::enabled).<Provider>map(PluginProvider::new).toList();
    }

    public List<Provider> allProviders() {
        if (!runtime().available()) return List.of();
        return list().stream().<Provider>map(PluginProvider::new).toList();
    }

    public Provider provider(String id) {
        return list().stream().filter(p -> p.id().equals(id)).findFirst().map(PluginProvider::new).orElse(null);
    }

    private final class PluginProvider implements Provider {
        private final Plugin plugin;

        PluginProvider(Plugin plugin) { this.plugin = plugin; }

        @Override public String id() { return "py:" + plugin.id(); }
        @Override public String name() { return plugin.name(); }
        @Override public String about() { return plugin.url().isBlank() ? "Python plugin" : plugin.url(); }

        @Override
        public List<Result> search(String query) throws IOException, InterruptedException {
            return search(query, "all");
        }

        @Override
        public List<Result> search(String query, String category) throws IOException, InterruptedException {
            RuntimeInfo py = runtime();
            if (!py.available()) throw new IOException("Python 3 is not installed");
            ensureRuntimeFiles();
            Path file = enginesDir.resolve(plugin.id() + ".py");
            if (!Files.isRegularFile(file)) throw new IOException("the plugin file is missing");
            String cat = normalizeCategory(category);
            ExecResult res = runPython(py, List.of(novaDir.resolve("runner.py").toString(), "search", file.toString(), cat, query), SEARCH_TIMEOUT_SECONDS);
            if (res.exitCode() != 0 && res.stdout().isBlank()) {
                String err = lastLine(res.stderr());
                throw new IOException(err.isBlank() ? "plugin exited with code " + res.exitCode() : err);
            }
            return parseLines(res.stdout(), plugin.name(), cat);
        }

        @Override
        public Web.Reply fetch(Result result) throws IOException, InterruptedException {
            if (result.link().startsWith("magnet:")) return new Web.Reply(null, result.link());
            if (!plugin.hasDownload()) return Web.get(result.link());
            RuntimeInfo py = runtime();
            if (!py.available()) return Web.get(result.link());
            ensureRuntimeFiles();
            Path file = enginesDir.resolve(plugin.id() + ".py");
            ExecResult res = runPython(py, List.of(novaDir.resolve("runner.py").toString(), "download", file.toString(), result.link()), DOWNLOAD_TIMEOUT_SECONDS);
            String out = res.stdout().strip();
            if (res.exitCode() == 0 && !out.isBlank()) {
                String firstLine = out.lines().filter(l -> !l.isBlank()).findFirst().orElse("");
                int space = firstLine.indexOf(' ');
                String filePath = space > 0 ? firstLine.substring(0, space).strip() : firstLine.strip();
                if (filePath.startsWith("magnet:")) return new Web.Reply(null, filePath);
                Path downloaded = Path.of(filePath);
                if (Files.isRegularFile(downloaded)) {
                    try {
                        byte[] bytes = Files.readAllBytes(downloaded);
                        if (bytes.length > 0) return new Web.Reply(bytes, null);
                    } finally {
                        try { Files.deleteIfExists(downloaded); } catch (IOException ignored) {}
                    }
                }
            }
            return Web.get(result.link());
        }
    }

    static List<Result> parseLines(String stdout, String sourceName, String category) {
        List<Result> results = new ArrayList<>();
        if (stdout == null || stdout.isBlank()) return results;
        String normCat = normalizeCategory(category);
        List<String> catHints = normCat.equals("all") ? List.of() : List.of(normCat);
        for (String rawLine : stdout.split("\\r?\\n")) {
            if (rawLine.isBlank() || !rawLine.contains("|")) continue;
            String[] parts = rawLine.split("\\|", -1);
            if (parts.length < 5) continue;
            String link = parts[0].strip();
            String title = parts[1].strip();
            if (link.isEmpty() || title.isEmpty()) continue;
            long size = parseSize(parts[2]);
            int seeds = (int) parseLong(parts[3], -1);
            int peers = (int) parseLong(parts[4], -1);
            int year = 0;
            if (parts.length >= 8) {
                long epoch = parseLong(parts[7], -1);
                if (epoch > 86400L) {
                    try { year = Instant.ofEpochSecond(epoch).atZone(ZoneOffset.UTC).getYear(); } catch (RuntimeException ignored) {}
                }
            }
            String page = "";
            if (parts.length >= 7) {
                String desc = parts[6].strip();
                if (desc.startsWith("https://") || desc.startsWith("http://")) page = desc;
            }
            Classifier.Classification c = Classifier.classify(new Classifier.Hints(
                    title, List.of(), catHints, link, "py:" + sourceName, year));
            results.add(new Result(title, size, seeds, peers, sourceName, link,
                    c.type(), c.label(), c.sub(), c.year(), -1, "", "", page));
        }
        return results;
    }

    static String normalizeCategory(String category) {
        if (category == null || category.isBlank()) return "all";
        String clean = category.strip().toLowerCase(Locale.ROOT);
        return CATEGORIES.contains(clean) ? clean : "all";
    }

    private static long parseLong(String text, long fallback) {
        try {
            return Long.parseLong(text.strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long parseSize(String text) {
        if (text == null || text.isBlank()) return -1;
        String clean = text.strip().replace(",", "");
        long direct = parseLong(clean, Long.MIN_VALUE);
        if (direct != Long.MIN_VALUE) return direct;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)^([0-9]+(?:\\.[0-9]+)?)\\s*([kmgtp]?i?b?)$").matcher(clean);
        if (!m.matches()) return -1;
        double n = Double.parseDouble(m.group(1));
        String unit = m.group(2).toUpperCase(Locale.ROOT);
        double mult = switch (unit) {
            case "K", "KB", "KIB" -> 1024d;
            case "M", "MB", "MIB" -> 1024d * 1024;
            case "G", "GB", "GIB" -> 1024d * 1024 * 1024;
            case "T", "TB", "TIB" -> 1024d * 1024 * 1024 * 1024;
            default -> 1d;
        };
        return Math.round(n * mult);
    }

    private static String slug(String fileName, String pluginName) {
        String base = fileName == null ? "" : fileName.replaceAll("(?i)\\.py$", "");
        String clean = base.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-").replaceAll("^-+|-+$", "");
        if (clean.isEmpty() || clean.equals("plugin")) {
            clean = pluginName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-").replaceAll("^-+|-+$", "");
        }
        if (clean.isEmpty()) clean = "plugin";
        return clean.length() > 60 ? clean.substring(0, 60) : clean;
    }

    private static String lastLine(String text) {
        if (text == null || text.isBlank()) return "";
        List<String> lines = text.lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
        return lines.isEmpty() ? "" : lines.getLast();
    }

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    private static ExecResult runPython(RuntimeInfo py, List<String> args, int timeoutSeconds) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(py.command());
        cmd.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Map<String, String> env = new LinkedHashMap<>(pb.environment());
        env.put("PYTHONIOENCODING", "utf-8");
        env.put("PYTHONUTF8", "1");
        String bridgeUrl = System.getProperty("bytehole.bridge.url", System.getenv("BYTEHOLE_BRIDGE_URL"));
        String bridgeToken = System.getProperty("bytehole.bridge.token", System.getenv("BYTEHOLE_BRIDGE_TOKEN"));
        if (bridgeUrl != null && !bridgeUrl.isBlank()) env.put("BYTEHOLE_BRIDGE_URL", bridgeUrl);
        if (bridgeToken != null && !bridgeToken.isBlank()) env.put("BYTEHOLE_BRIDGE_TOKEN", bridgeToken);
        pb.environment().clear();
        pb.environment().putAll(env);

        Process p = pb.start();
        var outFuture = new java.util.concurrent.CompletableFuture<String>();
        var errFuture = new java.util.concurrent.CompletableFuture<String>();
        Thread.ofVirtual().start(() -> {
            try { outFuture.complete(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8)); }
            catch (IOException e) { outFuture.complete(""); }
        });
        Thread.ofVirtual().start(() -> {
            try { errFuture.complete(new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8)); }
            catch (IOException e) { errFuture.complete(""); }
        });
        boolean finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            p.destroyForcibly();
            throw new IOException("plugin timed out after " + timeoutSeconds + " seconds");
        }
        return new ExecResult(p.exitValue(), outFuture.join(), errFuture.join());
    }
}
