package app.bytehole.search;

import app.bytehole.core.Json;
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
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** One provider's web session: its cookies, the pause between its requests, and the pages it read lately. */
final class Browser {
    private static final int MAX_BYTES = 16 << 20, MAX_HOPS = 6, MAX_KEPT = 40;

    /** {@code magnet} is set instead of a body when the address led to a magnet link. {@code at} is where redirects ended. */
    record Page(int status, URI at, byte[] body, String magnet) {
        String text(Charset charset) { return new String(body, charset); }
    }

    private record Kept(Page page, long until) {}

    private final Limits limits;
    private final Duration delay;
    private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER);
    private final HttpClient client;
    private final Map<URI, Kept> kept = new LinkedHashMap<>();
    private long next;

    Browser(Limits limits, double delaySeconds) {
        this.limits = limits;
        this.delay = Duration.ofMillis((long) (delaySeconds * 1000));
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).cookieHandler(cookies).build();
    }

    /** A page for reading, from memory when it was read a short while ago. */
    Page read(URI address, Map<String, String> headers) throws IOException, InterruptedException {
        synchronized (kept) {
            Kept known = kept.get(address);
            if (known != null && known.until() > System.nanoTime()) return known.page();
        }
        Page page = send(address, null, headers);
        if (page.status() == 200 && !limits.keep().isZero()) {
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
        URI uri = address;
        for (int hop = 0; hop < MAX_HOPS; hop++) {
            awaitTurn();
            HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(limits.patience()).setHeader("User-Agent", "ByteHole");
            // What the definition adds may carry the user's key, so it stays with the site it was meant for.
            if (address.getHost().equals(uri.getHost()) && address.getScheme().equals(uri.getScheme())) headers.forEach(request::setHeader);
            if (form != null) request.header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form));
            HttpResponse<InputStream> reply = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = reply.body()) {
                String to = reply.headers().firstValue("Location").orElse(null);
                if (reply.statusCode() / 100 == 3 && to != null) {
                    if (to.regionMatches(true, 0, "magnet:", 0, 7)) return new Page(200, uri, null, to);
                    URI target = uri.resolve(to.replace(" ", "%20"));
                    if (target.getHost() == null || !target.getScheme().startsWith("http")) throw new IOException("it redirected to an address that makes no sense");
                    if (uri.getScheme().equals("https") && !target.getScheme().equals("https")) throw new IOException("it redirected to an unprotected address");
                    if (reply.statusCode() < 307) form = null;
                    else if (form != null && !target.getHost().equals(uri.getHost())) throw new IOException("it passed the sign-in on to another site");
                    uri = target;
                    continue;
                }
                if (reply.statusCode() == 429 || reply.statusCode() == 503) {
                    long wait = reply.headers().firstValue("Retry-After").filter(v -> v.matches("\\d{1,4}")).map(Long::parseLong).orElse(30L);
                    synchronized (this) { next = System.nanoTime() + Duration.ofSeconds(wait).toNanos(); }
                    throw new IOException("it asked for a break of " + wait + " seconds");
                }
                byte[] body = in.readNBytes(MAX_BYTES + 1);
                if (body.length > MAX_BYTES) throw new IOException("its answer is too large");
                return new Page(reply.statusCode(), uri, body, null);
            }
        }
        throw new IOException("it redirects in circles");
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

    void clearCookies() { cookies.getCookieStore().removeAll(); }

    void addCookies(URI site, String header) {
        for (String pair : header.split(";")) {
            int equals = pair.indexOf('=');
            if (equals < 1) continue;
            HttpCookie cookie = new HttpCookie(pair.substring(0, equals).strip(), pair.substring(equals + 1).strip());
            cookie.setPath("/");
            cookie.setVersion(0);
            cookies.getCookieStore().add(site, cookie);
        }
    }

    /** The cookies as text, for the vault. */
    String session() {
        Json j = new Json().array();
        for (URI site : cookies.getCookieStore().getURIs()) {
            for (HttpCookie c : cookies.getCookieStore().get(site)) {
                j.object().put("site", site.toString()).put("name", c.getName()).put("value", c.getValue()).put("domain", c.getDomain())
                        .put("path", c.getPath()).put("secure", c.getSecure()).put("age", c.getMaxAge()).endObject();
            }
        }
        return j.endArray().toString();
    }

    void restore(String session) {
        for (Map<String, Object> o : Json.objects(Json.parse(session))) {
            HttpCookie cookie = new HttpCookie(Definition.text(o.get("name")), Definition.text(o.get("value")));
            if (o.get("domain") != null) cookie.setDomain(o.get("domain").toString());
            cookie.setPath(o.get("path") == null ? "/" : o.get("path").toString());
            cookie.setSecure(Boolean.TRUE.equals(o.get("secure")));
            if (o.get("age") instanceof Double age) cookie.setMaxAge(age.longValue());
            cookie.setVersion(0);
            cookies.getCookieStore().add(URI.create(o.get("site").toString()), cookie);
        }
    }
}
