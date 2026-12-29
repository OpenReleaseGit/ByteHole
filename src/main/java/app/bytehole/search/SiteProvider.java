package app.bytehole.search;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.net.Classifier;
import app.bytehole.net.Search.Result;
import app.bytehole.net.Thumbs;
import app.bytehole.net.Web;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;

/** Searches one site the way its {@link Definition} describes. */
final class SiteProvider implements Provider {
    private static final Pattern SIZE = Pattern.compile("([\\d.,]+)\\s*([KMGTP]?)I?B?", Pattern.CASE_INSENSITIVE);
    private static final Pattern YEAR = Pattern.compile("\\b(19|20)\\d\\d\\b");
    private static final Pattern QUOTED_CONTAINS = Pattern.compile(":contains\\((['\"])(.*?)\\1\\)");
    private static final String CHALLENGE_MSG = "it requires a browser check (Cloudflare). Use Sign in with browser, or paste a browser cookie and User-Agent";
    private static final int MAX_ROWS = 300;

    private final Definition site;
    private final Vault vault;
    private final Browser browser;
    private final Charset charset;
    private volatile URI activeLink;
    private volatile List<Result> gathered = List.of();
    private volatile Consumer<List<Result>> progress = rows -> {};
    private boolean signedIn;
    static final int PAGE_CONCURRENCY = Browser.PAGE_CONCURRENCY;

    SiteProvider(Definition site, Vault vault, Limits limits) {
        this(site, vault, limits, WebBridge.fromEnvironment());
    }

    SiteProvider(Definition site, Vault vault, Limits limits, WebBridge bridge) {
        this.site = site;
        this.vault = vault;
        this.browser = new Browser(limits, site.requestDelay(), bridge);
        this.charset = Charset.isSupported(site.charset()) ? Charset.forName(site.charset()) : StandardCharsets.UTF_8;
        this.activeLink = site.link();
        Map<String, String> stored = saved();
        applySavedUserAgent(stored);
        String session = stored.get("session:");
        if (session == null) return;
        try {
            browser.restore(session);
            signedIn = true;
        } catch (RuntimeException e) {
            Log.info("Starting a new session at " + site.name() + ": " + e);
        }
    }

    @Override public String id() { return site.id(); }
    @Override public String name() { return site.name(); }
    @Override public String about() { return site.description(); }
    @Override public List<Setting> settings() { return site.settings(); }
    Definition definition() { return site; }
    URI activeLink() { return activeLink; }
    /** Rows collected so far in the current search, so a timed-out wait can still keep them. */
    List<Result> gathered() { return gathered; }

    void watch(Consumer<List<Result>> progress) { this.progress = progress == null ? rows -> {} : progress; }

    /** What the user filled in, as long as the site is still at the address it was filled in for. */
    private Map<String, String> saved() {
        Map<String, String> saved = vault.get(site.id());
        return site.link().getHost().equals(saved.get("host:")) ? saved : Map.of();
    }

    private void applySavedUserAgent(Map<String, String> stored) {
        String ua = stored.getOrDefault("user_agent", stored.getOrDefault("ua:", ""));
        browser.userAgent(ua);
    }

    void configure(Map<String, String> given) {
        Map<String, String> values = new HashMap<>();
        for (Setting s : site.settings()) if (!given.getOrDefault(s.name(), "").isEmpty()) values.put(s.name(), given.get(s.name()));
        for (String extra : new String[] {"cookie", "user_agent"}) {
            if (!given.getOrDefault(extra, "").isEmpty()) values.put(extra, given.get(extra));
        }
        if (!values.isEmpty()) values.put("host:", site.link().getHost());
        vault.put(site.id(), values);
        applySavedUserAgent(values);
        forget();
    }

    /** The page to open in an interactive WebView2 sign-in window. */
    URI signInUrl() throws IOException {
        Map<String, Object> login = site.login();
        if (login.isEmpty()) return activeLink;
        String path = Template.fill(Definition.text(login.get("path")), values());
        return path.isBlank() ? activeLink : resolve(activeLink, path);
    }

    /** Stores cookies and User-Agent captured from the interactive WebView2 sign-in window, then verifies sign-in. */
    void applyBrowserSignIn(WebBridge.SignInReply reply) throws IOException, InterruptedException {
        if (reply == null || (reply.cookieHeader().isBlank() && reply.cookies().isEmpty())) {
            throw new SignInNeeded("no sign-in cookies were captured. Finish signing in before closing the browser window");
        }
        Map<String, String> values = new HashMap<>(saved());
        values.remove("session:");
        values.put("host:", site.link().getHost());
        if (!reply.cookieHeader().isBlank()) values.put("cookie", reply.cookieHeader());
        if (!reply.userAgent().isBlank()) {
            values.put("user_agent", reply.userAgent());
            values.put("ua:", reply.userAgent());
        }
        vault.put(site.id(), values);
        applySavedUserAgent(values);
        forget();
        ensureSignedIn();
    }

    /** What is filled in, without passwords. */
    Map<String, String> shown() {
        Map<String, String> shown = new LinkedHashMap<>(saved());
        site.settings().stream().filter(s -> s.type().equals("password")).forEach(s -> shown.computeIfPresent(s.name(), (k, v) -> ""));
        shown.remove("host:");
        shown.remove("session:");
        shown.remove("ua:");
        return shown;
    }

    boolean ready() {
        if (site.login().isEmpty()) return true;
        Map<String, String> stored = saved();
        if (!stored.getOrDefault("cookie", "").isBlank()) return true;
        List<Setting> required = site.settings().stream()
                .filter(s -> List.of("text", "password").contains(s.type()) && !s.optional())
                .toList();
        if (!required.isEmpty()) {
            return required.stream().allMatch(s -> !s.fallback().isEmpty() || !stored.getOrDefault(s.name(), "").isBlank());
        }
        return !stored.getOrDefault("username", "").isBlank() && !stored.getOrDefault("password", "").isEmpty();
    }

    private synchronized void forget() {
        browser.clearCookies();
        browser.forgetPages();
        signedIn = false;
    }

    private Map<String, Object> values() {
        return values(activeLink);
    }

    private Map<String, Object> values(URI base) {
        Map<String, Object> values = new HashMap<>();
        Map<String, String> saved = saved();
        for (Setting s : site.settings()) values.put("Config." + s.name(), checked(s, saved.getOrDefault(s.name(), saved.isEmpty() || !s.type().equals("checkbox") ? s.fallback() : "")));
        if (saved.containsKey("cookie")) values.putIfAbsent("Config.cookie", saved.get("cookie"));
        if (saved.containsKey("user_agent")) values.putIfAbsent("Config.user_agent", saved.get("user_agent"));
        values.put("Config.sitelink", base.toString());
        values.put("True", "True");
        values.put("Today.Year", String.valueOf(java.time.Year.now().getValue()));
        return values;
    }

    private static String checked(Setting s, String value) { return s.type().equals("checkbox") && value.equals("false") ? "" : value; }

    private List<URI> candidateLinks() {
        List<URI> ordered = new ArrayList<>();
        ordered.add(activeLink);
        for (URI candidate : site.links()) if (!ordered.contains(candidate)) ordered.add(candidate);
        return ordered;
    }

    // ---- Signing in ----

    @Override
    public void signIn() throws IOException, InterruptedException {
        forget();
        ensureSignedIn();
    }

    private synchronized void ensureSignedIn() throws IOException, InterruptedException {
        Map<String, Object> login = site.login();
        if (login.isEmpty() || signedIn) return;
        if (!ready()) throw new SignInNeeded("it needs you to sign in");
        applySavedUserAgent(saved());

        IOException lastError = null;
        for (URI base : candidateLinks()) {
            try {
                signInAt(base, login);
                activeLink = base;
                signedIn = true;
                keepSession();
                return;
            } catch (SignInNeeded e) {
                lastError = e;
                // Only fall back to a mirror for a challenge; wrong credentials will also be wrong on mirrors.
                if (!e.getMessage().contains("Cloudflare")) throw e;
            } catch (IOException e) {
                lastError = e;
            }
        }
        throw lastError;
    }

    private void signInAt(URI base, Map<String, Object> login) throws IOException, InterruptedException {
        Map<String, Object> values = values(base);
        String method = Definition.text(login.getOrDefault("method", "form"));
        Map<String, String> headers = headers(login, values);
        String cookie = Definition.text(values.get("Config.cookie"));
        boolean useCookie = method.equals("cookie") || !cookie.isBlank();
        URI address = resolve(base, Template.fill(Definition.text(login.get("path")), values));
        if (!useCookie) for (Object each : Definition.list(login.get("cookies"))) browser.addCookies(base, Template.fill(Definition.text(each), values));
        Browser.Page page = null;
        if (useCookie) {
            browser.addCookies(base, cookie);
        } else {
            switch (method) {
                case "get" -> page = browser.send(withQuery(address, encoded(inputs(login.get("inputs"), values))), null, headers);
                case "post" -> page = browser.send(address, encoded(inputs(login.get("inputs"), values)), headers);
                default -> page = submitForm(base, login, address, values, headers);
            }
        }
        if (page != null) {
            if (Browser.isChallenge(page)) throw new SignInNeeded(CHALLENGE_MSG);
            Document answer = html(page);
            for (Object each : Definition.list(login.get("error"))) {
                Map<String, Object> error = Definition.map(each);
                Element shown = select(answer, Definition.text(error.get("selector")));
                if (shown == null) continue;
                Map<String, Object> message = Definition.map(error.get("message"));
                String said = message.isEmpty() ? shown.text() : Definition.text(field(message, shown, null, values));
                throw new SignInNeeded("it refused the sign-in" + (said.isBlank() ? "" : ", saying: " + (said.length() > 160 ? said.substring(0, 160) : said)));
            }
            if (page.status() >= 500) throw new IOException("it answered with error " + page.status());
            if (page.status() >= 400) throw new SignInNeeded("it refused the sign-in with error " + page.status());
        }
        Map<String, Object> test = Definition.map(login.get("test"));
        if (!test.isEmpty()) {
            Browser.Page check = browser.send(resolve(base, Template.fill(Definition.text(test.get("path")), values)), null, headers);
            if (Browser.isChallenge(check)) throw new SignInNeeded(CHALLENGE_MSG);
            if (check.status() >= 500) throw new IOException("it answered with error " + check.status());
            String selector = Definition.text(test.get("selector"));
            if (check.status() >= 400 || !selector.isEmpty() && select(html(check), selector) == null) throw new SignInNeeded("it did not accept the sign-in details");
        }
    }

    private Browser.Page submitForm(URI base, Map<String, Object> login, URI address, Map<String, Object> values, Map<String, String> headers) throws IOException, InterruptedException {
        Browser.Page page = browser.send(address, null, headers);
        if (Browser.isChallenge(page)) throw new SignInNeeded(CHALLENGE_MSG);
        Document document = html(page);
        Element form = select(document, Definition.text(login.getOrDefault("form", "form")));
        if (form == null) throw new IOException("its sign-in form was not found");
        Map<String, String> fields = new LinkedHashMap<>();
        for (Element input : form.select("input[name], textarea[name]")) {
            String type = input.attr("type").toLowerCase(Locale.ROOT);
            if ((type.equals("checkbox") || type.equals("radio")) && !input.hasAttr("checked")) continue;
            fields.put(input.attr("name"), input.val());
        }
        boolean named = "true".equals(Definition.text(login.get("selectors"))); // the names are selectors for the inputs
        for (var each : inputs(login.get("inputs"), values).entrySet()) {
            Element input = named ? select(form, each.getKey()) : null;
            if (named && input == null) throw new IOException("its sign-in form has changed");
            fields.put(named ? input.attr("name") : each.getKey(), each.getValue());
        }
        for (var each : Definition.map(login.get("selectorinputs")).entrySet()) {
            Map<String, Object> rule = Definition.map(each.getValue());
            String value = field(rule, document, null, values);
            if (value != null || !"true".equals(Definition.text(rule.get("optional")))) fields.put(each.getKey(), Definition.text(value));
        }
        Map<String, String> query = new LinkedHashMap<>();
        for (var each : Definition.map(login.get("getselectorinputs")).entrySet()) query.put(each.getKey(), Definition.text(field(Definition.map(each.getValue()), document, null, values)));
        String action = login.containsKey("submitpath") ? Definition.text(login.get("submitpath")) : form.attr("action");
        return browser.send(withQuery(resolve(action.isEmpty() || !login.containsKey("submitpath") ? page.at() : base, action), encoded(query)), encoded(fields), headers);
    }

    private void keepSession() {
        Map<String, String> kept = new HashMap<>(saved());
        kept.put("host:", site.link().getHost());
        kept.put("session:", browser.session());
        if (!browser.userAgent().equals(Browser.DEFAULT_USER_AGENT)) kept.put("ua:", browser.userAgent());
        vault.put(site.id(), kept);
    }

    /** Whether the page shows that the session ran out. Challenge pages are handled separately so cookies stay intact. */
    private boolean signedOut(Browser.Page page, boolean json) {
        if (site.login().isEmpty() || Browser.isChallenge(page)) return false;
        if (page.status() == 401 || page.status() == 403) return true;
        String selector = Definition.text(Definition.map(site.login().get("test")).get("selector"));
        return !json && !selector.isEmpty() && select(html(page), selector) == null;
    }

    // ---- Searching ----

    @Override
    public List<Result> search(String query) throws IOException, InterruptedException {
        gathered = List.of();
        ensureSignedIn();
        IOException lastError = null;
        for (URI base : candidateLinks()) {
            try {
                if (!base.equals(activeLink)) {
                    activeLink = base;
                    String cookie = saved().getOrDefault("cookie", "");
                    if (!cookie.isBlank()) browser.addCookies(base, cookie);
                }
                return searchAt(base, query);
            } catch (SignInNeeded e) {
                throw e;
            } catch (IOException e) {
                lastError = e;
            }
        }
        throw lastError;
    }

    private List<Result> searchAt(URI base, String query) throws IOException, InterruptedException {
        Map<String, Object> values = values(base), search = site.search();
        values.put("Query.Q", query);
        values.put("Query.Keywords", query);
        values.put("Keywords", Filters.apply(search.get("keywordsfilters"), query, values, charset));
        values.put("Categories", List.of());
        List<Object> paths = new ArrayList<>(Definition.list(search.get("paths")));
        if (paths.isEmpty()) paths.add(Map.of("path", Definition.text(search.get("path"))));

        List<Result> results = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        gathered = List.of();
        Map<String, Object> paging = Definition.map(search.get("pages"));
        int pageSize = paging.isEmpty() ? 0 : Math.max(1, whole(paging.get("size"), 50));
        int pageCount = paging.isEmpty() ? 1 : Math.max(1, whole(paging.get("count"), 1));
        int cap = paging.isEmpty() ? Integer.MAX_VALUE : Math.max(1, whole(paging.get("cap"), 200));
        String pageParam = paging.isEmpty() ? "" : Definition.text(paging.getOrDefault("param", "start"));
        for (Object each : paths) {
            Map<String, Object> path = Definition.map(each);
            boolean json = "json".equals(Definition.text(Definition.map(path.get("response")).get("type")));
            Browser.Page first = fetchSearchPage(base, path, values, json, false);
            List<Result> firstRows = json ? jsonRows(first, values, query) : htmlRows(first, path, values, query);
            addRows(results, seen, firstRows, cap);
            publish(results);
            if (pageParam.isEmpty() || pageCount <= 1 || firstRows.isEmpty() || results.size() >= cap) continue;
            fetchLaterPages(base, path, values, query, json, pageParam, pageSize, pageCount, cap, results, seen);
        }
        return results;
    }

    /** Later pages go out together, with a cap so the site is not flooded. Rows are published in page order. */
    private void fetchLaterPages(URI base, Map<String, Object> path, Map<String, Object> values, String query, boolean json,
                                 String pageParam, int pageSize, int pageCount, int cap, List<Result> results, Set<String> seen)
            throws IOException, InterruptedException {
        @SuppressWarnings("unchecked")
        List<Result>[] pages = new List[pageCount];
        AtomicBoolean stop = new AtomicBoolean();
        IOException[] failure = new IOException[1];
        try (ExecutorService pool = Executors.newFixedThreadPool(PAGE_CONCURRENCY)) {
            int submitted = 0;
            for (int pageIndex = 1; pageIndex < pageCount && submitted < PAGE_CONCURRENCY; pageIndex++, submitted++) {
                submitPage(pool, pages, stop, failure, base, path, values, query, json, pageParam, pageSize, pageIndex);
            }
            int nextSubmit = 1 + submitted;
            for (int next = 1; next < pageCount; next++) {
                List<Result> rows;
                synchronized (pages) {
                    while (pages[next] == null && failure[0] == null && !Thread.currentThread().isInterrupted()) pages.wait(50);
                    rows = pages[next];
                }
                if (rows == null) break;
                int before = results.size();
                addRows(results, seen, rows, cap);
                publish(results);
                if (rows.isEmpty() || results.size() == before || results.size() >= cap) {
                    stop.set(true);
                    break;
                }
                if (nextSubmit < pageCount) {
                    submitPage(pool, pages, stop, failure, base, path, values, query, json, pageParam, pageSize, nextSubmit++);
                }
            }
        }
        if (failure[0] != null && results.size() <= 0) throw failure[0];
    }

    private void submitPage(ExecutorService pool, List<Result>[] pages, AtomicBoolean stop, IOException[] failure,
                            URI base, Map<String, Object> path, Map<String, Object> values, String query, boolean json,
                            String pageParam, int pageSize, int pageIndex) {
        pool.submit(() -> {
            if (stop.get()) {
                synchronized (pages) { pages[pageIndex] = List.of(); pages.notifyAll(); }
                return;
            }
            try {
                Map<String, Object> asked = laterPage(path, pageParam, pageIndex * pageSize);
                Browser.Page page = fetchSearchPage(base, asked, values, json, true);
                List<Result> rows = json ? jsonRows(page, values, query) : htmlRows(page, asked, values, query);
                synchronized (pages) { pages[pageIndex] = rows; pages.notifyAll(); }
            } catch (IOException e) {
                synchronized (pages) {
                    if (failure[0] == null) failure[0] = e;
                    pages[pageIndex] = List.of();
                    pages.notifyAll();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stop.set(true);
                synchronized (pages) { pages[pageIndex] = List.of(); pages.notifyAll(); }
            }
        });
    }

    private static void addRows(List<Result> results, Set<String> seen, List<Result> rows, int cap) {
        for (Result row : rows) {
            if (results.size() >= cap) break;
            if (seen.add(row.link())) results.add(row);
        }
    }

    private void publish(List<Result> results) {
        gathered = List.copyOf(results);
        progress.accept(gathered);
    }

    /** Later pages keep the same path and add the site's offset parameter, such as RuTracker's {@code start}. */
    private static Map<String, Object> laterPage(Map<String, Object> path, String param, int offset) {
        Map<String, Object> later = new HashMap<>(path);
        Map<String, Object> inputs = new LinkedHashMap<>(Definition.map(path.get("inputs")));
        inputs.put(param, String.valueOf(offset));
        later.put("inputs", inputs);
        return later;
    }

    private Browser.Page fetchSearchPage(URI base, Map<String, Object> path, Map<String, Object> values, boolean json) throws IOException, InterruptedException {
        return fetchSearchPage(base, path, values, json, false);
    }

    private Browser.Page fetchSearchPage(URI base, Map<String, Object> path, Map<String, Object> values, boolean json, boolean together) throws IOException, InterruptedException {
        Browser.Page page = ask(base, path, values, together);
        if (Browser.isChallenge(page)) throw new SignInNeeded(CHALLENGE_MSG);
        if (signedOut(page, json)) {
            synchronized (this) {
                forget();
                ensureSignedIn();
                page = ask(activeLink, path, values(activeLink), together);
            }
            if (Browser.isChallenge(page)) throw new SignInNeeded(CHALLENGE_MSG);
            if (signedOut(page, json)) throw new SignInNeeded("it signed you out again right away");
        }
        if (page.status() != 200) throw new IOException("it answered with error " + page.status());
        return page;
    }

    private static int whole(Object value, int fallback) {
        long n = number(Definition.text(value));
        return n < 1 ? fallback : (int) Math.min(n, Integer.MAX_VALUE);
    }

    private Browser.Page ask(URI base, Map<String, Object> path, Map<String, Object> values) throws IOException, InterruptedException {
        return ask(base, path, values, false);
    }

    private Browser.Page ask(URI base, Map<String, Object> path, Map<String, Object> values, boolean together) throws IOException, InterruptedException {
        Map<String, Object> search = site.search(), safe = new HashMap<>(values);
        for (String key : new String[] {"Keywords", "Query.Q", "Query.Keywords"}) safe.put(key, URLEncoder.encode(Definition.text(values.get(key)), charset).replace("+", "%20"));
        URI address = resolve(base, Template.fill(Definition.text(path.get("path")), safe));
        Map<String, String> inputs = new LinkedHashMap<>();
        StringBuilder raw = new StringBuilder();
        Map<String, Object> wanted = new LinkedHashMap<>();
        if (!"false".equals(Definition.text(path.get("inheritinputs")))) wanted.putAll(Definition.map(search.get("inputs")));
        wanted.putAll(Definition.map(path.get("inputs")));
        if (wanted.remove("$raw") instanceof String text) raw.append(Template.fill(text, safe));
        boolean empties = "true".equals(Definition.text(search.get("allowEmptyInputs")));
        inputs(wanted, values).forEach((k, v) -> { if (empties || !v.isEmpty()) inputs.put(k, v); });
        String form = encoded(inputs);
        if (!raw.isEmpty()) form = form.isEmpty() ? raw.toString() : form + "&" + raw;
        Map<String, String> headers = headers(search, values);
        if ("post".equalsIgnoreCase(Definition.text(path.get("method")))) return browser.send(address, form, headers);
        URI queryAddress = withQuery(address, form);
        return together ? browser.readTogether(queryAddress, headers) : browser.read(queryAddress, headers);
    }

    private List<Result> htmlRows(Browser.Page page, Map<String, Object> path, Map<String, Object> values, String query) throws IOException {
        if (page.body() == null) return List.of();
        String text = Filters.apply(site.search().get("preprocessingfilters"), page.text(pageCharset(page)), values, charset);
        boolean xml = "xml".equals(Definition.text(Definition.map(path.get("response")).get("type")));
        Document document = xml ? Jsoup.parse(text, page.at().toString(), Parser.xmlParser()) : Jsoup.parse(text, page.at().toString());
        Map<String, Object> rows = Definition.map(site.search().get("rows"));
        List<Element> found = new ArrayList<>(document.select(selector(Template.fill(Definition.text(rows.get("selector")), values))));
        int after = (int) Math.max(0, number(Definition.text(rows.get("after"))));
        List<Result> results = new ArrayList<>();
        for (int i = 0; i < found.size() && results.size() < MAX_ROWS; i += after + 1) {
            Element row = found.get(i);
            for (int k = 1; k <= after && i + k < found.size(); k++) row.append(found.get(i + k).html());
            add(results, row, null, page.at(), rows, values, query);
        }
        return results;
    }

    private List<Result> jsonRows(Browser.Page page, Map<String, Object> values, String query) throws IOException {
        Object document;
        try {
            document = Json.parse(page.text(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new IOException("its answer made no sense", e);
        }
        Map<String, Object> rows = Definition.map(site.search().get("rows"));
        String inner = Definition.text(rows.get("attribute"));
        Object found = lookUp(document, Template.fill(Definition.text(rows.get("selector")), values));
        if (found == null) throw new IOException("its answer has no list of results");
        List<Result> results = new ArrayList<>();
        for (Object row : Definition.list(found)) {
            if (results.size() >= MAX_ROWS) break;
            if (!inner.isEmpty() && row instanceof Map<?, ?> parent && lookUp(row, inner) != null) {
                for (Object child : Definition.list(lookUp(row, inner))) {
                    Map<String, Object> joined = new HashMap<>(Definition.map(child));
                    joined.put("..", parent);
                    add(results, null, joined, page.at(), rows, values, query);
                }
            } else {
                add(results, null, row, page.at(), rows, values, query);
            }
        }
        return results;
    }

    private void add(List<Result> results, Element row, Object json, URI at, Map<String, Object> rows, Map<String, Object> base, String query) throws IOException {
        Map<String, Object> values = new HashMap<>(base);
        Map<String, String> fields = new HashMap<>();
        for (var each : Definition.map(site.search().get("fields")).entrySet()) {
            String[] key = each.getKey().split("\\|");
            Map<String, Object> rule = Definition.map(each.getValue());
            String value = field(rule, row, json, values);
            boolean append = List.of(key).contains("append");
            if (value == null) value = rule.containsKey("default") ? Template.fill(Definition.text(rule.get("default")), values) : "";
            if (append) value = fields.getOrDefault(key[0], "") + value;
            fields.put(key[0], value);
            values.put("Result." + key[0], value);
        }
        for (Object each : Definition.list(rows.get("filters"))) if ("andmatch".equals(Definition.text(Definition.map(each).get("name"))) && !hasAll(fields.get("title"), query)) return;
        Result result = result(fields, at);
        if (result != null) results.add(result);
    }

    private static boolean hasAll(String title, String query) {
        List<String> words = words(title);
        return words(query).stream().allMatch(w -> words.stream().anyMatch(t -> t.contains(w)));
    }

    private static List<String> words(String text) {
        return List.of(text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip().split(" "));
    }

    private Result result(Map<String, String> fields, URI at) {
        String title = fields.get("title").strip(), hash = InfoHash.normal(fields.getOrDefault("infohash", "")), link = fields.getOrDefault("magnet", "");
        if (!link.startsWith("magnet:")) link = hash == null ? "" : InfoHash.magnet(hash, title);
        if (link.isEmpty()) {
            for (String name : new String[] {"download", "details"}) {
                String address = fields.getOrDefault(name, "");
                // A details page is only of use when the definition says how to find the torrent on it.
                if (address.isEmpty() || !link.isEmpty() || name.equals("details") && site.download().isEmpty()) continue;
                URI to = address.startsWith("magnet:") ? null : resolveOrNull(at, address);
                link = to == null ? address.startsWith("magnet:") ? address : "" : to.toString();
            }
        }
        if (title.isEmpty() || link.isEmpty()) return null;
        String rawCat = fields.getOrDefault("category", "").strip();
        String mappedCat = site.categories().getOrDefault(rawCat, "");
        List<String> categories = new ArrayList<>();
        if (!mappedCat.isEmpty()) categories.add(mappedCat);
        if (!rawCat.isEmpty() && !rawCat.equals(mappedCat)) categories.add(rawCat);
        String catDesc = fields.getOrDefault("categorydesc", "").strip();
        if (!catDesc.isEmpty()) categories.add(catDesc);
        String collection = fields.getOrDefault("collection", "").strip();
        if (!collection.isEmpty()) {
            for (String part : collection.split(",")) {
                String clean = part.strip();
                if (!clean.isEmpty()) categories.add(clean);
            }
        }
        String image = "";
        for (String imgField : new String[] {"poster", "image", "thumbnail"}) {
            String rawImg = fields.getOrDefault(imgField, "").strip();
            if (rawImg.isEmpty() || rawImg.startsWith("data:")) continue;
            URI resolved = resolveOrNull(at, rawImg);
            if (resolved != null) {
                image = resolved.toString();
                break;
            }
        }
        String page = "";
        String rawDetails = fields.getOrDefault("details", "").strip();
        if (!rawDetails.isEmpty() && !rawDetails.startsWith("magnet:")) {
            URI resolvedPage = resolveOrNull(at, rawDetails);
            if (resolvedPage != null && ("http".equalsIgnoreCase(resolvedPage.getScheme()) || "https".equalsIgnoreCase(resolvedPage.getScheme()))) {
                page = resolvedPage.toString();
            }
        }
        Matcher year = YEAR.matcher(fields.getOrDefault("year", "") + " " + fields.getOrDefault("date", ""));
        int parsedYear = year.find() ? Integer.parseInt(year.group()) : 0;
        Classifier.Classification c = Classifier.classify(new Classifier.Hints(title, List.of(), categories, link, site.id(), parsedYear));
        return new Result(title, size(fields.getOrDefault("size", "")), (int) number(fields.getOrDefault("seeders", "")),
                (int) number(fields.getOrDefault("leechers", "")), site.name(), link,
                c.type(), c.label(), c.sub(), c.year(), number(fields.getOrDefault("grabs", "")), fields.getOrDefault("license", ""), image, page);
    }

    // ---- Reading fields ----

    /** The value a rule describes in a page or a JSON row, or null when it is not there. */
    private String field(Map<String, Object> rule, Element row, Object json, Map<String, Object> values) throws IOException {
        String value = null, selector = Template.fill(Definition.text(rule.get("selector")), values);
        if (rule.containsKey("text")) {
            value = Template.fill(Definition.text(rule.get("text")), values);
        } else if (row != null) {
            Element element = selector.isEmpty() ? row : select(row, selector);
            if (element == null) return null;
            if (rule.containsKey("remove")) {
                element = element.clone();
                for (Element gone : element.select(selector(Definition.text(rule.get("remove"))))) if (gone != element) gone.remove();
            }
            if (rule.containsKey("case")) value = pick(rule, element, null, values);
            else if (rule.containsKey("attribute")) value = element.hasAttr(Definition.text(rule.get("attribute"))) ? element.attr(Definition.text(rule.get("attribute"))) : null;
            else value = element.text();
        } else if (json != null) {
            Object found = selector.isEmpty() ? null : lookUp(json, selector);
            if (rule.containsKey("case")) value = pick(rule, null, found, values);
            else if (found instanceof List<?> many) value = String.join(",", many.stream().map(SiteProvider::plain).toList());
            else if (found != null) value = plain(found);
        }
        return value == null ? null : Filters.apply(rule.get("filters"), value.strip(), values, charset);
    }

    private String pick(Map<String, Object> rule, Element element, Object json, Map<String, Object> values) {
        for (var each : Definition.map(rule.get("case")).entrySet()) {
            boolean fits = each.getKey().equals("*") || (element != null ? element.is(selector(each.getKey())) || select(element, each.getKey()) != null : json != null && plain(json).equalsIgnoreCase(each.getKey()));
            if (fits) return Template.fill(Definition.text(each.getValue()), values);
        }
        return null;
    }

    /** Follows a path such as {@code data.items[0].name}. {@code ..} is the row's parent and {@code $} the row itself. */
    static Object lookUp(Object from, String path) {
        Object at = from;
        if (path.startsWith("..")) {
            at = Definition.map(at).get("..");
            path = path.substring(2);
        }
        for (String part : path.replaceAll("\\[(\\d+)]", ".$1").split("\\.")) {
            if (part.isEmpty() || part.equals("$")) continue;
            if (at instanceof Map<?, ?> m) at = m.get(part);
            else if (at instanceof List<?> l && part.matches("\\d{1,6}")) at = Integer.parseInt(part) < l.size() ? l.get(Integer.parseInt(part)) : null;
            else return null;
        }
        return at;
    }

    /** JSON numbers are read as doubles; whole ones lose the ".0". */
    private static String plain(Object value) {
        return value instanceof Double d && d == Math.rint(d) && Math.abs(d) < 1e15 ? String.valueOf(d.longValue()) : value == null ? "" : value.toString();
    }

    private Charset pageCharset(Browser.Page page) {
        if (!site.charset().equalsIgnoreCase("UTF-8")) return charset;
        Charset declared = page.charset();
        return declared != null ? declared : charset;
    }

    private Document html(Browser.Page page) { return page.body() == null ? new Document("") : Jsoup.parse(page.text(pageCharset(page)), page.at().toString()); }

    private static Element select(Element from, String selector) { return selector.isEmpty() ? null : from.selectFirst(selector(selector)); }

    private static String selector(String text) { return QUOTED_CONTAINS.matcher(text).replaceAll(":contains($2)"); }

    static long size(String text) {
        Matcher m = SIZE.matcher(text.strip());
        if (!m.find()) return -1;
        String digits = m.group(1);
        digits = digits.matches("\\d{1,3}(,\\d{3})+(\\.\\d+)?") ? digits.replace(",", "") : digits.replace(',', '.');
        try {
            return Math.round(Double.parseDouble(digits) * Math.pow(1024, " KMGTP".indexOf(m.group(2).isEmpty() ? ' ' : Character.toUpperCase(m.group(2).charAt(0)))));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static long number(String text) {
        String digits = text.replaceAll("[^\\d]", "");
        return digits.isEmpty() || digits.length() > 15 ? -1 : Long.parseLong(digits);
    }

    // ---- Addresses ----

    private Map<String, String> inputs(Object inputs, Map<String, Object> values) {
        Map<String, String> filled = new LinkedHashMap<>();
        Definition.map(inputs).forEach((k, v) -> filled.put(k, Template.fill(Definition.text(v), values)));
        return filled;
    }

    private Map<String, String> headers(Map<String, Object> block, Map<String, Object> values) {
        Map<String, String> headers = new HashMap<>();
        Definition.map(block.get("headers")).forEach((k, v) -> headers.put(k, Template.fill(Definition.text(Definition.list(v).getFirst()), values)));
        return headers;
    }

    private String encoded(Map<String, String> fields) {
        return String.join("&", fields.entrySet().stream().map(e -> URLEncoder.encode(e.getKey(), charset) + "=" + URLEncoder.encode(e.getValue(), charset)).toList());
    }

    private static URI withQuery(URI address, String query) {
        return query.isEmpty() ? address : URI.create(address + (address.getRawQuery() == null ? "?" : "&") + query);
    }

    private static URI resolve(URI from, String path) throws IOException {
        URI to = resolveOrNull(from, path);
        if (to == null) throw new IOException("its file points to an address that makes no sense");
        return to;
    }

    private static URI resolveOrNull(URI from, String path) {
        try {
            URI to = path.isEmpty() ? from : from.resolve(path.strip().replace(" ", "%20").replace("[", "%5B").replace("]", "%5D").replace("|", "%7C").replace("\"", "%22"));
            return to.getHost() != null && ("https".equals(to.getScheme()) || "http".equals(to.getScheme())) ? to : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ---- Fetching the torrent ----

    @Override
    public Web.Reply fetch(Result result) throws IOException, InterruptedException {
        if (result.link().startsWith("magnet:")) return new Web.Reply(null, result.link());
        ensureSignedIn();
        URI address = resolve(activeLink, result.link());
        Map<String, Object> download = site.download(), values = values();
        Map<String, String> headers = headers(download, values);
        List<?> selectors = Definition.list(download.get("selectors"));
        if (selectors.isEmpty() && download.containsKey("selector")) selectors = List.of(download);
        if (selectors.isEmpty() && !download.containsKey("infohash")) return torrent(browser.send(address, null, headers));

        Browser.Page page = browser.send(address, null, headers);
        if (Browser.isChallenge(page)) throw new SignInNeeded(CHALLENGE_MSG);
        if (page.magnet() != null || isTorrent(page.body())) return torrent(page);
        Document document = html(page);
        Map<String, Object> hashRule = Definition.map(download.get("infohash"));
        if (!hashRule.isEmpty()) {
            String hash = InfoHash.normal(Definition.text(field(Definition.map(hashRule.get("hash")), document, null, values)));
            if (hash != null) return new Web.Reply(null, InfoHash.magnet(hash, result.title()));
        }
        IOException last = new IOException("its page has no torrent on it");
        for (Object each : selectors) {
            Map<String, Object> rule = new HashMap<>(Definition.map(each));
            rule.putIfAbsent("attribute", "href");
            String link = Definition.text(field(rule, document, null, values));
            if (link.isEmpty()) continue;
            if (link.startsWith("magnet:")) return new Web.Reply(null, link);
            try {
                return torrent(browser.send(resolve(page.at(), link), null, headers));
            } catch (IOException e) {
                last = e;
            }
        }
        throw last;
    }

    private static Web.Reply torrent(Browser.Page page) throws IOException {
        if (Browser.isChallenge(page)) throw new SignInNeeded(CHALLENGE_MSG);
        if (page.magnet() != null) return new Web.Reply(null, page.magnet());
        if (page.status() != 200) throw new IOException("it answered with error " + page.status());
        if (!isTorrent(page.body())) throw new IOException("it sent something other than a torrent");
        return new Web.Reply(page.body(), null);
    }

    @Override
    public Thumbs.Raw fetchImage(URI imageUri) throws IOException, InterruptedException {
        if (imageUri == null || imageUri.getHost() == null || !isSameSite(imageUri.getHost())) return null;
        if (!site.login().isEmpty() && !signedIn) return null;
        Map<String, String> headers = new HashMap<>(headers(site.search(), values()));
        headers.put("Referer", activeLink.toString());
        headers.put("Accept", "image/avif,image/webp,image/png,image/jpeg,image/gif;q=0.9,*/*;q=0.1");
        Browser.Page page = browser.send(imageUri, null, headers);
        if (page.status() != 200 || Browser.isChallenge(page) || page.body() == null) return null;
        return new Thumbs.Raw(page.body(), page.header("content-type"), page.at());
    }

    @Override
    public String fetchPage(URI pageUri) throws IOException, InterruptedException {
        if (pageUri == null || pageUri.getHost() == null || !isSameSite(pageUri.getHost())) return null;
        if (!site.login().isEmpty()) ensureSignedIn();
        Map<String, String> headers = new HashMap<>(headers(site.search(), values()));
        headers.put("Referer", activeLink.toString());
        Browser.Page page = browser.read(pageUri, headers);
        if (Browser.isChallenge(page)) throw new SignInNeeded(CHALLENGE_MSG);
        if (page.status() != 200 || page.body() == null) throw new IOException("it answered with error " + page.status());
        return page.text(pageCharset(page));
    }

    private boolean isSameSite(String host) {
        String target = host.toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
        if (activeLink.getHost() != null && activeLink.getHost().toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "").equals(target)) return true;
        return site.links().stream().map(URI::getHost).filter(h -> h != null)
                .anyMatch(h -> h.toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "").equals(target));
    }

    /** Torrent files are one bencoded dictionary. */
    private static boolean isTorrent(byte[] body) { return body != null && body.length > 2 && body[0] == 'd' && body[1] >= '0' && body[1] <= '9'; }
}
