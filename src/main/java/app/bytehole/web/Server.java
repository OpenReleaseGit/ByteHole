package app.bytehole.web;

import app.bytehole.Scout;
import app.bytehole.Autopilot;
import app.bytehole.Checks;
import app.bytehole.ai.Assistant;
import app.bytehole.ai.SignIn;
import app.bytehole.core.Config;
import app.bytehole.core.Home;
import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.core.Settings;
import app.bytehole.core.Updater;
import app.bytehole.dht.Indexer;
import app.bytehole.engine.Downloads;
import app.bytehole.engine.SessionView;
import app.bytehole.engine.TorrentView;
import app.bytehole.net.Advice;
import app.bytehole.net.Feeds;
import app.bytehole.net.Link;
import app.bytehole.net.LinkWatch;
import app.bytehole.net.PostDetails;
import app.bytehole.net.Search;
import app.bytehole.net.Thumbs;
import app.bytehole.net.TitleRules;
import app.bytehole.net.Web;
import app.bytehole.search.InfoHash;
import app.bytehole.search.Provider;
import app.bytehole.search.Providers;
import app.bytehole.search.PythonPlugins;
import app.bytehole.win.Overdrive;
import app.bytehole.win.Windows;
import app.bytehole.win.Opener;
import app.bytehole.win.WindowsRule;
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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Serves the interface to the app's own window, on this PC only. A random key, handed to the window at launch and
 * kept in a cookie, is required on every request, so no other program or web page can drive the app.
 */
public final class Server implements AutoCloseable {
    private static final int MAX_UPLOAD = 32 << 20, PEERS_SHOWN = 14;
    private static final Set<String> PHONE_COMMANDS = Set.of("magnet", "torrent", "pause", "resume", "move");
    private static final Map<String, String> TYPES = Map.of("html", "text/html; charset=utf-8", "js", "text/javascript; charset=utf-8",
            "css", "text/css; charset=utf-8", "ttf", "font/ttf", "svg", "image/svg+xml", "png", "image/png", "glsl", "text/plain; charset=utf-8");

    private final Downloads downloads;
    private final Config config;
    private final Overdrive overdrive;
    private final LinkWatch linkWatch;
    private final HttpServer http;
    private final String key;
    private final Autopilot autopilot;
    private final Search search;
    private final Checks checks;
    private final PhoneDoor phone;
    private final Assistant assistant;
    private final Scout scout;
    private final Updater updater;
    /** The search index built from the DHT, or null when this copy runs without one. */
    private final Indexer dht;
    /** The address of the last site that could not be added for want of an account. */
    private volatile String accountFor = "";
    private final AtomicInteger arrivals = new AtomicInteger();

    public Server(Downloads downloads, Config config, Home home, Autopilot autopilot) throws IOException { this(downloads, config, home, autopilot, null); }

    public Server(Downloads downloads, Config config, Home home, Autopilot autopilot, Indexer dht) throws IOException {
        this.downloads = downloads;
        this.config = config;
        this.autopilot = autopilot;
        this.dht = dht;
        this.search = new Search(config, dht == null ? null : dht.provider());
        if (downloads != null) search.peek(downloads::peek);
        this.updater = new Updater(home.data(), this::activeDownloadCount);
        this.phone = new PhoneDoor(config, this::handlePhone);
        this.overdrive = new Overdrive(home.data());
        if (overdrive.isForAnotherCopy()) autopilot.say("ByteHole has moved to a new folder. Turn Overdrive off and on again so it covers this one.");
        this.linkWatch = new LinkWatch(home.data());
        this.checks = new Checks(downloads, config, linkWatch::link, autopilot::say);
        this.assistant = new Assistant(home, Assistant.reach(downloads, config, search, checks, linkWatch::link, overdrive::isApplied,
                () -> overdrive.run(true, Settings.on(config, "antivirusSkip"), autopilot::say), result -> autopilot.bring(() -> search.fetch(result), result.title(), true)), autopilot::say);
        this.scout = new Scout(downloads, config, new Scout.Sites() {
            @Override public List<Search.Result> everything(String query) throws InterruptedException { return search.everything(query); }
            @Override public Web.Reply fetch(Search.Result result) throws IOException, InterruptedException { return search.fetch(result); }
        }, autopilot::say);
        byte[] random = new byte[24];
        new SecureRandom().nextBytes(random);
        key = HexFormat.of().formatHex(random);
        http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 64);
        http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        http.createContext("/", this::handle);
        http.start();
        if (Settings.on(config, "phoneRemote")) openPhone();
    }

    /** The address the app's window opens. */
    public String url() { return "http://127.0.0.1:" + http.getAddress().getPort() + "/?k=" + key; }

    public Assistant assistant() { return assistant; }

    public Scout scout() { return scout; }

    /** Tells the window that torrents arrived from outside it, such as a double-clicked file. */
    public void arrived() { arrivals.incrementAndGet(); }

    @Override
    public void close() {
        try {
            assistant.close();
        } finally {
            updater.close();
            phone.open(false);
            http.stop(0);
        }
    }

    private int activeDownloadCount() {
        if (downloads == null) return 0;
        int n = 0;
        for (TorrentView t : downloads.view().torrents()) {
            TorrentView.Phase p = t.phase();
            if (p == TorrentView.Phase.DOWNLOADING || p == TorrentView.Phase.METADATA || p == TorrentView.Phase.CHECKING || p == TorrentView.Phase.REBUILDING) n++;
        }
        return n;
    }

    private void openPhone() {
        String problem = phone.open(Settings.on(config, "phoneRemote"));
        if (problem != null) autopilot.say(problem);
    }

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
            } else if (!hasKey(exchange, key)) {
                send(exchange, 403, "text/plain", "Open ByteHole from its own window.");
                return;
            }
            if (!path.startsWith("/api/")) {
                serveFile(exchange, path.equals("/") ? "/index.html" : path);
            } else if (path.equals("/api/state") && exchange.getRequestMethod().equals("GET")) {
                send(exchange, 200, "application/json", state());
            } else if (path.equals("/api/search") && exchange.getRequestMethod().equals("GET")) {
                send(exchange, 200, "application/json", searchState());
            } else if (path.equals("/api/thumb") && exchange.getRequestMethod().equals("GET")) {
                handleThumb(exchange, query);
            } else if (path.equals("/api/result-magnet") && exchange.getRequestMethod().equals("GET")) {
                handleResultMagnet(exchange, query);
            } else if (path.equals("/api/result-details") && exchange.getRequestMethod().equals("GET")) {
                handleResultDetails(exchange, query);
            } else if (path.equals("/api/result-files") && exchange.getRequestMethod().equals("GET")) {
                handleResultFiles(exchange, query);
            } else if (path.equals("/api/provider-definition") && exchange.getRequestMethod().equals("GET")) {
                Providers.Site site = search.providers().site(query.getOrDefault("id", ""));
                if (site == null) send(exchange, 404, "application/json", "{}");
                else send(exchange, 200, "application/json", new Json().object().put("id", site.id()).put("name", site.name()).put("address", site.address())
                        .put("own", site.own()).put("yaml", site.yaml()).endObject().toString());
            } else if (path.equals("/api/assistant") && exchange.getRequestMethod().equals("GET")) {
                send(exchange, 200, "application/json", assistant.talk());
            } else if (path.equals("/api/folders") && exchange.getRequestMethod().equals("GET")) {
                send(exchange, 200, "application/json", Folders.list(query.getOrDefault("path", "")));
            } else if (path.equals("/api/providers") && exchange.getRequestMethod().equals("GET")) {
                send(exchange, 200, "application/json", providerState());
            } else if (path.equals("/api/feeds") && exchange.getRequestMethod().equals("GET")) {
                send(exchange, 200, "application/json", feedState());
            } else if (path.equals("/api/update") && exchange.getRequestMethod().equals("GET")) {
                send(exchange, 200, "application/json", updater.toJson());
            } else if (path.startsWith("/api/update-") && exchange.getRequestMethod().equals("POST") && "1".equals(exchange.getRequestHeaders().getFirst("X-ByteHole"))) {
                handleUpdate(exchange, path.substring(12), query);
            } else if (path.equals("/api/provider-browser-signin") && exchange.getRequestMethod().equals("POST") && "1".equals(exchange.getRequestHeaders().getFirst("X-ByteHole"))) {
                byte[] body = exchange.getRequestBody().readNBytes(MAX_UPLOAD + 1);
                if (body.length > MAX_UPLOAD) send(exchange, 413, "text/plain", "Too large");
                else handleBrowserSignIn(exchange, body);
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

    /** Requests from a paired phone: one page, a short state, and the few commands a remote needs. */
    private void handlePhone(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath(), phoneKey = phone.key();
            Map<String, String> query = parse(exchange.getRequestURI().getRawQuery());
            if (path.equals("/") && phoneKey.equals(query.get("k"))) {
                exchange.getResponseHeaders().add("Set-Cookie", "bytehole=" + phoneKey + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=31536000");
            } else if (!hasKey(exchange, phoneKey)) {
                send(exchange, 403, "text/plain", "Scan the code in ByteHole on your PC to use this page.");
                return;
            }
            boolean post = exchange.getRequestMethod().equals("POST") && "1".equals(exchange.getRequestHeaders().getFirst("X-ByteHole"));
            if (path.equals("/")) serveFile(exchange, "/phone.html");
            else if (path.startsWith("/fonts/")) serveFile(exchange, path);
            else if (path.equals("/api/state")) send(exchange, 200, "application/json", phoneState());
            else if (post && path.startsWith("/api/") && PHONE_COMMANDS.contains(path.substring(5))) {
                byte[] body = exchange.getRequestBody().readNBytes(MAX_UPLOAD + 1);
                query.put("ask", "0");
                send(exchange, body.length <= MAX_UPLOAD && command(path.substring(5), query, body) ? 200 : 400, "text/plain", "");
            } else send(exchange, 404, "text/plain", "Not found");
        } catch (RuntimeException e) {
            Log.error("Phone request failed", e);
        }
    }

    private static boolean hasKey(HttpExchange exchange, String key) {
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
        boolean ask = !"0".equals(q.get("ask"));
        switch (name) {
            case "magnet" -> new String(body, StandardCharsets.UTF_8).lines().map(String::strip)
                    .filter(line -> line.regionMatches(true, 0, "magnet:", 0, 7)).limit(50).forEach(link -> downloads.addMagnet(link, ask));
            case "torrent" -> downloads.addBytes(body, q.getOrDefault("name", "That file"), ask);
            case "pause" -> downloads.pause(id);
            case "resume" -> downloads.resume(id);
            case "recheck" -> {
                autopilot.security().dismiss(id);
                downloads.recheck(id);
            }
            case "relocate" -> downloads.relocate(id);
            case "delete-old" -> downloads.deleteOldCopy(id);
            case "hunt" -> downloads.hunt(id);
            case "find-matching" -> scout.lookNow(id);
            case "focus" -> downloads.focus(id);
            case "remove" -> downloads.remove(id, "1".equals(q.get("files")));
            case "want" -> downloads.setFileWanted(id, Integer.parseInt(q.get("index")), "1".equals(q.get("on")));
            case "open" -> downloads.view().torrents().stream().filter(t -> t.id().equals(id)).findFirst().ifPresent(t -> open(t.saveDir()));
            case "accept" -> downloads.accept(id, new String(body, StandardCharsets.UTF_8).strip().equals("all") ? null
                    : new String(body, StandardCharsets.UTF_8).lines().map(Integer::valueOf).collect(java.util.stream.Collectors.toSet()), "1".equals(q.get("watch")));
            case "watch" -> downloads.watch(id, "1".equals(q.get("on")));
            case "move" -> downloads.move(id, Integer.parseInt(q.get("place")));
            case "play" -> downloads.view().torrents().stream().filter(t -> t.id().equals(id) && t.extra().playable() != null).findFirst()
                    .ifPresent(t -> open(t.extra().playable()));
            case "search" -> {
                if (q.getOrDefault("q", "").isBlank()) return false;
                search.start(q.get("q"), q.getOrDefault("cat", "all"));
            }
            case "grab" -> {
                Search.Status s = search.status();
                int index = Integer.parseInt(q.get("n"));
                if (s.id() != Integer.parseInt(q.get("search")) || index < 0 || index >= s.arrivals().size()) return false;
                Search.Result picked = s.arrivals().get(index);
                autopilot.bring(() -> search.fetch(picked), picked.title(), true);
            }
            case "source-add" -> tell(search.add(q.getOrDefault("kind", ""), q.getOrDefault("url", ""), new String(body, StandardCharsets.UTF_8)), "Search source added.");
            case "provider-turn" -> search.providers().turn(q.get("id"), "1".equals(q.get("on")));
            case "provider-test" -> {
                String words = q.getOrDefault("words", "").strip();
                String wrong = search.providers().test(q.get("id"), words.isEmpty() ? "linux" : words);
                tell(wrong, search.providers().tested(q.get("id")));
                return wrong == null;
            }
            case "provider-define" -> {
                String wrong = search.providers().save(q.get("id"), new String(body, StandardCharsets.UTF_8));
                tell(wrong, "Saved. Test it to see that it still finds torrents.");
                return wrong == null;
            }
            case "provider-edit" -> {
                String wrong = search.providers().edit(q.get("id"), q.getOrDefault("name", ""), q.getOrDefault("address", ""));
                tell(wrong, "Saved.");
                return wrong == null;
            }
            case "provider-redetect" -> {
                Providers.Made made = search.providers().redetect(q.get("id"));
                autopilot.say(made.said());
                return made.added();
            }
            case "provider-save" -> {
                Map<String, String> filled = new HashMap<>();
                if (Json.parse(new String(body, StandardCharsets.UTF_8)) instanceof Map<?, ?> given) given.forEach((k, v) -> filled.put(String.valueOf(k), String.valueOf(v)));
                tell(search.providers().configure(q.get("id"), filled), "Signed in.");
            }
            case "provider-signout" -> search.providers().signOut(q.get("id"));
            case "provider-add" -> tell(search.providers().add(new String(body, StandardCharsets.UTF_8)), "Search site added.");
            case "provider-make" -> {
                Map<?, ?> given = Json.parse(new String(body, StandardCharsets.UTF_8)) instanceof Map<?, ?> m ? m : Map.of();
                String[] said = Stream.of("address", "username", "password", "cookie", "userAgent").map(k -> given.get(k) instanceof String s ? s : "").toArray(String[]::new);
                Providers.Made made = search.providers().make(said[0], said[1], said[2], said[3], said[4]);
                accountFor = made.account() ? said[0] : "";
                autopilot.say(made.said());
                return made.added();
            }
            case "provider-remove" -> search.providers().remove(q.get("id"));
            case "providers-update" -> autopilot.say(search.providers().update());
            case "plugin-install-url" -> {
                String url = q.containsKey("url") ? q.get("url") : new String(body, StandardCharsets.UTF_8);
                PythonPlugins.Outcome out = search.plugins().installFromUrl(url);
                autopilot.say(out.message());
                return out.ok();
            }
            case "plugin-install-file" -> {
                PythonPlugins.Outcome out = search.plugins().installFromSource(q.getOrDefault("name", "plugin.py"), body, "");
                autopilot.say(out.message());
                return out.ok();
            }
            case "plugin-turn" -> search.plugins().toggle(q.get("id"), "1".equals(q.get("on")));
            case "plugin-remove" -> search.plugins().remove(q.get("id"));
            case "plugin-test" -> {
                Provider p = search.plugins().provider(q.get("id"));
                if (p == null) { autopilot.say("That Python plugin is gone."); return false; }
                Providers.Answer ans = search.providers().ask(p, "linux", "all", java.time.Duration.ofSeconds(45));
                tell(ans.problem(), p.name() + " is working (" + ans.found().size() + " found).");
                return ans.problem() == null;
            }
            case "plugins-update" -> autopilot.say(search.plugins().updateAll());
            case "source-remove" -> search.remove(Integer.parseInt(q.get("n")));
            case "feed-add" -> tell(autopilot.feeds().add(q.getOrDefault("url", ""), q.getOrDefault("words", "")), "Feed added.");
            case "feed-remove" -> autopilot.feeds().remove(Integer.parseInt(q.get("n")));
            case "feed-grab" -> autopilot.feeds().latest(q.getOrDefault("url", "")).stream().filter(i -> i.id().equals(q.get("item"))).findFirst()
                    .ifPresent(i -> autopilot.bring(i.link(), i.title(), true));
            case "ask" -> { return assistant.ask(new String(body, StandardCharsets.UTF_8), q.get("id")); }
            case "decide" -> { return assistant.decide(Integer.parseInt(q.get("card")), "1".equals(q.get("yes"))); }
            case "assistant-clear" -> assistant.clear();
            case "chatgpt-connect" -> assistant.connect();
            case "chatgpt-cancel" -> assistant.signIn().cancel();
            case "chatgpt-disconnect" -> assistant.disconnect();
            case "open-result" -> {
                Search.Result r = lookupResult(q);
                if (r == null || (!r.page().startsWith("https://") && !r.page().startsWith("http://"))) return false;
                SignIn.browse(r.page());
            }
            case "chatgpt-usage" -> SignIn.browse("https://chatgpt.com/settings/usage");
            case "voice-test" -> assistant.voice().say("This is how I sound. Your downloads are in good hands.");
            case "portcheck" -> checks.start(Checks.Kind.PORT);
            case "wifitest" -> checks.start(Checks.Kind.WIFI);
            case "stay-on" -> autopilot.shutdown().cancel();
            case "phone-new" -> phone.newKey();
            case "set" -> {
                if (!Settings.set(config, q.get("key"), q.get("value"))) return false;
                downloads.settingsChanged();
                if (q.get("key").equals("phoneRemote")) openPhone();
                if (q.get("key").equals("voice")) assistant.voice().settingChanged();
                if (dht != null && q.get("key").startsWith("dht")) dht.settingsChanged();
            }
            case "folder" -> {
                if ("watch".equals(q.get("for"))) watchFolder(q.getOrDefault("path", ""));
                else setFolder(q.getOrDefault("path", ""));
            }
            case "folder-new" -> {
                String problem = Folders.create(q.getOrDefault("path", ""), q.getOrDefault("name", ""));
                if (problem != null) {
                    autopilot.say(problem);
                    return false;
                }
            }
            case "overdrive" -> overdrive.run(!overdrive.isApplied(), Settings.on(config, "antivirusSkip"), autopilot::say);
            case "rule" -> autopilot.security().turn(WindowsRule.Kind.valueOf(q.get("kind")), "1".equals(q.get("on")));
            case "alert-dismiss" -> autopilot.security().dismiss(id);
            case "defender" -> open("windowsdefender://history");
            case "linetest" -> checks.start(Checks.Kind.LINE);
            case "dht-choose" -> {
                Settings.set(config, "dhtIndex", Boolean.toString("1".equals(q.get("on"))));
                Settings.set(config, "dhtAsked", "true");
                if (dht != null) dht.settingsChanged();
            }
            case "dht-clear" -> {
                if (dht == null) return false;
                dht.clear();
                autopilot.say("The DHT index is empty. It fills up again while ByteHole runs.");
            }
            default -> { return false; }
        }
        return true;
    }

    private void tell(String problem, String success) { autopilot.say(problem == null ? success : problem); }

    private Search.Result lookupResult(Map<String, String> query) {
        int searchId, index;
        try {
            searchId = Integer.parseInt(query.getOrDefault("search", "-1"));
            index = Integer.parseInt(query.getOrDefault("n", "-1"));
        } catch (NumberFormatException e) {
            return null;
        }
        Search.Status s = search.status();
        if (searchId != s.id() || index < 0 || index >= s.arrivals().size()) return null;
        return s.arrivals().get(index);
    }

    private void handleResultMagnet(HttpExchange exchange, Map<String, String> query) throws IOException {
        Search.Result r = lookupResult(query);
        if (r == null || !r.link().startsWith("magnet:")) {
            send(exchange, 404, "text/plain", "Not found");
            return;
        }
        send(exchange, 200, "text/plain; charset=utf-8", r.link());
    }

    private void handleResultDetails(HttpExchange exchange, Map<String, String> query) throws IOException {
        Search.Result r = lookupResult(query);
        if (r == null) {
            send(exchange, 404, "application/json", "{\"note\":\"Result is no longer available.\"}");
            return;
        }
        try {
            PostDetails.Details d = search.fetchDetails(r);
            send(exchange, 200, "application/json", d.toJson());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            send(exchange, 503, "application/json", "{\"note\":\"Interrupted.\"}");
        }
    }

    private void handleResultFiles(HttpExchange exchange, Map<String, String> query) throws IOException {
        Search.Result r = lookupResult(query);
        if (r == null) {
            send(exchange, 404, "application/json", "{\"files\":[],\"note\":\"That result is gone. Search again.\"}");
            return;
        }
        try {
            send(exchange, 200, "application/json", search.fetchFiles(r).toJson());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            send(exchange, 503, "application/json", "{\"files\":[],\"note\":\"Interrupted.\"}");
        }
    }

    private void handleThumb(HttpExchange exchange, Map<String, String> query) throws IOException {
        int searchId, index;
        try {
            searchId = Integer.parseInt(query.getOrDefault("search", "-1"));
            index = Integer.parseInt(query.getOrDefault("n", "-1"));
        } catch (NumberFormatException e) {
            send(exchange, 404, "text/plain", "Not found");
            return;
        }
        Search.Status s = search.status();
        if (searchId != s.id() || index < 0 || index >= s.arrivals().size()) {
            send(exchange, 404, "text/plain", "Not found");
            return;
        }
        Thumbs.Image img;
        try {
            img = search.fetchThumb(s.arrivals().get(index));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            send(exchange, 503, "text/plain", "Interrupted");
            return;
        }
        if (img == null) {
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.getResponseHeaders().add("Cache-Control", "private, max-age=300");
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        exchange.getResponseHeaders().add("Content-Type", img.contentType());
        exchange.getResponseHeaders().add("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().add("Content-Security-Policy", "default-src 'none'");
        exchange.getResponseHeaders().add("Cache-Control", "private, max-age=3600");
        exchange.sendResponseHeaders(200, img.bytes().length);
        exchange.getResponseBody().write(img.bytes());
    }

    private void handleUpdate(HttpExchange exchange, String action, Map<String, String> query) throws IOException {
        try {
            switch (action) {
                case "look" -> {
                    updater.look();
                    send(exchange, 200, "application/json", updater.toJson());
                }
                case "check" -> {
                    updater.check();
                    send(exchange, 200, "application/json", updater.toJson());
                }
                case "download" -> {
                    updater.download();
                    send(exchange, 200, "application/json", updater.toJson());
                }
                case "restart" -> {
                    Map<String, Object> result = updater.installNow("1".equals(query.get("force")));
                    Json j = new Json().object()
                            .put("restarting", Boolean.TRUE.equals(result.get("restarting")))
                            .put("holding", result.get("holding") instanceof Number n ? n.intValue() : 0)
                            .endObject();
                    send(exchange, 200, "application/json", j.toString());
                }
                default -> send(exchange, 404, "application/json", "{\"error\":\"Unknown update action\"}");
            }
        } catch (IOException e) {
            int code = action.equals("check") ? 502 : action.equals("restart") ? 409 : 400;
            send(exchange, code, "application/json", new Json().object().put("error", e.getMessage() == null ? "Update failed." : e.getMessage()).endObject().toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            send(exchange, 503, "application/json", "{\"error\":\"Stopped.\"}");
        }
    }

    private void handleBrowserSignIn(HttpExchange exchange, byte[] body) throws IOException {
        Map<?, ?> given = body.length == 0 ? Map.of() : Json.parse(new String(body, StandardCharsets.UTF_8)) instanceof Map<?, ?> m ? m : Map.of();
        String providerId = given.get("id") instanceof String s ? s.strip() : "";
        String address = given.get("address") instanceof String s ? s.strip() : "";
        Providers.BrowserSignIn result = !providerId.isEmpty()
                ? search.providers().browserSignInForProvider(providerId)
                : search.providers().browserSignInForAddress(address);
        if (!result.said().isBlank()) autopilot.say(result.said());
        Json j = new Json().object()
                .put("ok", result.ok())
                .put("cookie", result.cookie())
                .put("userAgent", result.userAgent())
                .put("message", result.said())
                .endObject();
        send(exchange, result.ok() ? 200 : 400, "application/json", j.toString());
    }

    private void setFolder(String path) {
        try {
            Path dir = Path.of(path);
            if (!dir.isAbsolute()) throw new IOException("not a full path");
            Path before = config.chosenDir();
            config.downloadDir(dir);
            try {
                String program = System.getProperty("bytehole.program");
                if (program != null && config.downloadDir().startsWith(Path.of(program))) throw new IOException("ByteHole itself is installed there.");
                Files.createDirectories(config.downloadDir());
                Files.delete(Files.createTempFile(config.downloadDir(), "bytehole", ".tmp"));
            } catch (IOException e) {
                config.downloadDir(before);
                throw e;
            }
            downloads.settingsChanged();
            autopilot.say("Everything is saved in " + config.downloadDir() + " from now on.");
        } catch (IOException | RuntimeException e) {
            autopilot.say("That folder cannot be used: " + e.getMessage());
        }
    }

    private void watchFolder(String path) {
        if (Files.isDirectory(Path.of(path)) && Settings.set(config, "watchDir", path)) Settings.set(config, "watchFolder", "true");
        else autopilot.say("That folder cannot be watched.");
    }

    private void open(String folder) {
        try {
            Opener.open(folder);
        } catch (IOException e) {
            Log.error("Could not open " + folder, e);
            autopilot.say("Could not open " + folder);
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
                .put("uploadCap", s.uploadCap()).put("peak", s.linePeak())
                .put("free", s.freeBytes()).put("gentle", s.gentle()).put("guarded", s.guarded());
        j.key("history").array();
        for (float sample : s.history()) j.value(Math.round(sample));
        j.endArray().endObject();

        j.key("torrents").array();
        for (TorrentView t : s.torrents()) torrent(j, t);
        j.endArray();

        j.key("notices").array();
        for (String n; (n = downloads.pollNotice()) != null; ) j.value(n);
        for (String n; (n = autopilot.pollNotice()) != null; ) j.value(n);
        j.endArray();
        j.key("alerts").array();
        for (String a; (a = autopilot.pollAlert()) != null; ) {
            j.value(a);
            // The assistant speaks about threats itself.
            if (!a.contains("threat")) assistant.voice().say(a);
        }
        j.endArray();
        j.key("ending").object().put("action", autopilot.shutdown().action())
                .put("seconds", autopilot.shutdown().secondsLeft(System.currentTimeMillis())).endObject();

        Link link = linkWatch.link();
        downloads.network(link, checks.line.mbps());
        j.put("portCheck", checks.port.state().name().toLowerCase()).put("phone", phone.address(link.adapter()));
        Advice advice = Advice.of(link, checks.line.mbps(), s.liveRate());
        j.key("link").object().put("kind", link.kind().name().toLowerCase()).put("level", advice.level().name().toLowerCase())
                .put("label", advice.label()).put("adapter", link.adapter()).put("mbps", link.mbps())
                .put("signal", link.signalPercent()).put("radio", link.radio()).put("vpn", link.vpn());
        j.key("tips").array();
        advice.tips().forEach(j::value);
        j.endArray().endObject();
        Checks.Kind running = checks.running();
        j.put("testing", running == null ? "" : running.name().toLowerCase());
        j.key("line").object().put("state", checks.line.state().name().toLowerCase()).put("mbps", checks.line.mbps()).endObject();
        j.key("wifi").object().put("state", checks.wifi.result().state().name().toLowerCase()).put("text", checks.wifi.result().text()).endObject();
        j.key("overdrive").object().put("on", overdrive.isApplied()).put("busy", overdrive.isBusy()).endObject();
        j.key("rules").object();
        for (WindowsRule.Kind kind : WindowsRule.Kind.values()) {
            WindowsRule rule = autopilot.security().rule(kind);
            j.key(kind.name()).object().put("folder", rule.folder()).put("busy", rule.isBusy()).endObject();
        }
        j.endObject().key("threats").array();
        autopilot.security().alerts().forEach(a -> j.object().put("torrent", a.torrent()).put("file", a.file()).put("threat", a.threat())
                .put("gone", a.gone()).put("at", a.at()).endObject());
        j.endArray();

        assistant.summary(j);
        (dht == null ? Indexer.State.none(config) : dht.state()).write(j);
        j.key("settings").object().put("downloadDir", config.downloadDir().toString()).put("chosenDir", config.chosenDir().toString());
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
                .put("done", f.done()).put("wanted", f.wanted()).put("suspect", f.suspect()).endObject());
        j.endArray();
        TorrentView.Extra x = t.extra();
        j.put("watch", x.watch()).put("ready", x.ready()).put("plays", x.playable() != null).put("warning", x.warning()).put("speedStep", x.speedStep())
                .put("uploaded", x.uploaded()).put("shared", x.sharedSeconds()).put("finishedAt", x.finishedAt()).put("oldCopy", x.oldCopy()).put("outside", x.outside())
                .put("mergeable", x.merge().able()).put("helping", x.merge().helping()).put("matching", x.merge().checking()).put("merged", x.merge().bytes());
        j.key("speeds").array();
        for (float point : x.speeds()) j.value(Math.round(point));
        j.endArray().endObject();
    }

    private String searchState() {
        Search.Status s = search.status();
        Json j = new Json().object().put("id", s.id()).put("query", s.query()).put("category", s.category()).put("running", s.running());
        j.key("results").array();
        // Links stay here: some carry the key of the user's own search server.
        Map<Search.Result, Integer> places = new HashMap<>();
        for (int i = 0; i < s.arrivals().size(); i++) places.putIfAbsent(s.arrivals().get(i), i);
        Set<String> accounts = new HashSet<>();
        for (Providers.Listed l : search.providers().list()) if (l.login()) accounts.add(l.provider().name());
        for (Search.Result r : s.results()) {
            String hash = r.link().startsWith("magnet:") ? InfoHash.of(r.link()) : null;
            j.object().put("n", places.get(r)).put("key", hash == null ? "" : hash).put("account", accounts.contains(r.source())).put("title", r.title()).put("size", r.size()).put("seeds", r.seeds()).put("peers", r.peers()).put("source", r.source())
                    .put("type", r.type().name()).put("label", r.label()).put("sub", r.sub()).put("thumb", Thumbs.eligible(r))
                    .put("magnet", r.link().startsWith("magnet:")).put("page", r.page().startsWith("https://") || r.page().startsWith("http://"))
                    .put("year", r.year()).put("popularity", r.popularity()).put("license", r.license());
            j.key("subs").array();
            TitleRules.subs(r).forEach(j::value);
            j.endArray().key("tags").array();
            TitleRules.tags(r).forEach(j::value);
            j.endArray().endObject();
        }
        j.endArray().key("problems").array();
        s.problems().forEach(j::value);
        j.endArray().key("waiting").array();
        s.waiting().forEach(j::value);
        j.endArray().key("sources").array();
        for (Search.Source source : search.sources()) j.object().put("name", source.name()).put("url", source.url()).endObject();
        return j.endArray().endObject().toString();
    }

    private String providerState() {
        Json j = new Json().object().put("version", search.providers().version()).put("accountFor", accountFor)
                .put("browserSignIn", search.providers().browserSignInAvailable()).key("limits").object();
        for (String key : new String[] {"providerSeconds", "providerCacheMinutes", "providerGapMs"}) j.put(key, Settings.number(config, key));
        j.endObject().key("providers").array();
        for (Providers.Listed l : search.providers().list()) {
            Providers.Health h = l.health();
            j.object().put("id", l.provider().id()).put("name", l.provider().name()).put("about", l.provider().about()).put("on", l.on()).put("own", l.own()).put("login", l.login())
                    .put("state", h.state().name()).put("millis", h.millis()).put("found", h.found()).put("at", h.at()).put("problem", h.problem()).put("restUntil", h.restUntil()).key("fields").array();
            for (Provider.Setting s : l.provider().settings()) {
                // Passwords never leave the service; the page only learns that one is saved.
                boolean secret = s.type().equals("password");
                j.object().put("name", s.name()).put("type", s.type()).put("label", s.label()).put("value", secret ? "" : l.filled().getOrDefault(s.name(), s.fallback()))
                        .put("saved", l.filled().containsKey(s.name())).key("options").array();
                for (String[] option : s.options()) j.array().value(option[0]).value(option[1]).endArray();
                j.endArray().endObject();
            }
            j.endArray().endObject();
        }
        j.endArray().key("servers").array();
        for (Search.Source source : search.sources()) j.object().put("name", source.name()).put("url", source.url()).endObject();
        j.endArray();
        PythonPlugins.RuntimeInfo py = search.plugins().runtime();
        j.key("python").object().put("available", py.available()).put("bundled", py.bundled()).put("version", py.version()).endObject();
        j.key("plugins").array();
        for (PythonPlugins.Plugin p : search.plugins().list()) {
            j.object().put("id", p.id()).put("name", p.name()).put("url", p.url()).put("sourceUrl", p.sourceUrl())
                    .put("enabled", p.enabled()).put("hasDownload", p.hasDownload()).key("categories").array();
            for (String c : p.categories()) j.value(c);
            j.endArray().endObject();
        }
        return j.endArray().endObject().toString();
    }

    private String feedState() {
        Json j = new Json().array();
        for (Feeds.Feed feed : autopilot.feeds().feeds()) {
            j.object().put("url", feed.url()).put("words", feed.words()).put("problem", autopilot.feeds().problem(feed.url())).key("items").array();
            autopilot.feeds().latest(feed.url()).stream().limit(30)
                    .forEach(i -> j.object().put("id", i.id()).put("title", i.title()).put("size", i.size()).put("seeds", i.seeds()).endObject());
            j.endArray().endObject();
        }
        return j.endArray().toString();
    }

    private String phoneState() {
        SessionView s = downloads.view();
        Json j = new Json().object().put("live", s.liveRate()).put("up", s.uploadRate()).put("guarded", s.guarded()).put("free", s.freeBytes());
        j.key("torrents").array();
        for (TorrentView t : s.torrents()) {
            j.object().put("id", t.id()).put("name", t.name()).put("phase", t.phase().name().toLowerCase()).put("phaseLabel", t.phase().label)
                    .put("progress", t.progress()).put("size", t.wanted()).put("live", t.liveRate())
                    .put("eta", t.secondsLeft() > 0 ? t.secondsLeft() : t.liveSecondsLeft()).endObject();
        }
        return j.endArray().endObject().toString();
    }
}
