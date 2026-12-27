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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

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
        return ask(provider, query, category, most, null, null);
    }

    /**
     * Asks one provider with optional live page streaming ({@code onBatch}) and cooperative cancellation
     * ({@code cancelled}). When earlier pages already streamed results and the time budget runs out during later
     * pagination, the provider is marked healthy with the results already delivered rather than failing.
     */
    public Answer ask(Provider provider, String query, String category, Duration most,
            Consumer<List<Result>> onBatch, BooleanSupplier cancelled) {
        Health before = health(provider);
        if (before.state() == State.RESTING) return new Answer(List.of(), provider.name() + " keeps failing, so it is resting for " + Math.max(1, (before.restUntil() - System.currentTimeMillis()) / 60_000) + " minutes.");
        Duration patience = limits.patience().compareTo(most) < 0 ? limits.patience() : most;
        String cat = category == null || category.isBlank() ? "all" : category;
        long start = System.nanoTime();
        AtomicBoolean timedOut = new AtomicBoolean();
        AtomicInteger streamed = new AtomicInteger();
        BooleanSupplier stop = () -> timedOut.get() || (cancelled != null && cancelled.getAsBoolean());
        Consumer<List<Result>> forward = onBatch == null ? null : batch -> {
            if (batch != null && !batch.isEmpty() && !stop.getAsBoolean()) {
                streamed.addAndGet(batch.size());
                onBatch.accept(batch);
            }
        };
        CompletableFuture<Answer> answer = new CompletableFuture<>();
        Thread worker = Thread.ofVirtual().name("provider-" + provider.id()).start(() -> {
            try {
                List<Result> found = provider.search(query, cat, forward, stop);
                health.put(provider.id(), new Health(State.GOOD, (System.nanoTime() - start) / 1_000_000, found.size(), System.currentTimeMillis(), null, 0, 0));
                answer.complete(new Answer(found, null));
            } catch (IOException | RuntimeException e) {
                if (streamed.get() > 0) {
                    Log.info("Stopped fetching more pages from " + provider.name() + ": " + e);
                    health.put(provider.id(), new Health(State.GOOD, (System.nanoTime() - start) / 1_000_000, streamed.get(), System.currentTimeMillis(), null, 0, 0));
                    answer.complete(new Answer(List.of(), null));
                    return;
                }
                Log.info("Search at " + provider.name() + " failed: " + e);
                String reason = reason(e);
                failed(provider, e, reason, start);
                answer.complete(new Answer(List.of(), provider.name() + " did not work: " + reason + "."));
            } catch (InterruptedException e) {
                answer.complete(new Answer(List.of(), null));
            }
        });
        Answer late = new Answer(List.of(), provider.name() + " is taking too long. Try again in a minute.");
        try {
            return answer.get(patience.toMillis(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            timedOut.set(true);
            worker.interrupt();
            if (streamed.get() > 0) {
                health.put(provider.id(), new Health(State.GOOD, (System.nanoTime() - start) / 1_000_000, streamed.get(), System.currentTimeMillis(), null, 0, 0));
                return new Answer(List.of(), null);
            }
            failed(provider, null, "it took too long", start);
            return late;
        } catch (InterruptedException e) {
            timedOut.set(true);
            worker.interrupt();
            Thread.currentThread().interrupt();
            return new Answer(List.of(), null);
        } catch (java.util.concurrent.ExecutionException e) {
            return new Answer(List.of(), null);
        }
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

    /** Tries a provider now, even one that is resting. Returns what is wrong, or null. */
    public String test(String id) {
        Provider p = all.get(id);
        if (p == null) return "That site is gone.";
        health.remove(id);
        return ask(p, "linux", Duration.ofSeconds(60)).problem();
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

    /** Returns an included (built-in) SiteProvider whose links match {@code target}'s host, or null. */
    private SiteProvider matchingIncludedSite(URI target) {
        if (target == null || target.getHost() == null) return null;
        String bareTarget = target.getHost().toLowerCase(java.util.Locale.ROOT).replaceFirst("^www\\.", "");
        for (Provider p : all.values()) {
            if (p instanceof SiteProvider s && !own.contains(p.id())) {
                for (URI link : s.definition().links()) {
                    if (link.getHost() != null
                            && link.getHost().toLowerCase(java.util.Locale.ROOT).replaceFirst("^www\\.", "").equals(bareTarget)) {
                        return s;
                    }
                }
            }
        }
        return null;
    }

    /** Opens an interactive browser window for a new site address and returns the captured cookies and User-Agent. */
    public BrowserSignIn browserSignInForAddress(String address) {
        try {
            java.net.URI uri = SiteMaker.address(address);
            SiteProvider included = matchingIncludedSite(uri);
            java.net.URI target = included != null ? included.signInUrl() : uri;
            String title = "Sign in to " + (included != null ? included.name() : uri.getHost());
            WebBridge.SignInReply reply = bridge.signIn(target, title, Duration.ofMinutes(5));
            if (reply.cookieHeader().isBlank()) {
                return new BrowserSignIn(false, "", reply.userAgent(), "No sign-in cookies were captured. Finish signing in before closing the browser window.");
            }
            return new BrowserSignIn(true, reply.cookieHeader(), reply.userAgent(), "Signed in with browser for " + (included != null ? included.name() : uri.getHost()) + ".");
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
        try {
            URI target = SiteMaker.address(address);
            SiteProvider included = matchingIncludedSite(target);
            if (included != null) {
                return configureIncludedSite(included, username, password, cookie, userAgent);
            }
        } catch (IOException e) {
            return new Made(false, false, "That site could not be added: " + reason(e) + ".");
        }
        SiteMaker maker = new SiteMaker(vault, limits, new SiteMaker.Account(username, password, cookie, userAgent), bridge);
        boolean added = false;
        try {
            SiteMaker.Made made = maker.make(address);
            URI finalLink = Definition.read(made.yaml()).link();
            SiteProvider includedAfter = matchingIncludedSite(finalLink);
            if (includedAfter != null) {
                return configureIncludedSite(includedAfter, username, password, cookie, userAgent);
            }
            String problem = add(made.yaml());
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

    /** Seamlessly configures and turns on an already-included provider when the user enters its address in "Add site". */
    private Made configureIncludedSite(SiteProvider included, String username, String password, String cookie, String userAgent) {
        boolean hasAccount = !(username == null || username.isBlank())
                || !(password == null || password.isEmpty())
                || !(cookie == null || cookie.isBlank());
        if (!included.definition().login().isEmpty()) {
            if (!hasAccount) {
                if (included.ready()) {
                    turn(included.id(), true);
                    return new Made(true, false, included.name() + " is already included and is turned on.");
                }
                return new Made(false, true, included.name() + " is already included in ByteHole and needs sign-in. Fill in your account below or click Sign in with browser.");
            }
            Map<String, String> values = new LinkedHashMap<>();
            if (username != null && !username.isBlank()) values.put("username", username.strip());
            if (password != null && !password.isEmpty()) values.put("password", password);
            if (cookie != null && !cookie.isBlank()) values.put("cookie", cookie.strip());
            if (userAgent != null && !userAgent.isBlank()) values.put("user_agent", userAgent.strip());
            String problem = configure(included.id(), values);
            if (problem != null) return new Made(false, true, problem);
            turn(included.id(), true);
            return new Made(true, false, included.name() + " is already included — ByteHole signed you in and turned it on.");
        }
        turn(included.id(), true);
        return new Made(true, false, included.name() + " is already included and is turned on.");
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
