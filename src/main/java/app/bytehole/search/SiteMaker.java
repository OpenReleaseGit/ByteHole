package app.bytehole.search;

import app.bytehole.net.Search.Result;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.snakeyaml.engine.v2.api.Dump;
import org.snakeyaml.engine.v2.api.DumpSettings;
import org.snakeyaml.engine.v2.common.FlowStyle;

/**
 * Writes a site file from nothing but the site's address: finds its search, looks for the part of the answer that
 * repeats around each torrent, and keeps the result only when a real search and a real torrent come out of it.
 */
final class SiteMaker {
    /** {@code word} is what the last test looked for. A {@code list} has no search of its own, so its whole page is read each time. */
    record Made(String yaml, String name, int found, String word, boolean list) {}

    /** How to get in: a name and password, or the cookie (and optional User-Agent) of a browser that is signed in. Blank parts are not used. */
    record Account(String username, String password, String cookie, String userAgent) {
        static final Account NONE = new Account("", "", "", "");
        Account(String username, String password, String cookie) { this(username, password, cookie, ""); }
        boolean isNone() { return username.isBlank() && password.isEmpty() && cookie.isBlank(); }
    }

    /** The site shows nothing without an account. */
    static final class AccountNeeded extends IOException {
        AccountNeeded(String message) { super(message); }
    }

    /** The site requires a browser check (Cloudflare or similar). */
    static final class BrowsersOnly extends IOException {
        BrowsersOnly(String message) { super(message); }
    }

    /** One way of asking the site. The address and inputs hold {@link #WORDS} where the search goes. */
    private record Ask(String address, boolean post, Map<String, String> inputs) {}

    /** Where the results are on a page and how to read them. */
    private record Shape(Map<String, Object> rows, Map<String, Object> fields, Map<String, Object> download, List<String> titles) {}

    private static final String WORDS = "{{ .Keywords }}", NONSENSE = "zqxvkwyj";
    private static final int MAX_REQUESTS = 30;
    private static final Duration LONGEST = Duration.ofSeconds(120);
    private static final double MOST = 0.75; // of the rows a rule has to fit
    private static final String MAGNET = "a[href^=\"magnet:\"]";
    private static final List<String> TORRENTS = List.of(MAGNET, "a[href$=\".torrent\"]", "a[href*=\".torrent\"]", "a[href*=\"download\"]", "a[href*=\"dl.php\"]");
    private static final Pattern QUERY_NAME = Pattern.compile("q|s|query|search|keywords?|nm|term|terms|text|find|(search|q|s)[_-]?(query|text|term|str|string|word|words|for)|.*(search|keyword).*", Pattern.CASE_INSENSITIVE);
    private static final Pattern BROWSE = Pattern.compile("\\b(search|browse|tracker|torrents?|downloads?|releases|files)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DULL = Pattern.compile("(?i)\\W*(direct |get |the )*(download|magnet|torrent|link|get)?( file| link| torrent)?s?\\W*");
    private static final String SIZE = "(?i)(\\d[\\d.,]*\\s*(?:[KMGT]i?B|bytes))\\b", NUMBER = "\\d[\\d,. ]*";
    private static final String SIZE_CELL = "(?i)\\d[\\d.,]*\\s*(?:[KMGT]i?B|bytes)(?:\\s*[↓⬇▼]+)?";
    private static final String SEEDS = "(?i)\\bseed(?:er)?s?\\b\\W{0,3}(\\d[\\d,]*)", LEECHES = "(?i)\\bleech(?:er)?s?\\b\\W{0,3}(\\d[\\d,]*)";

    private static final String SIGN_IN_FORM = "form:has(input[type=password])", COOKIE_HINT = ". Use Sign in with browser, or sign in with your browser and paste its cookie and User-Agent here";
    /** Only pages for people who are signed in offer to sign them out or show their logged-in handle. */
    private static final String SIGN_OUT = "a[href~=(?i)(^|[^a-z])(log|sign)[-_]?(out|off)], form[action~=(?i)(^|[^a-z])(log|sign)[-_]?(out|off)], "
            + "a:matchesOwn((?i)^\\s*((log|sign)\\s?(out|off)|выход)\\s*$), button:matchesOwn((?i)^\\s*((log|sign)\\s?(out|off)|выход)\\s*$), "
            + "#logged-in-username, form[action*=\"login.php\"]:has(input[name=logout])";
    private static final String NO_PASSWORD = "body:not(:has(input[type=password]))";
    private static final Pattern SIGN_IN = Pattern.compile("\\b(log|sign)[-_ ]?(in|on)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PUZZLE = Pattern.compile("captcha|turnstile", Pattern.CASE_INSENSITIVE);
    private static final Pattern NON_POSTER_IMG = Pattern.compile("(?i)(?:icon|badge|sprite|logo|avatar|star|flag|arrow|bullet|smiley|emoji|verified|vip|freeleech|spacer|pixel|blank|loading)");
    private static final List<String> IMG_ATTRS = List.of("data-src", "data-original", "data-lazy-src", "src");

    private final Vault vault;
    private final Account account;
    private final Limits limits;
    private final WebBridge bridge;
    private final Browser browser;
    private final long deadline = System.nanoTime() + LONGEST.toNanos();
    private int requests;
    private URI root;
    private Charset charset = StandardCharsets.UTF_8;
    private String name, lastProblem;
    private boolean searchAskedSignIn;
    /** The "login" part of the file, and what was saved for the site before. */
    private Map<String, Object> login = Map.of();
    private Map<String, String> before;

    SiteMaker(Vault vault, Limits limits, Account account) {
        this(vault, limits, account, WebBridge.fromEnvironment());
    }

    SiteMaker(Vault vault, Limits limits, Account account, WebBridge bridge) {
        this.vault = vault;
        this.account = account;
        this.limits = limits;
        this.bridge = bridge == null ? WebBridge.NONE : bridge;
        browser = new Browser(limits, 0, this.bridge);
        if (!account.userAgent().isBlank()) browser.userAgent(account.userAgent());
    }

    /** Every exception's message completes "That site could not be added: ". */
    Made make(String address) throws IOException, InterruptedException {
        URI start = address(address);
        boolean gatedByChallenge = false;
        Document home;
        try {
            home = open(start, null);
        } catch (BrowsersOnly e) {
            if (account.cookie().isBlank()) throw e;
            gatedByChallenge = true;
            String cookie = cleanCookie(account.cookie());
            browser.addCookies(start.resolve("/"), cookie);
            browser.forgetPages();
            home = open(start, null);
        } catch (java.net.ConnectException | java.net.http.HttpTimeoutException | javax.net.ssl.SSLException e) {
            if (address.contains("://")) throw e;
            if (!account.isNone()) throw new IOException("it has no protected connection, so your sign-in could be read on the way. To use it anyway, start the address with http://");
            home = open(start = URI.create(start.toString().replaceFirst("https", "http")), null);
        }
        URI at = URI.create(home.location());
        if (!at.getHost().equals(start.getHost())) start = at;
        root = at.resolve("/");
        charset = home.charset();
        name = name(home);
        if (!account.isNone()) home = signIn(home, gatedByChallenge);

        Set<Ask> asks = new LinkedHashSet<>();
        Set<String> words = new LinkedHashSet<>();
        pasted(start, asks, words, charset);
        List<Document> pages = new ArrayList<>(List.of(home));
        openSearch(home, asks);
        forms(home, asks);
        if (asks.isEmpty()) {
            for (String next : browsePages(home)) {
                try {
                    Document page = open(URI.create(next), null);
                    pages.add(page);
                    forms(page, asks);
                } catch (IOException e) {
                    lastProblem = Providers.reason(e);
                }
            }
        }
        boolean guessed = asks.isEmpty();
        if (guessed) for (String guess : List.of("?s=", "search?q=")) asks.add(new Ask(root + guess + WORDS, false, Map.of()));

        // Something the site is known to have is the best thing to look for.
        for (Document page : pages) {
            Shape shape = direct(page);
            if (shape != null) shape.titles().stream().limit(3).map(SiteMaker::keyWord).filter(Objects::nonNull).forEach(words::add);
        }
        words.addAll(List.of("linux", "ubuntu", "open"));

        for (Ask ask : asks) {
            for (String word : words) {
                if (spent()) break;
                try {
                    Made made = attempt(ask, word);
                    if (made != null) return made;
                } catch (IOException e) {
                    lastProblem = Providers.reason(e);
                    break; // this way of asking is no good, whatever the word
                }
            }
        }
        for (Document page : pages) {
            Shape shape = direct(page);
            String word = shape == null ? null : shape.titles().stream().map(SiteMaker::keyWord).filter(Objects::nonNull).findFirst().orElse(null);
            if (word == null) continue;
            try {
                Made made = prove(new Ask(page.location(), false, Map.of()), shape, word, true);
                if (made != null) return made;
            } catch (IOException e) {
                lastProblem = Providers.reason(e);
            }
        }
        if (searchAskedSignIn) {
            if (!account.cookie().isBlank()) {
                throw new AccountNeeded(Browser.cookieRejectionReason(account.cookie(), root.getHost(), true));
            }
            if (login.isEmpty()) {
                throw new AccountNeeded("its search needs an account. Fill in yours below and try again");
            }
        }
        if (login.isEmpty() && pages.stream().anyMatch(p -> p.selectFirst("input[type=password]") != null || p.select("a[href]").stream().anyMatch(l -> SIGN_IN.matcher(l.text()).find()))) {
            throw new AccountNeeded("it seems to need an account. Fill in yours below and try again");
        }
        if (!guessed) throw new IOException("it has a search, but ByteHole found no torrents it could use in the results" + (lastProblem == null ? "" : " (" + lastProblem + ")"));
        throw new IOException("ByteHole found no search box or list of torrents on that page. If the site has a search, search for something there and paste the address of the results");
    }

    /** Puts back what was saved for the site, for when it is not added after all. */
    void undo() { if (before != null) vault.put(id(root), before); }

    private boolean spent() { return requests >= MAX_REQUESTS || System.nanoTime() > deadline; }

    static URI address(String given) throws IOException {
        String text = given.strip().replace(" ", "%20");
        if (!text.contains("://")) text = "https://" + text;
        try {
            URI uri = URI.create(text);
            if (uri.getHost() != null && List.of("http", "https").contains(uri.getScheme().toLowerCase(Locale.ROOT)) && uri.getUserInfo() == null) {
                return URI.create(uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority() + (uri.getRawPath().isEmpty() ? "/" : uri.getRawPath()) + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()));
            }
        } catch (IllegalArgumentException e) {
            // Said below.
        }
        throw new IOException("that is not a web address. It should look like example.org");
    }

    private Document open(URI address, String form) throws IOException, InterruptedException {
        if (spent()) throw new IOException("it is taking too long to work out");
        requests++;
        Browser.Page page = form == null ? browser.read(address, Map.of()) : browser.send(address, form, Map.of());
        if (Browser.isChallenge(page)) throw new BrowsersOnly("it checks that visitors use a web browser (Cloudflare)" + COOKIE_HINT);
        if (page.body() == null) return new Document(page.at().toString());
        Charset declared = page.charset();
        Document document = Jsoup.parse(new ByteArrayInputStream(page.body()), declared == null ? null : declared.name(), page.at().toString());
        if (browsersOnly(document)) throw new BrowsersOnly("it checks that visitors use a web browser (Cloudflare)" + COOKIE_HINT);
        if (page.status() == 401 || page.status() == 403) throw new IOException("it turned ByteHole away with error " + page.status());
        if (page.status() != 200) throw new IOException("it answered with error " + page.status());
        return document;
    }

    private static boolean browsersOnly(Document page) {
        String text = page.text().toLowerCase(Locale.ROOT);
        return page.title().toLowerCase(Locale.ROOT).contains("just a moment") || text.length() < 2000 && text.contains("enable javascript and cookies to continue");
    }

    private static BrowsersOnly signInWithBrowser() {
        return new BrowsersOnly("its sign-in requires a browser check (Cloudflare), so your password was not checked" + COOKIE_HINT);
    }

    private static String name(Document home) {
        String host = URI.create(home.location()).getHost().replaceFirst("^www\\.", ""), label = host.split("\\.")[0].replaceAll("[^a-z0-9]", "");
        Element said = home.selectFirst("meta[property=og:site_name]");
        List<String> names = new ArrayList<>(said == null ? List.of() : List.of(said.attr("content")));
        // Of a title such as "Free films | Example", the part that is like the address is the name.
        for (String part : home.title().split("\\s[|–—:·-]\\s|\\s*[|»]\\s*")) if (label.length() > 2 && part.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "").contains(label)) names.add(part);
        return names.stream().map(String::strip).filter(n -> n.length() > 1 && n.length() <= 40).findFirst().orElse(host);
    }

    // ---- Signing in ----

    private static String cleanCookie(String raw) throws IOException {
        String cookie = raw.strip().replaceFirst("(?i)^cookie:\\s*", "").replaceAll("[\\r\\n]+", " ");
        if (!cookie.contains("=")) throw new IOException("that is not a cookie. It should look like name=value; name=value");
        return cookie;
    }

    /** Signs in, works out how to do so again, and returns the first page as members see it. */
    private Document signIn(Document home, boolean gatedByChallenge) throws IOException, InterruptedException {
        Map<String, Object> steps = new LinkedHashMap<>();
        Map<String, String> filled = new LinkedHashMap<>(Map.of("host:", root.getHost()));
        Document answer = null;
        URI page = null;
        if (!account.cookie().isBlank()) {
            String cookie = cleanCookie(account.cookie());
            steps.put("method", "cookie");
            filled.put("cookie", cookie);
            if (!account.userAgent().isBlank()) filled.put("user_agent", account.userAgent().strip());
            browser.addCookies(root, cookie);
        } else {
            if (account.username().isBlank() || account.password().isEmpty()) throw new IOException("it needs both the user name and the password");
            Document with = signInPage(home);
            page = URI.create(with.location());
            answer = submit(with, steps);
            filled.put("username", account.username().strip());
            filled.put("password", account.password());
            if (!account.userAgent().isBlank()) filled.put("user_agent", account.userAgent().strip());
        }
        if (!filled.containsKey("user_agent") && !browser.userAgent().equals(Browser.DEFAULT_USER_AGENT)) {
            filled.put("ua:", browser.userAgent());
        }
        Document inside;
        if (gatedByChallenge) {
            inside = home;
        } else {
            browser.forgetPages();
            inside = open(URI.create(home.location()), null);
        }
        // A link that visitors see too proves nothing (unless visitors were blocked by a browser challenge).
        boolean offersOut = (gatedByChallenge || home.selectFirst(SIGN_OUT) == null) && inside.selectFirst(SIGN_OUT) != null;
        boolean in = offersOut || home.selectFirst(SIGN_IN_FORM) != null && inside.selectFirst(SIGN_IN_FORM) == null;
        if (!in && page != null && home.selectFirst(SIGN_IN_FORM) == null) in = open(page, null).selectFirst(SIGN_IN_FORM) == null;
        if (!in && account.cookie().isBlank()) {
            Element said = answer.select("[class*=error], [id*=error], .alert, .warning, .message, [role=alert]").stream().filter(e -> !e.text().isBlank() && e.text().length() < 200).findFirst().orElse(null);
            throw new IOException("it did not accept the user name and password" + (said == null ? "" : ", saying: " + said.text().replaceFirst("\\.$", "")));
        }
        // With a cookie there may be nothing to tell by, so then the search decides — except when
        // the cookies clearly came from another site or a sign-in form is still shown.
        if (!in && !account.cookie().isBlank()) {
            String foreign = Browser.wrongDomainCookieSource(account.cookie(), root.getHost());
            if (foreign != null) throw new AccountNeeded(Browser.cookieRejectionReason(account.cookie(), root.getHost(), false));
        }
        if (!in && inside.selectFirst(SIGN_IN_FORM) != null) {
            throw new AccountNeeded(Browser.cookieRejectionReason(account.cookie(), root.getHost(), false));
        }
        steps.put("test", test(home, offersOut ? SIGN_OUT : NO_PASSWORD));
        login = steps;
        before = vault.get(id(root));
        vault.put(id(root), filled);
        return inside;
    }

    private Map<String, Object> test(Document page, String selector) { return Map.of("path", relative(page.location()), "selector", selector); }

    private String relative(String address) { return address.startsWith(root.toString()) ? address.substring(root.toString().length()) : address; }

    private Document signInPage(Document home) throws InterruptedException, IOException {
        if (signInForm(home) != null) return home;
        Set<String> pages = new LinkedHashSet<>();
        for (Element a : home.select("a[href]")) if (ours(a.absUrl("href")) && (SIGN_IN.matcher(a.text()).find() || SIGN_IN.matcher(a.attr("href")).find())) pages.add(a.absUrl("href").split("#")[0]);
        List<String> likely = new ArrayList<>(pages.stream().limit(3).toList());
        for (String guess : List.of("login.php", "login", "user/login", "ucp.php?mode=login")) likely.add(root + guess);
        for (String next : likely) {
            try {
                Document page = open(URI.create(next), null);
                if (signInForm(page) != null) return page;
            } catch (BrowsersOnly e) {
                throw signInWithBrowser();
            } catch (IOException | IllegalArgumentException e) {
                if (spent()) break;
            }
        }
        throw new IOException("ByteHole found no place to sign in" + COOKIE_HINT);
    }

    /** Forms with two passwords are for joining or for changing one. */
    private static Element signInForm(Document page) {
        return page.select(SIGN_IN_FORM).stream().filter(f -> f.select("input[type=password]").size() == 1).findFirst().orElse(null);
    }

    /** Fills in the form as a person would and notes how in {@code steps}. */
    private Document submit(Document page, Map<String, Object> steps) throws IOException, InterruptedException {
        Element form = signInForm(page), password = form.selectFirst("input[type=password]");
        if (PUZZLE.matcher(form.html()).find()) throw new IOException("its sign-in has a puzzle for people to solve" + COOKIE_HINT);
        Element user = null;
        List<Element> asked = form.select("input[name]").stream().filter(i -> List.of("", "text", "email").contains(i.attr("type").toLowerCase(Locale.ROOT))).toList();
        for (Element input : asked) if (user == null || input.attr("name").matches("(?i).*(user|login|name|mail).*") && !user.attr("name").matches("(?i).*(user|login|name|mail).*")) user = input;
        String action = form.attr("action").isBlank() ? page.location() : form.absUrl("action");
        if (user == null || password.attr("name").isEmpty() || !form.attr("method").equalsIgnoreCase("post")) throw new IOException("its sign-in only works in a web browser" + COOKIE_HINT);
        if (!ours(action) || root.getScheme().equals("https") && !action.startsWith("https:")) throw new IOException("its sign-in sends your password somewhere else, so ByteHole stopped");

        Map<String, String> sent = new LinkedHashMap<>(), inputs = new LinkedHashMap<>();
        for (Element input : form.select("input[type=hidden][name]")) sent.put(input.attr("name"), input.val());
        for (Element input : form.select("input[type=checkbox][name]")) {
            if (input.attr("name").matches("(?i).*(remember|keep|stay|auto).*")) inputs.put(input.attr("name"), input.hasAttr("value") ? input.val() : "on");
        }
        // Some sites look for the button that was pressed.
        Element button = form.selectFirst("input[type=submit][name], button[name]:not([type=button])");
        if (button != null && !button.val().contains("{{")) inputs.put(button.attr("name"), button.val());
        sent.putAll(inputs);
        sent.put(user.attr("name"), account.username().strip());
        sent.put(password.attr("name"), account.password());
        inputs.put(user.attr("name"), "{{ .Config.username }}");
        inputs.put(password.attr("name"), "{{ .Config.password }}");

        steps.put("method", "form");
        steps.put("path", relative(page.location()));
        List<String> selectors = new ArrayList<>(List.of(SIGN_IN_FORM));
        if (form.id().matches("[A-Za-z][\\w-]*")) selectors.add("form#" + form.id());
        if (!form.attr("action").contains("\"")) selectors.add("form[action=\"" + form.attr("action") + "\"]:has(input[type=password])");
        steps.put("form", selectors.stream().filter(s -> page.selectFirst(s) == form).findFirst().orElseThrow(() -> new IOException("its sign-in form can't be told from its other forms" + COOKIE_HINT)));
        steps.put("inputs", inputs);
        List<String> pairs = new ArrayList<>();
        sent.forEach((k, v) -> pairs.add(URLEncoder.encode(k, page.charset()) + "=" + URLEncoder.encode(v, page.charset())));
        requests++;
        Browser.Page answer = browser.send(URI.create(action), String.join("&", pairs), Map.of("Referer", page.location()));
        if (Browser.isChallenge(answer)) throw signInWithBrowser();
        Charset declared = answer.charset();
        Document said = answer.body() == null ? new Document("") : Jsoup.parse(new ByteArrayInputStream(answer.body()), declared == null ? null : declared.name(), answer.at().toString());
        if (browsersOnly(said)) throw signInWithBrowser();
        return said;
    }

    // ---- Finding the search ----

    /** An address copied from a results page shows where the words go. */
    private static void pasted(URI start, Set<Ask> asks, Set<String> words, Charset charset) {
        if (start.getRawQuery() != null) {
            Map<String, String> inputs = new LinkedHashMap<>();
            boolean known = false;
            for (String pair : start.getRawQuery().split("&")) {
                String[] parts = pair.split("=", 2);
                String key = decode(parts[0], charset), value = parts.length < 2 ? "" : decode(parts[1], charset);
                if (!known && !value.isBlank() && QUERY_NAME.matcher(key).matches()) {
                    known = true;
                    words.add(value.strip());
                    value = WORDS;
                } else if (value.contains("{{")) continue;
                inputs.put(key, value);
            }
            if (known) asks.add(new Ask(start.toString().split("\\?")[0], false, inputs));
        }
        Matcher path = Pattern.compile("^(.*/search/)([^/?]+)(.*)$").matcher(start.toString());
        if (path.matches()) {
            words.add(decode(path.group(2), charset));
            asks.add(new Ask(path.group(1) + WORDS + path.group(3), false, Map.of()));
        }
    }

    private static String decode(String text, Charset charset) {
        try {
            return URLDecoder.decode(text, charset);
        } catch (IllegalArgumentException e) {
            try {
                return URLDecoder.decode(text, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ignored) {
                return text;
            }
        }
    }

    /** Sites can publish how browsers should search them. */
    private void openSearch(Document home, Set<Ask> asks) throws InterruptedException {
        Element link = home.selectFirst("link[rel=search][type=application/opensearchdescription+xml][href]");
        if (link == null || !ours(link.absUrl("href"))) return;
        try {
            for (Element url : open(URI.create(link.absUrl("href")), null).select("url[template]")) {
                String template = url.attr("template");
                if (!url.attr("type").contains("html") || url.attr("method").equalsIgnoreCase("post") || !template.contains("{searchTerms}")) continue;
                template = template.replaceAll("[?&][^?&=]+=\\{[^}]*\\?}", "").replace("{searchTerms}", WORDS);
                if (ours(template.replace(WORDS, "x"))) asks.add(new Ask(template, false, Map.of()));
            }
        } catch (IOException | IllegalArgumentException e) {
            lastProblem = null; // the page's own form will do
        }
    }

    private void forms(Document page, Set<Ask> asks) {
        List<Ask> likely = new ArrayList<>(), others = new ArrayList<>();
        for (Element form : page.select("form")) {
            if (form.selectFirst("input[type=password]") != null) continue;
            Element box = null;
            for (Element input : form.select("input[name]")) {
                String type = input.attr("type").toLowerCase(Locale.ROOT);
                if (type.equals("search") || List.of("", "text").contains(type) && QUERY_NAME.matcher(input.attr("name")).matches()) { box = input; break; }
            }
            String action = form.hasAttr("action") && !form.attr("action").isBlank() ? form.absUrl("action") : page.location();
            if (box == null || !ours(action)) continue;
            Map<String, String> inputs = new LinkedHashMap<>();
            for (Element input : form.select("input[name], select[name]")) {
                String type = input.attr("type").toLowerCase(Locale.ROOT), value = input.val();
                if (input.tagName().equals("select")) {
                    Element option = input.selectFirst("option[selected]") != null ? input.selectFirst("option[selected]") : input.selectFirst("option");
                    value = option == null ? "" : option.hasAttr("value") ? option.attr("value") : option.text();
                } else if (List.of("submit", "button", "image", "reset", "file").contains(type) || List.of("checkbox", "radio").contains(type) && !input.hasAttr("checked")) continue;
                if (input == box) value = WORDS;
                else if (value.contains("{{") || value.isEmpty()) continue;
                inputs.put(input.attr("name"), value);
            }
            boolean post = form.attr("method").equalsIgnoreCase("post");
            Ask ask = new Ask(post ? action.split("#")[0] : action.split("[?#]")[0], post, inputs);
            (BROWSE.matcher(action + " " + form.className() + " " + form.id() + " " + form.attr("role")).find() ? likely : others).add(ask);
        }
        asks.addAll(likely);
        asks.addAll(others);
    }

    private List<String> browsePages(Document home) {
        Set<String> pages = new LinkedHashSet<>();
        for (Element a : home.select("a[href]")) {
            String to = a.absUrl("href").split("#")[0];
            if (ours(to) && !to.endsWith(".torrent") && !to.equals(home.location()) && (BROWSE.matcher(a.text()).find() || BROWSE.matcher(URI.create(to).getPath()).find())) pages.add(to);
        }
        return pages.stream().limit(3).toList();
    }

    private boolean ours(String address) {
        try {
            URI uri = URI.create(address);
            return uri.getHost() != null && uri.getScheme().startsWith("http") && bare(uri.getHost()).equals(bare(root.getHost()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean sameSite(Element link) {
        try {
            String to = URI.create(link.absUrl("href")).getHost();
            return to == null || bare(to).equals(bare(URI.create(link.baseUri()).getHost()));
        } catch (IllegalArgumentException e) {
            return true; // odd characters in the address say nothing about where it leads
        }
    }

    private static String bare(String host) { return host.toLowerCase(Locale.ROOT).replaceFirst("^www\\.", ""); }

    // ---- Trying it ----

    private Made attempt(Ask ask, String word) throws IOException, InterruptedException {
        Document page = answer(ask, word);
        // The pages with results have to pass the test for being signed in too.
        if (login.get("test") instanceof Map<?, ?> test && SIGN_OUT.equals(test.get("selector")) && page.selectFirst(SIGN_OUT) == null) {
            login = new LinkedHashMap<>(login);
            login.put("test", Map.of("path", String.valueOf(test.get("path")), "selector", NO_PASSWORD));
        }
        Shape shape = direct(page, word);
        if (shape == null) shape = throughDetails(page, word);
        if (shape == null || shape.titles().stream().noneMatch(t -> has(t, word))) {
            if (page.selectFirst(SIGN_IN_FORM) != null && page.selectFirst(SIGN_OUT) == null) {
                searchAskedSignIn = true;
            }
            return null;
        }
        // A page that shows the same things whatever it is asked for is not a search.
        String selector = Definition.text(shape.rows().get("selector"));
        List<String> without;
        try {
            without = answer(ask, NONSENSE).select(selector).eachText();
        } catch (IOException e) {
            without = List.of(); // some sites answer "nothing found" with an error
        }
        if (!without.isEmpty() && without.equals(page.select(selector).eachText())) return null;
        return prove(ask, shape, word, false);
    }

    private Document answer(Ask ask, String word) throws IOException, InterruptedException {
        String address = ask.address().replace(WORDS, URLEncoder.encode(word, charset).replace("+", "%20"));
        List<String> pairs = new ArrayList<>();
        ask.inputs().forEach((k, v) -> pairs.add(URLEncoder.encode(k, charset) + "=" + URLEncoder.encode(v.replace(WORDS, word), charset)));
        String form = String.join("&", pairs);
        try {
            return ask.post() ? open(URI.create(address), form) : open(URI.create(form.isEmpty() ? address : address + "?" + form), null);
        } catch (IllegalArgumentException e) {
            throw new IOException("its search has an address that makes no sense", e);
        }
    }

    /** Writes the file, then uses it as a search would. */
    private Made prove(Ask ask, Shape shape, String word, boolean list) throws IOException, InterruptedException {
        Map<String, Object> file = new LinkedHashMap<>(), path = new LinkedHashMap<>(), search = new LinkedHashMap<>();
        file.put("id", id(root));
        file.put("name", name);
        file.put("description", list ? "Added by you. Looks through the list at " + root.getHost() : "Added by you from " + root.getHost());
        file.put("type", login.isEmpty() ? "public" : "private");
        file.put("encoding", charset.name());
        file.put("links", List.of(root.toString()));
        if (!login.isEmpty()) file.put("login", login);
        path.put("path", relative(ask.address()));
        if (ask.post()) path.put("method", "post");
        search.put("paths", List.of(path));
        if (!ask.inputs().isEmpty()) search.put("inputs", ask.inputs());
        search.put("rows", shape.rows());
        search.put("fields", shape.fields());
        file.put("search", search);
        if (!shape.download().isEmpty()) file.put("download", shape.download());
        String yaml = new Dump(DumpSettings.builder().setDefaultFlowStyle(FlowStyle.BLOCK).setWidth(200).build()).dumpToString(file);

        SiteProvider site = new SiteProvider(Definition.read(yaml), vault, limits, bridge);
        List<Result> found = site.search(word);
        for (Result result : found.stream().limit(2).toList()) {
            try {
                site.fetch(result);
                return new Made(yaml, name, found.size(), word, list);
            } catch (IOException e) {
                lastProblem = Providers.reason(e);
            }
        }
        return null;
    }

    static String id(URI site) {
        String id = bare(site.getHost()).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        return id.length() > 60 ? id.substring(0, 60) : id;
    }

    // ---- Reading the results ----

    /** Results that link straight to their torrents. */
    private Shape direct(Document page) {
        return direct(page, null);
    }

    /** Results that link straight to their torrents, preferring rules whose titles match {@code word}. */
    private Shape direct(Document page, String word) {
        Shape fallback = null;
        for (String kind : TORRENTS) {
            Shape shape = shape(page, kind, false, charset);
            if (shape == null) continue;
            if (word == null || shape.titles().stream().anyMatch(t -> has(t, word))) return shape;
            if (fallback == null) fallback = shape;
        }
        return fallback;
    }

    /** Results that lead to a page of their own, with the torrent on it. */
    private Shape throughDetails(Document page, String word) throws InterruptedException {
        Set<String> kinds = new LinkedHashSet<>();
        List<Element> hits = page.select("a[href]").stream().filter(a -> a.text().length() > 4 && has(a.text(), word) && ours(a.absUrl("href")) && !a.attr("href").startsWith("#")).toList();
        for (Element a : hits) {
            String start = commonStart(a.attr("href"));
            if (start != null) kinds.add("a[href^=\"" + start + "\"]");
        }
        for (Element a : hits) {
            for (String c : classes(a)) kinds.add("a." + c);
            if (a.parent() != null && a.parent().tagName().matches("h[1-6]")) kinds.add(a.parent().tagName() + " > a");
        }
        for (String kind : kinds.stream().limit(4).toList()) {
            Shape shape = shape(page, kind, true, charset);
            Element first = shape == null ? null : page.select(kind).stream().filter(a -> has(a.text(), word) && ours(a.absUrl("href"))).findFirst().orElse(null);
            if (first == null) continue;
            try {
                Document details = open(URI.create(first.absUrl("href")), null);
                List<Object> selectors = new ArrayList<>();
                for (String torrent : TORRENTS) if (details.selectFirst(torrent) != null) selectors.add(Map.of("selector", torrent, "attribute", "href"));
                if (!selectors.isEmpty()) return new Shape(shape.rows(), shape.fields(), Map.of("selectors", selectors), shape.titles());
            } catch (IOException | IllegalArgumentException e) {
                lastProblem = null;
            }
        }
        return null;
    }

    /** What the addresses of one kind of page have in common: "/torrent/" of "/torrent/123/a-name". Null when that is too little to go by. */
    private static String commonStart(String href) {
        Matcher host = Pattern.compile("^(https?://[^/]+)?(.*)$").matcher(href);
        if (!host.matches() || host.group(2).contains("\"") || host.group(2).contains("\\")) return null;
        String path = host.group(2).replaceFirst("\\d.*$", "");
        int end = Math.max(path.lastIndexOf('/'), path.lastIndexOf('='));
        return end < 1 ? null : (host.group(1) == null ? "" : host.group(1)) + path.substring(0, end + 1);
    }

    /** {@code kind} selects the link each result has one of. */
    private static Shape shape(Document page, String kind, boolean details, Charset charset) {
        List<Element> rows = rows(page, kind);
        if (rows.isEmpty()) return null;
        String selector = selector(page, rows, kind);
        if (selector == null) return null;
        Map<String, Object> title = title(rows, kind, details, charset);
        if (title == null) return null;
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("title", title);
        boolean isLink = rows.getFirst().is(kind);
        Map<String, Object> link = new LinkedHashMap<>();
        if (!isLink) link.put("selector", kind);
        link.put("attribute", "href");
        fields.put(details ? "details" : kind.equals(MAGNET) ? "magnet" : "download", link);
        fields.putAll(figures(rows));
        Map<String, Object> where = new LinkedHashMap<>();
        where.put("selector", selector);
        where.put("filters", List.of(Map.of("name", "andmatch")));
        return new Shape(where, fields, Map.of(), rows.stream().map(r -> read(title, r, charset)).toList());
    }

    /** The largest element around each link that holds no other result. */
    private static List<Element> rows(Document page, String kind) {
        List<Element> links = page.select(kind);
        if (links.isEmpty() || links.size() > 1000) return List.of();
        Set<Element> rows = new LinkedHashSet<>();
        if (different(links) == 1) {
            Element row = links.getFirst().closest("tr, li, article");
            return row == null ? List.of() : List.of(row);
        }
        for (Element link : links) {
            Element row = link;
            while (row.parent() != null && !row.parent().tagName().equals("body") && different(row.parent().select(kind)) == 1) row = row.parent();
            rows.add(row);
        }
        Map<String, List<Element>> byTag = new LinkedHashMap<>();
        for (Element row : rows) byTag.computeIfAbsent(row.tagName(), t -> new ArrayList<>()).add(row);
        List<Element> most = byTag.values().stream().max(java.util.Comparator.comparingInt(List::size)).orElseThrow();
        return most.size() < rows.size() * MOST ? List.of() : most;
    }

    private static long different(Collection<Element> links) { return links.stream().map(a -> a.attr("href").split("#")[0]).distinct().count(); }

    /** The simplest selector that finds these rows and nothing else. */
    private static String selector(Document page, List<Element> rows, String kind) {
        Element first = rows.getFirst(), parent = first.parent();
        String tag = first.tagName(), has = ":has(" + kind + ")";
        List<String> tries = new ArrayList<>();
        if (first.is(kind)) {
            tries.add(kind);
        } else {
            tries.add(tag + has);
            for (String c : classes(first)) tries.add(tag + "." + c + has);
            if (parent != null) {
                if (parent.id().matches("[A-Za-z][\\w-]*")) tries.add("#" + parent.id() + " > " + tag + has);
                for (String c : classes(parent)) tries.add(parent.tagName() + "." + c + " > " + tag + has);
                tries.add(parent.tagName() + " > " + tag + has);
            }
            tries.add(tag + has + ":not(:has(" + tag + has + "))");
        }
        Set<Element> wanted = new HashSet<>(rows);
        return tries.stream().filter(s -> new HashSet<>(page.select(s)).equals(wanted)).findFirst().orElse(null);
    }

    private static List<String> classes(Element e) { return e.classNames().stream().filter(c -> c.matches("[A-Za-z_][\\w-]*")).toList(); }

    private static Map<String, Object> title(List<Element> rows, String kind, boolean details, Charset charset) {
        // Usually the longest link that is not the torrent itself.
        Map<Element, Element> best = new LinkedHashMap<>();
        for (Element row : rows) {
            Element longest = null;
            for (Element a : row.select("a[href]")) {
                boolean torrent = a.attr("href").startsWith("magnet:") || a.attr("href").contains(".torrent") || !details && a.is(kind);
                if (torrent || !sameSite(a) || a.text().length() < 3 || DULL.matcher(a.text()).matches()) continue;
                if (longest == null || a.text().length() > longest.text().length()) longest = a;
            }
            if (longest != null) best.put(row, longest);
        }
        // Links that say the same in every row are about something else.
        boolean varied = best.values().stream().map(Element::text).distinct().count() > best.size() / 2;
        if (varied && best.size() >= rows.size() * MOST) {
            Set<String> tries = new LinkedHashSet<>();
            for (Element a : best.values().stream().limit(3).toList()) {
                Element parent = a.parent();
                for (String c : classes(a)) tries.add("a." + c);
                String start = commonStart(a.attr("href"));
                if (start != null) tries.add("a[href^=\"" + start + "\"]");
                if (parent == null) continue;
                for (String c : classes(parent)) tries.add(parent.tagName() + "." + c + " > a");
                if (parent.tagName().equals("td")) tries.add("td:nth-child(" + (parent.elementSiblingIndex() + 1) + ") > a");
                else if (parent.tagName().matches("h[1-6]|strong|b")) tries.add(parent.tagName() + " > a");
            }
            tries.add("a");
            String chosen = null;
            long most = 0;
            for (String s : tries) {
                long fits = best.entrySet().stream().filter(e -> e.getKey().selectFirst(s) == e.getValue()).count();
                if (fits > most) { most = fits; chosen = s; }
            }
            if (most >= rows.size() * MOST) {
                String s = chosen;
                boolean cut = best.values().stream().anyMatch(a -> a.text().matches(".*(…|\\.\\.\\.)$")) && rows.stream().map(r -> r.selectFirst(s)).allMatch(a -> a != null && a.attr("title").length() > 3);
                return rule(rows.getFirst().is("a") ? "" : s, cut ? "title" : null);
            }
        }
        boolean isLink = rows.getFirst().is(kind);
        List<Map<String, Object>> tries = new ArrayList<>();
        tries.add(rule(isLink ? "" : kind, null, filter("re_replace", "\\.torrent$", "")));
        if (!isLink) for (String s : List.of("h1", "h2", "h3", "h4", "h5", "[class*=title]", "[class*=name]", "strong", "b", "td:nth-child(1)", "td:nth-child(2)")) tries.add(rule(s, null));
        if (kind.equals(MAGNET)) tries.add(rule(isLink ? "" : kind, "href", filter("querystring", "dn")));
        else if (kind.contains(".torrent")) tries.add(rule(isLink ? "" : kind, "href", filter("re_replace", "\\.torrent.*$", ""), filter("re_replace", "^.*/", ""), filter("urldecode")));
        for (Map<String, Object> rule : tries) {
            List<String> read = rows.stream().map(r -> read(rule, r, charset)).filter(t -> t.length() > 3 && t.matches(".*\\p{L}.*") && !DULL.matcher(t).matches()).toList();
            if (read.size() >= rows.size() * MOST && new HashSet<>(read).size() > read.size() / 2) return rule;
        }
        return null;
    }

    private static Map<String, Object> figures(List<Element> rows) {
        Map<String, Object> fields = new LinkedHashMap<>();
        Integer sizes = null;
        boolean table = rows.getFirst().tagName().equals("tr");
        if (table) {
            for (int i = 0; i < rows.getFirst().childrenSize() && sizes == null; i++) {
                if (fits(rows, cell(i), t -> t.replace('\u00a0', ' ').strip().matches(SIZE_CELL))) sizes = i;
            }
        }
        Map<String, Object> spaces = filter("replace", "\u00a0", " ");
        if (sizes != null) fields.put("size", rule("td:nth-child(" + (sizes + 1) + ")", null, spaces, filter("regexp", SIZE)));
        else if (fits(rows, Element::text, t -> Pattern.compile(SIZE).matcher(t.replace('\u00a0', ' ')).find())) fields.put("size", rule("", null, spaces, filter("regexp", SIZE)));
        count(fields, "seeders", rows, table, "seed", "s|se|seeds?|seeders?", SEEDS);
        count(fields, "leechers", rows, table, "leech", "l|le|leech(er)?s?|peers?|downloaders?", LEECHES);
        Map<String, Object> poster = poster(rows);
        if (poster != null) fields.put("poster", poster);
        return fields;
    }

    /** Auto-detects a per-row poster/cover {@code <img>} when most rows carry distinct non-icon images. */
    private static Map<String, Object> poster(List<Element> rows) {
        if (rows.size() < 2) return null;
        Map<Element, Element> chosen = new LinkedHashMap<>();
        Map<String, Integer> attrCounts = new LinkedHashMap<>();
        Set<String> distinctUrls = new HashSet<>();
        for (Element row : rows) {
            for (Element img : row.select("img")) {
                String attr = null, url = "";
                for (String candidate : IMG_ATTRS) {
                    String val = img.attr(candidate).strip();
                    if (!val.isEmpty()) { attr = candidate; url = val; break; }
                }
                if (attr == null || url.startsWith("data:") || url.replaceAll("[?#].*$", "").toLowerCase(Locale.ROOT).endsWith(".svg")) continue;
                String meta = url + " " + img.className() + " " + img.id() + " " + img.attr("alt");
                if (NON_POSTER_IMG.matcher(meta).find()) continue;
                if (tinyDimension(img.attr("width")) || tinyDimension(img.attr("height"))) continue;
                chosen.put(row, img);
                attrCounts.merge(attr, 1, Integer::sum);
                distinctUrls.add(url);
                break;
            }
        }
        if (chosen.size() < rows.size() * MOST || distinctUrls.size() <= chosen.size() / 2) return null;
        String bestAttr = attrCounts.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse("src");
        Set<String> tries = new LinkedHashSet<>();
        for (Element img : chosen.values().stream().limit(3).toList()) {
            for (String c : classes(img)) tries.add("img." + c);
            Element parent = img.parent();
            if (parent != null) {
                for (String c : classes(parent)) tries.add(parent.tagName() + "." + c + " img");
                if (parent.tagName().equals("td")) tries.add("td:nth-child(" + (parent.elementSiblingIndex() + 1) + ") img");
            }
        }
        tries.add("img");
        String sel = null;
        long bestFits = 0;
        for (String s : tries) {
            long fits = chosen.entrySet().stream().filter(e -> e.getKey().selectFirst(s) == e.getValue()).count();
            if (fits > bestFits) { bestFits = fits; sel = s; }
        }
        if (sel == null || bestFits < rows.size() * MOST) return null;
        Map<String, Object> rule = rule(sel, bestAttr);
        rule.put("optional", true);
        return rule;
    }

    private static boolean tinyDimension(String raw) {
        String digits = raw == null ? "" : raw.strip().replaceAll("px$", "");
        if (!digits.matches("\\d{1,4}")) return false;
        return Integer.parseInt(digits) <= 24;
    }

    /** Finds a count by its column's heading, by a class name, or by the word in front of it. */
    private static void count(Map<String, Object> fields, String field, List<Element> rows, boolean table, String stem, String heading, String words) {
        Predicate<String> number = t -> t.strip().matches(NUMBER);
        Element head = table && rows.getFirst().closest("table") != null ? rows.getFirst().closest("table").selectFirst("tr") : null;
        if (head != null && !rows.contains(head)) {
            for (int i = 0; i < head.childrenSize(); i++) {
                Element h = head.child(i);
                String about = (h.outerHtml().replaceAll("href=\"[^\"]*\"", "")).toLowerCase(Locale.ROOT);
                if ((h.text().strip().toLowerCase(Locale.ROOT).matches(heading) || about.contains(stem)) && fits(rows, cell(i), number)) {
                    fields.put(field, rule("td:nth-child(" + (i + 1) + ")", null));
                    return;
                }
            }
        }
        String named = "[class*=" + stem + "]";
        if (fits(rows, r -> r.selectFirst(named) == null ? "" : r.selectFirst(named).text(), number)) fields.put(field, rule(named, null));
        else if (fits(rows, Element::text, t -> Pattern.compile(words).matcher(t).find())) fields.put(field, rule("", null, filter("regexp", words)));
    }

    private static Function<Element, String> cell(int i) { return r -> i < r.childrenSize() ? r.child(i).text() : ""; }

    private static boolean fits(List<Element> rows, Function<Element, String> part, Predicate<String> test) { return rows.stream().filter(r -> test.test(part.apply(r))).count() >= rows.size() * MOST; }

    @SafeVarargs
    private static Map<String, Object> rule(String selector, String attribute, Map<String, Object>... filters) {
        Map<String, Object> rule = new LinkedHashMap<>();
        if (!selector.isEmpty()) rule.put("selector", selector);
        if (attribute != null) rule.put("attribute", attribute);
        if (filters.length > 0) rule.put("filters", List.of(filters));
        return rule;
    }

    private static Map<String, Object> filter(String name, String... args) {
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("name", name);
        if (args.length > 0) filter.put("args", List.of(args));
        return filter;
    }

    private static String read(Map<String, Object> rule, Element row, Charset charset) {
        String selector = Definition.text(rule.get("selector"));
        Element e = selector.isEmpty() ? row : row.selectFirst(selector);
        if (e == null) return "";
        try {
            return Filters.apply(rule.get("filters"), (rule.containsKey("attribute") ? e.attr(Definition.text(rule.get("attribute"))) : e.text()).strip(), Map.of(), charset);
        } catch (IllegalArgumentException ex) { // a name that is not properly encoded
            return "";
        }
    }

    private static boolean has(String title, String words) {
        String t = title.toLowerCase(Locale.ROOT);
        return java.util.Arrays.stream(words.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")).allMatch(t::contains);
    }

    private static String keyWord(String title) {
        return Pattern.compile("\\p{L}{4,}").matcher(title).results().map(java.util.regex.MatchResult::group).filter(w -> !w.equalsIgnoreCase("torrent")).findFirst().orElse(null);
    }
}
