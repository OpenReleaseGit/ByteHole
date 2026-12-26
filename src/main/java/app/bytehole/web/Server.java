package app.bytehole.web;

import app.bytehole.core.Config;
import app.bytehole.core.Home;
import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.core.Settings;
import app.bytehole.engine.Downloads;
import app.bytehole.engine.SessionView;
import app.bytehole.engine.TorrentView;
import app.bytehole.net.Advice;
import app.bytehole.net.LineTest;
import app.bytehole.net.Link;
import app.bytehole.net.LinkWatch;
import app.bytehole.win.Overdrive;
import app.bytehole.win.Windows;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Serves the interface to the app's own window, on this PC only. A random key, handed to the window at launch and
 * kept in a cookie, is required on every request, so no other program or web page can drive the app.
 */
public final class Server implements AutoCloseable {
    private static final int MAX_UPLOAD = 32 << 20, PEERS_SHOWN = 14;
    private static final Map<String, String> TYPES = Map.of("html", "text/html; charset=utf-8", "js", "text/javascript; charset=utf-8",
            "css", "text/css; charset=utf-8", "ttf", "font/ttf", "svg", "image/svg+xml", "png", "image/png", "glsl", "text/plain; charset=utf-8");

    private final Downloads downloads;
    private final Config config;
    private final Overdrive overdrive;
    private final LinkWatch linkWatch;
    private final LineTest lineTest = new LineTest();
    private final HttpServer http;
    private final String key;
    private final Queue<String> notices = new ConcurrentLinkedQueue<>();
    private final AtomicInteger arrivals = new AtomicInteger();

    public Server(Downloads downloads, Config config, Home home) throws IOException {
        this.downloads = downloads;
        this.config = config;
        this.overdrive = new Overdrive(home.data());
        this.linkWatch = new LinkWatch(home.data());
        lineTest.restore(config.number("lineMbps", 0));
        byte[] random = new byte[24];
        new SecureRandom().nextBytes(random);
        key = HexFormat.of().formatHex(random);
        http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 64);
        http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        http.createContext("/", this::handle);
        http.start();
    }

    /** The address the app's window opens. */
    public String url() { return "http://127.0.0.1:" + http.getAddress().getPort() + "/?k=" + key; }

    public void say(String notice) { notices.add(notice); }

    /** Tells the window that torrents arrived from outside it, such as a double-clicked file. */
    public void arrived() { arrivals.incrementAndGet(); }

    @Override
    public void close() { http.stop(0); }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> query = parse(exchange.getRequestURI().getRawQuery());
            String host = exchange.getRequestHeaders().getFirst("Host");
            int port = http.getAddress().getPort();
            if (!("127.0.0.1:" + port).equals(host) && !("localhost:" + port).equals(host)) {
                send(exchange, 403, "text/plain", "Forbidden");
                return;
            }
            if (path.equals("/") && key.equals(query.get("k"))) {
                exchange.getResponseHeaders().add("Set-Cookie", "bytehole=" + key + "; Path=/; HttpOnly; SameSite=Strict");
            } else if (!hasKey(exchange)) {
                send(exchange, 403, "text/plain", "Open ByteHole from its own window.");
                return;
            }
            if (!path.startsWith("/api/")) {
                serveFile(exchange, path.equals("/") ? "/index.html" : path);
            } else if (path.equals("/api/state") && exchange.getRequestMethod().equals("GET")) {
                send(exchange, 200, "application/json", state());
            } else if (exchange.getRequestMethod().equals("POST") && "1".equals(exchange.getRequestHeaders().getFirst("X-ByteHole"))) {
                byte[] body = exchange.getRequestBody().readNBytes(MAX_UPLOAD + 1);
                if (body.length > MAX_UPLOAD) send(exchange, 413, "text/plain", "Too large");
                else send(exchange, command(path.substring(5), query, body) ? 200 : 400, "text/plain", "");
            } else {
                send(exchange, 404, "text/plain", "Not found");
            }
        } catch (RuntimeException e) {
            Log.error("Request failed: " + exchange.getRequestURI().getPath(), e);
        }
    }

    private boolean hasKey(HttpExchange exchange) {
        for (String header : exchange.getRequestHeaders().getOrDefault("Cookie", java.util.List.of())) {
            for (String cookie : header.split(";")) if (cookie.strip().equals("bytehole=" + key)) return true;
        }
        return false;
    }

    private static void serveFile(HttpExchange exchange, String path) throws IOException {
        String type = TYPES.get(path.substring(path.lastIndexOf('.') + 1));
        try (InputStream in = type == null || path.contains("..") ? null : Server.class.getResourceAsStream("/web" + path)) {
            if (in == null) {
                send(exchange, 404, "text/plain", "Not found");
                return;
            }
            exchange.getResponseHeaders().add("Content-Type", type);
            exchange.getResponseHeaders().add("Cache-Control", "no-cache");
            exchange.sendResponseHeaders(200, 0);
            in.transferTo(exchange.getResponseBody());
        }
    }

    private static void send(HttpExchange exchange, int status, String type, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", type);
        exchange.getResponseHeaders().add("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) exchange.getResponseBody().write(bytes);
    }

    private static Map<String, String> parse(String query) {
        Map<String, String> values = new HashMap<>();
        if (query == null) return values;
        for (String pair : query.split("&")) {
            int split = pair.indexOf('=');
            if (split > 0) values.put(pair.substring(0, split), URLDecoder.decode(pair.substring(split + 1), StandardCharsets.UTF_8));
        }
        return values;
    }

    // ---- Commands ----

    private boolean command(String name, Map<String, String> q, byte[] body) {
        String id = q.get("id");
        switch (name) {
            case "magnet" -> new String(body, StandardCharsets.UTF_8).lines().map(String::strip)
                    .filter(line -> line.regionMatches(true, 0, "magnet:", 0, 7)).limit(50).forEach(downloads::addMagnet);
            case "torrent" -> downloads.addBytes(body, q.getOrDefault("name", "That file"));
            case "pause" -> downloads.pause(id);
            case "resume" -> downloads.resume(id);
            case "recheck" -> downloads.recheck(id);
            case "hunt" -> downloads.hunt(id);
            case "focus" -> downloads.focus(id);
            case "remove" -> downloads.remove(id, "1".equals(q.get("files")));
            case "want" -> downloads.setFileWanted(id, Integer.parseInt(q.get("index")), "1".equals(q.get("on")));
            case "open" -> downloads.view().torrents().stream().filter(t -> t.id().equals(id)).findFirst().ifPresent(t -> open(t.saveDir()));
            case "set" -> {
                if (!Settings.set(config, q.get("key"), q.get("value"))) return false;
                downloads.settingsChanged();
            }
            case "folder" -> {
                if (q.containsKey("path")) setFolder(q.get("path"));
                else Thread.ofVirtual().start(this::browse);
            }
            case "overdrive" -> overdrive.run(!overdrive.isApplied(), Settings.on(config, "antivirusSkip"), notices::add);
            case "linetest" -> lineTest.start(mbps -> {
                if (mbps > 0) config.set("lineMbps", Long.toString(Math.round(mbps)));
                else notices.add("The speed test server did not answer. Try again in a minute.");
            });
            default -> { return false; }
        }
        return true;
    }

    private void setFolder(String path) {
        try {
            Path dir = Path.of(path);
            if (!dir.isAbsolute()) throw new IOException("not a full path");
            Files.createDirectories(dir);
            config.downloadDir(dir);
        } catch (IOException | RuntimeException e) {
            notices.add("That folder cannot be used: " + e.getMessage());
        }
    }

    /** Shows the Windows folder picker. */
    private void browse() {
        if (!Windows.PRESENT) {
            notices.add("The folder picker needs Windows.");
            return;
        }
        String script = "[Console]::OutputEncoding = [Text.Encoding]::UTF8; Add-Type -AssemblyName System.Windows.Forms;"
                + "$d = New-Object System.Windows.Forms.FolderBrowserDialog; $d.Description = 'Save downloads to';"
                + "$d.SelectedPath = $env:BYTEHOLE_FOLDER; $top = New-Object System.Windows.Forms.Form -Property @{TopMost = $true};"
                + "if ($d.ShowDialog($top) -eq 'OK') { $d.SelectedPath }";
        try {
            ProcessBuilder builder = new ProcessBuilder("powershell.exe", "-NoProfile", "-STA", "-Command", script).redirectErrorStream(true);
            builder.environment().put("BYTEHOLE_FOLDER", config.downloadDir().toString());
            Process process = builder.start();
            process.getOutputStream().close();
            String picked = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            process.waitFor(1, TimeUnit.SECONDS);
            if (!picked.isEmpty() && Files.isDirectory(Path.of(picked))) config.downloadDir(Path.of(picked));
        } catch (IOException | RuntimeException e) {
            Log.error("Folder picker failed", e);
            notices.add("The folder picker could not open.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void open(String folder) {
        try {
            new ProcessBuilder(Windows.PRESENT ? "explorer.exe" : "xdg-open", folder).start();
        } catch (IOException e) {
            Log.error("Could not open " + folder, e);
            notices.add("Could not open " + folder);
        }
    }

    // ---- State ----

    private String state() {
        SessionView s = downloads.view();
        Json j = new Json().object();
        j.put("windows", Windows.PRESENT).put("arrivals", arrivals.get());

        j.key("session").object()
                .put("live", s.liveRate()).put("true", s.trueRate()).put("up", s.uploadRate())
                .put("connected", s.connected()).put("dht", s.dhtNodes())
                .put("reachable", s.reachable()).put("portMapped", s.portMapped()).put("port", s.port())
                .put("uploadCap", s.uploadCap()).put("peak", s.linePeak());
        j.key("history").array();
        for (float sample : s.history()) j.value(Math.round(sample));
        j.endArray().endObject();

        j.key("torrents").array();
        for (TorrentView t : s.torrents()) torrent(j, t);
        j.endArray();

        j.key("notices").array();
        for (String n; (n = downloads.pollNotice()) != null; ) j.value(n);
        for (String n; (n = notices.poll()) != null; ) j.value(n);
        j.endArray();

        Link link = linkWatch.link();
        Advice advice = Advice.of(link, lineTest.mbps(), s.liveRate());
        j.key("link").object().put("kind", link.kind().name().toLowerCase()).put("level", advice.level().name().toLowerCase())
                .put("label", advice.label()).put("adapter", link.adapter()).put("mbps", link.mbps())
                .put("signal", link.signalPercent()).put("radio", link.radio()).put("vpn", link.vpn());
        j.key("tips").array();
        advice.tips().forEach(j::value);
        j.endArray().endObject();
        j.key("line").object().put("state", lineTest.state().name().toLowerCase()).put("mbps", lineTest.mbps()).endObject();
        j.key("overdrive").object().put("on", overdrive.isApplied()).put("busy", overdrive.isBusy()).endObject();

        j.key("settings").object().put("downloadDir", config.downloadDir().toString());
        for (String name : Settings.ALL.keySet()) {
            j.put(name, name.equals("listenPort") ? Integer.toString(config.listenPort()) : Settings.get(config, name));
        }
        j.endObject();
        return j.endObject().toString();
    }

    private static void torrent(Json j, TorrentView t) {
        j.object().put("id", t.id()).put("name", t.name()).put("phase", t.phase().name().toLowerCase()).put("phaseLabel", t.phase().label)
                .put("progress", t.progress()).put("done", t.done()).put("size", t.wanted())
                .put("live", t.liveRate()).put("true", t.trueRate()).put("average", t.averageRate()).put("up", t.uploadRate())
                .put("eta", t.secondsLeft()).put("etaLive", t.liveSecondsLeft()).put("active", t.activeSeconds()).put("wasted", t.wasted())
                .put("connected", t.connected()).put("seeds", t.seeds()).put("offering", t.offering()).put("swarmSeeds", t.swarmSeeds())
                .put("error", t.error()).put("saveDir", t.saveDir());
        if (t.verdict() != null) {
            j.key("verdict").object().put("level", t.verdict().level().name().toLowerCase())
                    .put("headline", t.verdict().headline()).put("detail", t.verdict().detail()).endObject();
        }
        j.key("peers").array();
        t.peers().stream().limit(PEERS_SHOWN).forEach(p -> j.object().put("address", p.address()).put("client", p.client())
                .put("down", p.down()).put("up", p.up()).put("progress", p.progress()).endObject());
        j.endArray();
        j.key("files").array();
        t.files().forEach(f -> j.object().put("index", f.index()).put("name", f.name()).put("size", f.size())
                .put("done", f.done()).put("wanted", f.wanted()).endObject());
        j.endArray().endObject();
    }
}
