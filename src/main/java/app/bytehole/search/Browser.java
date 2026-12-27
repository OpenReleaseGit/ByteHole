package app.bytehole.search;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import java.io.IOException;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One provider's web session: its cookies, the pause between its requests, and the pages it read lately. */
final class Browser {
    static final String DEFAULT_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36 Edg/136.0.0.0";
    private static final String DEFAULT_ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";
    private static final String DEFAULT_ACCEPT_LANGUAGE = "en-US,en;q=0.9";
    private static final int MAX_BYTES = 16 << 20, MAX_HOPS = 6, MAX_KEPT = 40, CHALLENGE_SCAN_BYTES = 65536;
    private static final Set<String> IGNORED_COOKIES = Set.of("cf_use_ob", "cf_ob_info");
    private static final Set<String> GOOGLE_COOKIES = Set.of(
            "__secure-1psid", "__secure-3psid", "__secure-1papisid", "__secure-3papisid",
            "sapisid", "apisid", "otz", "__secure-1psidts", "__secure-3psidts", "__secure-1psidcc", "__secure-3psidcc");
    private static final Pattern CHARSET = Pattern.compile("(?i)(?:^|;)\\s*charset\\s*=\\s*\"?([A-Za-z0-9._-]+)\"?");

    /** {@code magnet} is set instead of a body when the address led to a magnet link. {@code at} is where redirects ended. */
    record Page(int status, URI at, byte[] body, String magnet, Map<String, String> headers) {
        Page(int status, URI at, byte[] body, String magnet) {
            this(status, at, body, magnet, Map.of());
        }

        String text(Charset charset) { return new String(body, charset); }

        String header(String name) {
            if (headers == null || headers.isEmpty() || name == null) return null;
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        /** Charset declared in the HTTP {@code Content-Type} header, or null when absent or unsupported. */
        Charset charset() {
            String contentType = header("content-type");
            if (contentType == null) return null;
            Matcher m = CHARSET.matcher(contentType);
            if (!m.find()) return null;
            String name = m.group(1);
            return Charset.isSupported(name) ? Charset.forName(name) : null;
        }
    }

    private record Kept(Page page, long until) {}

    private final Limits limits;
    private final Duration delay;
    private final WebBridge bridge;
    private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER);
    private final HttpClient client;
    private final Map<URI, Kept> kept = new LinkedHashMap<>();
    private final Set<String> bridgedHosts = ConcurrentHashMap.newKeySet();
    private volatile String userAgent = DEFAULT_USER_AGENT;
    private long next;

    Browser(Limits limits, double delaySeconds) {
        this(limits, delaySeconds, WebBridge.fromEnvironment());
    }

    Browser(Limits limits, double delaySeconds, WebBridge bridge) {
        this.limits = limits;
        this.delay = Duration.ofMillis((long) (delaySeconds * 1000));
        this.bridge = bridge == null ? WebBridge.NONE : bridge;
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).cookieHandler(cookies).build();
    }

    String userAgent() { return userAgent; }

    void userAgent(String given) {
        String clean = given == null ? "" : given.strip().replaceAll("[\\r\\n]+", " ");
        this.userAgent = clean.isEmpty() ? DEFAULT_USER_AGENT : clean;
    }

    WebBridge bridge() { return bridge; }

    /** Detects Cloudflare and similar JavaScript/cookie browser-verification challenge pages. */
    static boolean isChallenge(Page page) {
        if (page == null) return false;
        String mitigated = page.header("cf-mitigated");
        if (mitigated != null && mitigated.toLowerCase(Locale.ROOT).contains("challenge")) return true;
        byte[] body = page.body();
        if (body == null || body.length == 0) return false;
        int status = page.status();
        if (status != 403 && status != 503 && !(status == 200 && body.length < 16384)) return false;
        String sample = new String(body, 0, Math.min(body.length, CHALLENGE_SCAN_BYTES), StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
        if (sample.contains("<title>just a moment") || sample.contains("challenge-error-text") || sample.contains("enable javascript and cookies to continue")) {
            return true;
        }
        return (status == 403 || status == 503) && (sample.contains("cf-browser-verification") || sample.contains("_cf_chl_opt")
                || sample.contains("cf_chl_opt") || sample.contains("checking your browser before accessing"));
    }

    static boolean isIgnoredCookie(String name) {
        return name != null && IGNORED_COOKIES.contains(name.toLowerCase(Locale.ROOT));
    }

    /** Returns the lower-cased cookie names parsed from a raw Cookie header. */
    static Set<String> cookieNames(String header) {
        if (header == null || header.isBlank()) return Set.of();
        String clean = header.strip().replaceFirst("(?i)^cookie:\\s*", "").replaceAll("[\\r\\n]+", " ");
        Set<String> names = new java.util.LinkedHashSet<>();
        for (String pair : clean.split(";")) {
            int equals = pair.indexOf('=');
            if (equals < 1) continue;
            String name = pair.substring(0, equals).strip().toLowerCase(Locale.ROOT);
            if (!name.isEmpty() && !IGNORED_COOKIES.contains(name)) names.add(name);
        }
        return names;
    }

    /**
     * Detects cookies clearly copied from a third-party domain (e.g. Google/Google Translate requests in DevTools)
     * when signing in to a different target host. Returns the foreign site's name, or null.
     */
    static String wrongDomainCookieSource(String header, String targetHost) {
        if (header == null || header.isBlank() || targetHost == null || targetHost.isBlank()) return null;
        String host = targetHost.toLowerCase(Locale.ROOT);
        if (host.contains("google.") || host.contains("googleapis.") || host.contains("gstatic.") || host.contains("youtube.")) {
            return null;
        }
        Set<String> names = cookieNames(header);
        if (names.isEmpty()) return null;
        for (String name : names) {
            if (GOOGLE_COOKIES.contains(name)) return "Google";
        }
        if (names.contains("nid") && (names.contains("hsid") || names.contains("ssid") || names.contains("sid"))) {
            return "Google";
        }
        return null;
    }

    /** Explains why a pasted cookie failed to authenticate against {@code host}. */
    static String cookieRejectionReason(String cookie, String host, boolean redirectedToLogin) {
        String foreign = wrongDomainCookieSource(cookie, host);
        if (foreign != null) {
            return "the cookie looks like it came from " + foreign + " rather than " + host
                    + ". Use Sign in with browser, or in DevTools Network pick a request to " + host + " itself";
        }
        String lowerHost = host == null ? "" : host.toLowerCase(Locale.ROOT);
        if (lowerHost.contains("rutracker") && !cookieNames(cookie).contains("bb_session")) {
            return "the cookie has no signed-in RuTracker session (bb_session is missing — it may have been copied from the login page before signing in). Sign in to RuTracker first or use Sign in with browser";
        }
        if (redirectedToLogin) {
            return "the cookie did not sign ByteHole in (search redirected to a sign-in page). Copy Cookie and User-Agent after signing in, or use Sign in with browser";
        }
        return "the cookie did not sign ByteHole in. Make sure you copied Cookie and User-Agent after signing in (not from the login page), use Sign in with browser, or clear the Cookie field to sign in with username and password";
    }

    /** A page for reading, from memory when it was read a short while ago. */
    Page read(URI address, Map<String, String> headers) throws IOException, InterruptedException {
        synchronized (kept) {
            Kept known = kept.get(address);
            if (known != null && known.until() > System.nanoTime()) return known.page();
        }
        Page page = send(address, null, headers);
        if (page.status() == 200 && !isChallenge(page) && !limits.keep().isZero()) {
            synchronized (kept) {
                kept.remove(address);
                kept.put(address, new Kept(page, System.nanoTime() + limits.keep().toNanos()));
                if (kept.size() > MAX_KEPT) kept.remove(kept.keySet().iterator().next());
            }
        }
        return page;
    }

    void forgetPages() { synchronized (kept) { kept.clear(); } }

    /** Sends a form when {@code form} is not null. Always asks the site. */
    Page send(URI address, String form, Map<String, String> headers) throws IOException, InterruptedException {
        String hostKey = address.getHost() == null ? "" : address.getHost().toLowerCase(Locale.ROOT);
        if (bridge.available() && !hostKey.isEmpty() && bridgedHosts.contains(hostKey)) {
            awaitTurn();
            return viaBridge(address, form, headers);
        }
        URI uri = address;
        for (int hop = 0; hop < MAX_HOPS; hop++) {
            awaitTurn();
            HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(limits.patience())
                    .setHeader("User-Agent", userAgent)
                    .setHeader("Accept", DEFAULT_ACCEPT)
                    .setHeader("Accept-Language", DEFAULT_ACCEPT_LANGUAGE);
            // What the definition adds may carry the user's key, so it stays with the site it was meant for.
            if (address.getHost().equals(uri.getHost()) && address.getScheme().equals(uri.getScheme())) headers.forEach(request::setHeader);
            if (form != null) request.header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form));
            HttpResponse<InputStream> reply = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            Map<String, String> responseHeaders = responseHeaders(reply);
            try (InputStream in = reply.body()) {
                String to = reply.headers().firstValue("Location").orElse(null);
                if (reply.statusCode() / 100 == 3 && to != null) {
                    if (to.regionMatches(true, 0, "magnet:", 0, 7)) return new Page(200, uri, null, to, responseHeaders);
                    URI target = uri.resolve(to.replace(" ", "%20"));
                    if (target.getHost() == null || !target.getScheme().startsWith("http")) throw new IOException("it redirected to an address that makes no sense");
                    if (uri.getScheme().equals("https") && !target.getScheme().equals("https")) throw new IOException("it redirected to an unprotected address");
                    if (reply.statusCode() < 307) form = null;
                    else if (form != null && !target.getHost().equals(uri.getHost())) throw new IOException("it passed the sign-in on to another site");
                    uri = target;
                    continue;
                }
                if (reply.statusCode() == 429) {
                    throw rateLimited(reply);
                }
                byte[] body = in.readNBytes(MAX_BYTES + 1);
                if (body.length > MAX_BYTES) throw new IOException("its answer is too large");
                Page page = new Page(reply.statusCode(), uri, body, null, responseHeaders);
                if (isChallenge(page)) {
                    if (bridge.available()) {
                        if (uri.getHost() != null) bridgedHosts.add(uri.getHost().toLowerCase(Locale.ROOT));
                        if (!hostKey.isEmpty()) bridgedHosts.add(hostKey);
                        try {
                            return viaBridge(uri, form, headers);
                        } catch (IOException e) {
                            Log.info("Built-in browser bridge failed for " + uri.getHost() + ": " + e);
                            return page;
                        }
                    }
                    return page;
                }
                if (reply.statusCode() == 503) {
                    throw rateLimited(reply);
                }
                return page;
            }
        }
        throw new IOException("it redirects in circles");
    }

    private Page viaBridge(URI uri, String form, Map<String, String> headers) throws IOException, InterruptedException {
        Duration budget = limits.patience().compareTo(Duration.ofSeconds(45)) < 0 ? Duration.ofSeconds(45) : limits.patience();
        WebBridge.FetchReply reply = bridge.fetch(uri, form, headers, cookieHeader(uri), budget);
        if (!reply.userAgent().isBlank()) userAgent(reply.userAgent());
        importBridgeCookies(reply.page().at() == null ? uri : reply.page().at(), reply.cookies());
        return reply.page();
    }

    private void importBridgeCookies(URI site, List<WebBridge.Cookie> incoming) {
        if (incoming == null || incoming.isEmpty()) return;
        long nowSeconds = System.currentTimeMillis() / 1000L;
        for (WebBridge.Cookie c : incoming) {
            if (c.name().isEmpty() || isIgnoredCookie(c.name())) continue;
            HttpCookie cookie = new HttpCookie(c.name(), c.value());
            if (!c.domain().isEmpty()) cookie.setDomain(c.domain());
            cookie.setPath(c.path().isEmpty() ? "/" : c.path());
            cookie.setSecure(c.secure());
            if (c.expires() > nowSeconds) cookie.setMaxAge(c.expires() - nowSeconds);
            cookie.setVersion(0);
            cookies.getCookieStore().add(site, cookie);
        }
    }

    private IOException rateLimited(HttpResponse<?> reply) {
        long wait = reply.headers().firstValue("Retry-After").filter(v -> v.matches("\\d{1,4}")).map(Long::parseLong).orElse(30L);
        synchronized (this) { next = System.nanoTime() + Duration.ofSeconds(wait).toNanos(); }
        return new IOException("it asked for a break of " + wait + " seconds");
    }

    private static Map<String, String> responseHeaders(HttpResponse<?> reply) {
        Map<String, String> map = new LinkedHashMap<>();
        reply.headers().map().forEach((name, values) -> {
            if (name != null && values != null && !values.isEmpty()) map.put(name.toLowerCase(Locale.ROOT), values.getFirst());
        });
        return Collections.unmodifiableMap(map);
    }

    private void awaitTurn() throws InterruptedException {
        long wait;
        synchronized (this) {
            long now = System.nanoTime(), pause = Math.max(delay.toNanos(), limits.gap().toNanos());
            wait = Math.max(0, next - now);
            next = now + wait + pause;
        }
        if (wait > 0) Thread.sleep(Duration.ofNanos(wait));
    }

    // ---- Session ----

    void clearCookies() {
        cookies.getCookieStore().removeAll();
        bridgedHosts.clear();
    }

    void addCookies(URI site, String header) {
        if (header == null || header.isBlank()) return;
        String clean = header.strip().replaceFirst("(?i)^cookie:\\s*", "").replaceAll("[\\r\\n]+", " ");
        for (String pair : clean.split(";")) {
            int equals = pair.indexOf('=');
            if (equals < 1) continue;
            String name = pair.substring(0, equals).strip();
            if (name.isEmpty() || isIgnoredCookie(name)) continue;
            try {
                HttpCookie cookie = new HttpCookie(name, pair.substring(equals + 1).strip());
                cookie.setPath("/");
                cookie.setVersion(0);
                cookies.getCookieStore().add(site, cookie);
            } catch (IllegalArgumentException ignored) {
                // Skip malformed token without dropping valid cookies in the same header.
            }
        }
    }

    String cookieHeader(URI site) {
        List<HttpCookie> list = cookies.getCookieStore().get(site);
        if (list.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        for (HttpCookie c : list) {
            if (isIgnoredCookie(c.getName())) continue;
            if (!out.isEmpty()) out.append("; ");
            out.append(c.getName()).append('=').append(c.getValue());
        }
        return out.toString();
    }

    /** The cookies as text, for the vault. */
    String session() {
        Json j = new Json().array();
        for (URI site : cookies.getCookieStore().getURIs()) {
            for (HttpCookie c : cookies.getCookieStore().get(site)) {
                if (isIgnoredCookie(c.getName())) continue;
                j.object().put("site", site.toString()).put("name", c.getName()).put("value", c.getValue()).put("domain", c.getDomain())
                        .put("path", c.getPath()).put("secure", c.getSecure()).put("age", c.getMaxAge()).endObject();
            }
        }
        return j.endArray().toString();
    }

    void restore(String session) {
        for (Map<String, Object> o : Json.objects(Json.parse(session))) {
            String name = Definition.text(o.get("name"));
            if (name.isEmpty() || isIgnoredCookie(name)) continue;
            HttpCookie cookie = new HttpCookie(name, Definition.text(o.get("value")));
            if (o.get("domain") != null) cookie.setDomain(o.get("domain").toString());
            cookie.setPath(o.get("path") == null ? "/" : o.get("path").toString());
            cookie.setSecure(Boolean.TRUE.equals(o.get("secure")));
            if (o.get("age") instanceof Double age) cookie.setMaxAge(age.longValue());
            cookie.setVersion(0);
            cookies.getCookieStore().add(URI.create(o.get("site").toString()), cookie);
        }
    }
}
