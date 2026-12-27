package app.bytehole.search;

import app.bytehole.core.Config;
import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.net.Search.Result;
import app.bytehole.net.Thumbs;
import app.bytehole.net.Web;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Every place that can be searched: those written in code, the site files that come with the app or arrive between app
 * updates, and the site files the user added. Keeps track of which are on and how each is doing.
 */
public final class Providers {
    /** Where newer site files are published. The address is the app's own repository. */
    static final String UPDATES = "https://raw.githubusercontent.com/zodyking/ByteHole/main/src/main/resources/providers/";
    private static final String OFF = "providersOff";
    private static final Duration UPDATE_EVERY = Duration.ofDays(1);
    private static final int REST_AFTER = 3;
    private static final Duration FIRST_REST = Duration.ofMinutes(5), LONGEST_REST = Duration.ofHours(1);

    public enum State { UNTRIED, GOOD, FAILING, RESTING, SIGN_IN }

    /** {@code millis} is how long the last answer took, {@code found} how many results it had, and {@code at} when, in epoch milliseconds. */
    public record Health(State state, long millis, int found, long at, String problem, int failures, long restUntil) {
        static final Health NEW = new Health(State.UNTRIED, 0, 0, 0, null, 0, 0);
    }

    /** One line in the settings. {@code own} files were added by the user and can be removed. */
    public record Listed(Provider provider, boolean on, boolean own, boolean login, Health health, Map<String, String> filled) {}

    public record Answer(List<Result> found, String problem) {}

    private final Config config;
    private final Limits limits;
    private final Vault vault;
    private final WebBridge bridge;
    private final List<Provider> coded;
    private final String updates;
    private final Path updateFile, ownFile;
    private final Map<String, Health> health = new ConcurrentHashMap<>();
    private volatile Map<String, Provider> all = Map.of();
    private volatile Set<String> own = Set.of();
    private Map<String, String> ownTexts = new LinkedHashMap<>();
    private int version;

    public Providers(Config config, List<Provider> coded) { this(config, coded, UPDATES, WebBridge.fromEnvironment()); }

    Providers(Config config, List<Provider> coded, String updates) { this(config, coded, updates, WebBridge.fromEnvironment()); }

    Providers(Config config, List<Provider> coded, String updates, WebBridge bridge) {
        this.config = config;
        this.coded = coded;
        this.updates = updates;
        this.bridge = bridge == null ? WebBridge.NONE : bridge;
        limits = new Limits(config);
        vault = new Vault(config.beside("providers.state"));
        updateFile = config.beside("providers-updated.json");
        ownFile = config.beside("providers-own.json");
        load();
    }

    public Limits limits() { return limits; }

    public boolean browserSignInAvailable() { return bridge.available(); }

    // ---- The list ----

    /** Later sources of a file win: bundled, then updated, then the user's own. A provider whose file is unchanged keeps its session. */
    private synchronized void load() {
        Bundle bundled = bundled(), updated = stored(updateFile);
        Bundle current = updated != null && updated.version() > bundled.version() ? updated : bundled;
        version = current.version();
        Bundle mine = stored(ownFile);
        ownTexts = new LinkedHashMap<>(mine == null ? Map.of() : mine.files());
        Map<String, Provider> next = new LinkedHashMap<>();
        for (Provider p : coded) next.put(p.id(), p);
        Set<String> codedIds = Set.copyOf(next.keySet());
        for (Map<String, String> files : List.of(current.files(), ownTexts)) {
            for (var file : files.entrySet()) {
                try {
                    Definition site = Definition.read(file.getValue());
                    if (codedIds.contains(site.id())) continue;
                    next.put(site.id(), all.get(site.id()) instanceof SiteProvider p && p.definition().equals(site) ? p : new SiteProvider(site, vault, limits, bridge));
                } catch (IOException e) {
                    Log.error("Search site file " + file.getKey() + " is unusable", e);
                }
            }
        }
        all = Collections.unmodifiableMap(next);
        own = Set.copyOf(ownTexts.keySet());
    }

    public int version() { return version; }

    public List<Listed> list() {
        return all.values().stream().map(p -> {
            SiteProvider site = p instanceof SiteProvider s ? s : null;
            Health h = health(p);
            return new Listed(p, on(p.id()), own.contains(p.id()), site != null && !site.definition().login().isEmpty(), h, site == null ? Map.of() : site.shown());
        }).toList();
    }

    private Health health(Provider p) {
        Health h = health.getOrDefault(p.id(), Health.NEW);
        if (p instanceof SiteProvider s && !s.ready()) return new Health(State.SIGN_IN, 0, 0, h.at(), null, 0, 0);
        return h.state() == State.RESTING && h.restUntil() < System.currentTimeMillis() ? new Health(State.FAILING, h.millis(), h.found(), h.at(), h.problem(), h.failures(), 0) : h;
    }

    /** Those a search asks: switched on, and not waiting for the user to sign in. */
    public List<Provider> active() {
        return all.values().stream().filter(p -> on(p.id()) && health(p).state() != State.SIGN_IN).toList();
    }

    public boolean on(String id) { return !off().contains(id); }

    private Set<String> off() { return new LinkedHashSet<>(Arrays.asList(config.text(OFF, "").split(","))); }

    public synchronized void turn(String id, boolean on) {
        if (!all.containsKey(id)) return;
        Set<String> off = off();
        off.remove("");
        if (on) off.remove(id);
        else off.add(id);
        config.set(OFF, String.join(",", off));
    }

    // ---- Asking ----

    /** Asks one provider, for no longer than the user's limit or {@code most}. A slow one carries on, so that what it fetches is not wasted. */
    public Answer ask(Provider provider, String query, Duration most) {
        return ask(provider, query, "all", most);
    }

    /** Asks one provider within a category (for plugins/providers that support category-scoped searches). */
    public Answer ask(Provider provider, String query, String category, Duration most) {
        Health before = health(provider);
        if (before.state() == State.RESTING) return new Answer(List.of(), provider.name() + " keeps failing, so it is resting for " + Math.max(1, (before.restUntil() - System.currentTimeMillis()) / 60_000) + " minutes.");
        Duration patience = limits.patience().compareTo(most) < 0 ? limits.patience() : most;
        String cat = category == null || category.isBlank() ? "all" : category;
        long start = System.nanoTime();
        CompletableFuture<Answer> answer = new CompletableFuture<>();
        Thread.ofVirtual().name("provider-" + provider.id()).start(() -> {
            try {
                List<Result> found = provider.search(query, cat);
                health.put(provider.id(), new Health(State.GOOD, (System.nanoTime() - start) / 1_000_000, found.size(), System.currentTimeMillis(), null, 0, 0));
                answer.complete(new Answer(found, null));
            } catch (IOException | RuntimeException e) {
                Log.info("Search at " + provider.name() + " failed: " + e);
                String reason = reason(e);
                failed(provider, e, reason, start);
                answer.complete(new Answer(List.of(), provider.name() + " did not work: " + reason + "."));
            } catch (InterruptedException e) {
                answer.complete(new Answer(List.of(), null));
            }
        });
        Answer late = new Answer(List.of(), provider.name() + " is taking too long. Try again in a minute.");
        Answer got = answer.completeOnTimeout(late, patience.toMillis(), TimeUnit.MILLISECONDS).join();
        if (got == late) failed(provider, null, "it took too long", start);
        return got;
    }

    private void failed(Provider provider, Exception e, String reason, long start) {
        health.compute(provider.id(), (id, old) -> {
            int failures = (old == null ? 0 : old.failures()) + 1;
            long now = System.currentTimeMillis();
            State state = e instanceof Provider.SignInNeeded ? State.SIGN_IN : failures >= REST_AFTER ? State.RESTING : State.FAILING;
            long rest = Math.min(LONGEST_REST.toMillis(), FIRST_REST.toMillis() << Math.min(6, Math.max(0, failures - REST_AFTER)));
            return new Health(state, (System.nanoTime() - start) / 1_000_000, 0, now, reason, failures, state == State.RESTING ? now + rest : 0);
        });
    }

    /** Fetches a result through the provider it came from, which may need its session. */
    public Web.Reply fetch(Result result) throws IOException, InterruptedException {
        for (Provider p : all.values()) if (p.name().equals(result.source())) return p.fetch(result);
        return result.link().startsWith("magnet:") ? new Web.Reply(null, result.link()) : Web.get(result.link());
    }

    /** Fetches a same-site thumbnail through the provider it came from without affecting provider health. */
    public Thumbs.Raw fetchImage(Result result, URI imageUri) throws IOException, InterruptedException {
        for (Provider p : all.values()) if (p.name().equals(result.source())) return p.fetchImage(imageUri);
        return null;
    }

    /** Fetches a same-site post/details HTML page through the provider it came from without affecting provider health. */
    public String fetchPage(Result result, URI pageUri) throws IOException, InterruptedException {
        for (Provider p : all.values()) if (p.name().equals(result.source())) return p.fetchPage(pageUri);
        return null;
    }

    /** Tries a provider now, even one that is resting. Returns what is wrong, or null. */
    public String test(String id) { return test(id, "linux"); }

    /** The same with the user's own words, to see what the site finds for them. */
    public String test(String id, String words) {
        Provider p = all.get(id);
        if (p == null) return "That site is gone.";
        health.remove(id);
        return ask(p, words, Duration.ofSeconds(60)).problem();
    }

    /** What the last test found, for the user. */
    public String tested(String id) {
        Provider p = all.get(id);
        Health h = health.get(id);
        if (p == null || h == null || h.state() != State.GOOD) return "That site is working.";
        return p.name() + " answered in " + String.format(java.util.Locale.ROOT, "%.1f", h.millis() / 1000.0) + " s and found " + (h.found() == 1 ? "1 torrent." : h.found() + " torrents.");
    }

    // ---- Looking at a site and changing it ----

    /** A site as its file describes it. Only the user's own sites can be changed. */
    public record Site(String id, String name, String address, String yaml, boolean own) {}

    public synchronized Site site(String id) {
        if (!(all.get(id) instanceof SiteProvider p)) return null;
        String yaml = ownTexts.get(id);
        if (yaml == null) {
            Bundle bundled = bundled(), updated = stored(updateFile);
            Bundle current = updated != null && updated.version() > bundled.version() ? updated : bundled;
            for (String text : current.files().values()) {
                try {
                    if (Definition.read(text).id().equals(id)) yaml = text;
                } catch (IOException e) {
                    // Not this one.
                }
            }
        }
        return new Site(id, p.name(), p.definition().link().toString(), yaml == null ? "" : yaml, own.contains(id));
    }

    /** Replaces the file of one of the user's own sites. It must still describe the same site. Returns what is wrong, or null. */
    public synchronized String save(String id, String yaml) {
        if (!own.contains(id)) return "Only sites you added can be changed.";
        try {
            Definition site = Definition.read(yaml);
            if (!site.id().equals(id)) return "The id has to stay " + id + ". To make another site, add the file as a new one.";
            if (all.values().stream().anyMatch(p -> p.name().equals(site.name()) && !p.id().equals(id))) return "Another site already has the name " + site.name() + ".";
            ownTexts.put(id, yaml);
            store(ownFile, new Bundle(1, ownTexts));
            health.remove(id);
            load();
            return null;
        } catch (IOException e) {
            return "That cannot be used: " + e.getMessage() + ".";
        }
    }

    /** Changes the name and the address of one of the user's own sites. A blank one stays as it is. Returns what is wrong, or null. */
    public synchronized String edit(String id, String name, String address) {
        String yaml = ownTexts.get(id);
        if (yaml == null || !own.contains(id)) return "Only sites you added can be changed.";
        if (!name.isBlank()) {
            if (name.strip().length() > 60) return "That name is too long.";
            yaml = LINE_NAME.matcher(yaml).replaceFirst(java.util.regex.Matcher.quoteReplacement("name: " + quoted(name.strip())));
        }
        if (!address.isBlank()) {
            URI link;
            try {
                link = SiteMaker.address(address);
            } catch (IOException | RuntimeException e) {
                return "That is not a web address.";
            }
            if (link.getHost() == null) return "That is not a web address.";
            String text = link.toString();
            yaml = LINE_LINK.matcher(yaml).replaceFirst(java.util.regex.Matcher.quoteReplacement("links:\n  - " + quoted(text.endsWith("/") ? text : text + "/")));
        }
        return save(id, yaml);
    }

    private static final java.util.regex.Pattern LINE_NAME = java.util.regex.Pattern.compile("(?m)^name:.*$");
    private static final java.util.regex.Pattern LINE_LINK = java.util.regex.Pattern.compile("(?m)^links:[ \\t]*(?:\\[[^\\]\\n]*\\]|\\r?\\n[ \\t]*-[ \\t]*.*)$");

    private static String quoted(String text) { return '"' + text.replace("\\", "\\\\").replace("\"", "\\\"") + '"'; }

    /** Works the site out again from its address, for when the site has changed its pages. The sign-in is kept. */
    public Made redetect(String id) {
        Site before = site(id);
        if (before == null || !before.own()) return new Made(false, false, "Only sites you added can be detected again.");
        Map<String, String> account = vault.get(id);
        SiteMaker maker = new SiteMaker(vault, limits, new SiteMaker.Account(account.getOrDefault("username", ""), account.getOrDefault("password", ""),
                account.getOrDefault("cookie", ""), account.getOrDefault("user_agent", "")), bridge);
        boolean kept = false;
        try {
            SiteMaker.Made made = maker.make(before.address());
            Definition next = Definition.read(made.yaml());
            String yaml = made.yaml();
            if (!next.id().equals(id)) yaml = java.util.regex.Pattern.compile("(?m)^id:.*$").matcher(yaml).replaceFirst("id: " + id);
            yaml = LINE_NAME.matcher(yaml).replaceFirst(java.util.regex.Matcher.quoteReplacement("name: " + quoted(before.name())));
            String wrong = save(id, yaml);
            if (wrong != null) return new Made(false, false, wrong);
            kept = true;
            return new Made(true, false, before.name() + " was worked out again. A test search for \"" + made.word() + "\" found " + (made.found() == 1 ? "1 torrent." : made.found() + " torrents."));
        } catch (IOException | RuntimeException e) {
            Log.info("No new site file for " + before.address() + ": " + e);
            return new Made(false, false, before.name() + " could not be worked out again, so it stays as it was: " + reason(e) + ".");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Made(false, false, "Stopped.");
        } finally {
            if (!kept) maker.undo();
        }
    }

    /** Keeps what the user filled in and signs in with it. A blank password keeps the one from before. Returns what is wrong, or null. */
    public String configure(String id, Map<String, String> given) {
        if (!(all.get(id) instanceof SiteProvider p)) return "That site has nothing to fill in.";
        Map<String, String> values = new LinkedHashMap<>(given);
        Map<String, String> before = vault.get(id);
        if (p.definition().link().getHost().equals(before.get("host:"))) {
            for (Provider.Setting s : p.settings()) {
                if (s.type().equals("password") && values.getOrDefault(s.name(), "").isEmpty() && before.containsKey(s.name())) {
                    if (s.name().equals("cookie") && !given.getOrDefault("password", "").isEmpty()) continue;
                    values.put(s.name(), before.get(s.name()));
                }
            }
        }
        p.configure(values);
        health.remove(id);
        try {
            p.signIn();
            return null;
        } catch (IOException | RuntimeException e) {
            failed(p, e, reason(e), System.nanoTime());
            return p.name() + " did not work: " + reason(e) + ".";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Stopped.";
        }
    }

    /** Result of opening an interactive Edge WebView2 sign-in window. */
    public record BrowserSignIn(boolean ok, String cookie, String userAgent, String said) {}

    /** Opens an interactive browser window for an existing site, saves its cookies and User-Agent, and verifies sign-in. */
    public BrowserSignIn browserSignInForProvider(String id) {
        if (!(all.get(id) instanceof SiteProvider p)) return new BrowserSignIn(false, "", "", "That site has nothing to sign in to.");
        long start = System.nanoTime();
        try {
            WebBridge.SignInReply reply = bridge.signIn(p.signInUrl(), "Sign in to " + p.name(), Duration.ofMinutes(5));
            p.applyBrowserSignIn(reply);
            health.remove(id);
            return new BrowserSignIn(true, "", reply.userAgent(), "Signed in to " + p.name() + ".");
        } catch (IOException | RuntimeException e) {
            Log.info("Browser sign-in for " + p.name() + " failed: " + e);
            failed(p, e, reason(e), start);
            return new BrowserSignIn(false, "", "", p.name() + " did not work: " + reason(e) + ".");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new BrowserSignIn(false, "", "", "Stopped.");
        }
    }

    /** Opens an interactive browser window for a new site address and returns the captured cookies and User-Agent. */
    public BrowserSignIn browserSignInForAddress(String address) {
        try {
            java.net.URI uri = SiteMaker.address(address);
            WebBridge.SignInReply reply = bridge.signIn(uri, "Sign in to " + uri.getHost(), Duration.ofMinutes(5));
            if (reply.cookieHeader().isBlank()) {
                return new BrowserSignIn(false, "", reply.userAgent(), "No sign-in cookies were captured. Finish signing in before closing the browser window.");
            }
            return new BrowserSignIn(true, reply.cookieHeader(), reply.userAgent(), "Signed in with browser for " + uri.getHost() + ".");
        } catch (IOException | RuntimeException e) {
            Log.info("Browser sign-in for " + address + " failed: " + e);
            return new BrowserSignIn(false, "", "", "Browser sign-in did not work: " + reason(e) + ".");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new BrowserSignIn(false, "", "", "Stopped.");
        }
    }

    public void signOut(String id) {
        if (all.get(id) instanceof SiteProvider p) p.configure(Map.of());
        health.remove(id);
    }

    public static String reason(Exception e) {
        if (e instanceof java.net.ConnectException || e instanceof java.net.http.HttpConnectTimeoutException) return "nothing answered at that address";
        if (e instanceof java.net.http.HttpTimeoutException) return "it did not answer in time";
        return e.getMessage() == null ? "it did not answer" : e.getMessage();
    }

    // ---- The user's own files ----

    /** {@code account} means it needs one that was not given. {@code said} is for the user either way. */
    public record Made(boolean added, boolean account, String said) {}

    /** Works out a site file from the site's address and adds it once it has found something real. Takes up to a minute and a half. */
    public Made make(String address, String username, String password, String cookie) {
        return make(address, username, password, cookie, "");
    }

    public Made make(String address, String username, String password, String cookie, String userAgent) {
        SiteMaker maker = new SiteMaker(vault, limits, new SiteMaker.Account(username, password, cookie, userAgent), bridge);
        boolean added = false;
        try {
            SiteMaker.Made made = maker.make(address);
            String host = Definition.read(made.yaml()).link().getHost(), problem = null;
            for (Provider p : all.values()) {
                if (p instanceof SiteProvider s && !own.contains(p.id()) && s.definition().links().stream().anyMatch(u -> u.getHost().equals(host))) {
                    problem = p.name() + " is already included.";
                }
            }
            if (problem == null) problem = add(made.yaml());
            if (problem != null) return new Made(false, false, problem);
            added = true;
            return new Made(true, false, made.name() + " is added. A test search for \"" + made.word() + "\" found " + (made.found() == 1 ? "1 torrent." : made.found() + " torrents.")
                    + (made.list() ? " It has no search ByteHole can use, so ByteHole looks through its list instead." : ""));
        } catch (IOException | RuntimeException e) {
            Log.info("No site file for " + address + ": " + e);
            return new Made(false, e instanceof SiteMaker.AccountNeeded || e instanceof SiteMaker.BrowsersOnly, "That site could not be added: " + reason(e) + ".");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Made(false, false, "Stopped.");
        } finally {
            if (!added) maker.undo();
        }
    }

    /** Adds a site file. Returns what is wrong, or null. */
    public synchronized String add(String yaml) {
        try {
            Definition site = Definition.read(yaml);
            if (all.containsKey(site.id()) && !own.contains(site.id())) return "A site called " + site.id() + " is already included.";
            if (all.values().stream().anyMatch(p -> p.name().equals(site.name()) && !p.id().equals(site.id()))) return "Another site already has the name " + site.name() + ".";
            ownTexts.put(site.id(), yaml);
            store(ownFile, new Bundle(1, ownTexts));
            load();
            return null;
        } catch (IOException e) {
            return "That site file cannot be used: " + e.getMessage() + ".";
        }
    }

    public synchronized void remove(String id) {
        if (!own.contains(id)) return;
        ownTexts.remove(id);
        try {
            store(ownFile, new Bundle(1, ownTexts));
        } catch (IOException e) {
            Log.error("Could not save the list of sites", e);
        }
        vault.put(id, Map.of());
        health.remove(id);
        load();
    }

    // ---- Updates ----

    private record Bundle(int version, Map<String, String> files) {}

    private static Bundle bundled() {
        try {
            Index index = index(resource("index.json"));
            Map<String, String> files = new LinkedHashMap<>();
            for (String file : index.files().keySet()) files.put(file, resource(file));
            return new Bundle(index.version(), files);
        } catch (IOException e) {
            Log.error("The search sites that come with the app are missing", e);
            return new Bundle(0, Map.of());
        }
    }

    private static String resource(String name) throws IOException {
        try (InputStream in = Providers.class.getResourceAsStream("/providers/" + name)) {
            if (in == null) throw new IOException(name + " is missing");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The published list: its version, and each file with its SHA-256. */
    record Index(int version, Map<String, String> files) {}

    static Index index(String json) throws IOException {
        try {
            Map<String, Object> top = Definition.map(Json.parse(json));
            if (!(top.get("version") instanceof Double v)) throw new IOException("the list has no version");
            Map<String, String> files = new LinkedHashMap<>();
            for (var each : Definition.map(top.get("files")).entrySet()) {
                if (!each.getKey().matches("[a-z0-9-]{1,60}\\.yml")) throw new IOException("the list names an odd file");
                files.put(each.getKey(), each.getValue().toString());
            }
            return new Index(v.intValue(), files);
        } catch (IllegalArgumentException e) {
            throw new IOException("the list made no sense", e);
        }
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Checks once a day. Called every so often from housekeeping, so it returns at once and works in the background. */
    public void keepUpdated() {
        long last;
        try {
            last = Long.parseLong(config.text("providersChecked", "0"));
        } catch (NumberFormatException e) {
            last = 0;
        }
        if (System.currentTimeMillis() - last < UPDATE_EVERY.toMillis()) return;
        config.set("providersChecked", Long.toString(System.currentTimeMillis()));
        Thread.ofVirtual().name("provider-update").start(() -> Log.info("Search sites: " + update()));
    }

    /** Takes newer site files if there are any. All of them must be whole and readable, or none is taken. Returns what happened. */
    public String update() {
        try {
            Index index = index(Web.get(updates + "index.json").text());
            if (index.version() <= version()) return "Your search sites are up to date.";
            Map<String, String> files = new LinkedHashMap<>();
            for (var each : index.files().entrySet()) {
                String text = Web.get(updates + each.getKey()).text();
                if (!sha256(text).equals(each.getValue())) throw new IOException(each.getKey() + " arrived damaged");
                Definition.read(text);
                files.put(each.getKey(), text);
            }
            synchronized (this) {
                store(updateFile, new Bundle(index.version(), files));
                load();
            }
            return "Search sites updated.";
        } catch (IOException | RuntimeException e) {
            Log.info("Search site update failed: " + e);
            return "Search sites could not be updated: " + reason(e) + ".";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Stopped.";
        }
    }

    private static Bundle stored(Path file) {
        if (!Files.exists(file)) return null;
        try {
            Map<String, Object> top = Definition.map(Json.parse(Files.readString(file)));
            Map<String, String> files = new LinkedHashMap<>();
            Definition.map(top.get("files")).forEach((k, v) -> files.put(k, v.toString()));
            return new Bundle(top.get("version") instanceof Double v ? v.intValue() : 0, files);
        } catch (IOException | IllegalArgumentException e) {
            Log.error(file.getFileName() + " is unreadable", e);
            return null;
        }
    }

    private static void store(Path file, Bundle bundle) throws IOException {
        Json j = new Json().object().put("version", bundle.version()).key("files").object();
        bundle.files().forEach(j::put);
        Path draft = file.resolveSibling(file.getFileName() + ".new.json");
        Files.writeString(draft, j.endObject().endObject().toString());
        Files.move(draft, file, StandardCopyOption.REPLACE_EXISTING);
    }
}
