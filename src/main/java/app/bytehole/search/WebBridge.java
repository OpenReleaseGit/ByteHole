package app.bytehole.search;

import app.bytehole.core.Json;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Talks to the Windows launcher's local Edge WebView2 bridge (strictly on 127.0.0.1 with a per-launch bearer token).
 * When ByteHole runs outside the Windows launcher, {@link #available()} is false and callers fall back gracefully.
 */
public final class WebBridge {
    static final WebBridge NONE = new WebBridge(null, null);
    private static final Duration MIN_FETCH_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration DEFAULT_SIGNIN_TIMEOUT = Duration.ofMinutes(5);

    public record Cookie(String name, String value, String domain, String path, boolean secure, boolean httpOnly, long expires) {}

    record FetchReply(Browser.Page page, List<Cookie> cookies, String userAgent) {}

    public record SignInReply(URI url, String cookieHeader, List<Cookie> cookies, String userAgent) {}

    private final URI base;
    private final String token;
    private final HttpClient client;

    WebBridge(URI base, String token) {
        if (base != null && token != null && !token.isBlank() && isLoopback(base)) {
            this.base = base;
            this.token = token;
            this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
        } else {
            this.base = null;
            this.token = null;
            this.client = null;
        }
    }

    /** Reads the bridge address and bearer token handed down by the launcher, or returns a disabled bridge. */
    public static WebBridge fromEnvironment() {
        String rawUrl = System.getProperty("bytehole.bridge.url", System.getenv("BYTEHOLE_BRIDGE_URL"));
        String rawToken = System.getProperty("bytehole.bridge.token", System.getenv("BYTEHOLE_BRIDGE_TOKEN"));
        if (rawUrl == null || rawUrl.isBlank() || rawToken == null || rawToken.isBlank()) return NONE;
        try {
            return new WebBridge(URI.create(rawUrl.strip()), rawToken.strip());
        } catch (IllegalArgumentException e) {
            return NONE;
        }
    }

    private static boolean isLoopback(URI uri) {
        return "http".equalsIgnoreCase(uri.getScheme())
                && ("127.0.0.1".equals(uri.getHost()) || "localhost".equalsIgnoreCase(uri.getHost()))
                && uri.getPort() > 0;
    }

    public boolean available() { return base != null; }

    /** Routes a GET or POST request through WebView2, preserving exact raw bytes, status, final URL and headers. */
    FetchReply fetch(URI uri, String form, Map<String, String> headers, String cookieHeader, Duration timeout) throws IOException, InterruptedException {
        if (!available()) throw new IOException("the built-in browser bridge is not available");
        Duration effective = timeout == null || timeout.compareTo(MIN_FETCH_TIMEOUT) < 0 ? MIN_FETCH_TIMEOUT : timeout;
        Json body = new Json().object()
                .put("url", uri.toString())
                .put("method", form != null ? "POST" : "GET")
                .put("form", form == null ? "" : form)
                .put("cookies", cookieHeader == null ? "" : cookieHeader)
                .put("timeoutMs", effective.toMillis())
                .key("headers").object();
        if (headers != null) headers.forEach((k, v) -> { if (k != null && v != null) body.put(k, v); });
        body.endObject().endObject();

        Map<String, Object> reply = post("/fetch", body.toString(), effective.plusSeconds(10));
        int status = reply.get("status") instanceof Double d ? d.intValue() : 200;
        URI finalUrl = uri;
        String rawFinal = Definition.text(reply.get("url"));
        if (!rawFinal.isEmpty()) {
            try {
                finalUrl = URI.create(rawFinal);
            } catch (IllegalArgumentException ignored) {
                // Keep the requested URI when the bridge reported an unparseable address.
            }
        }
        String magnet = Definition.text(reply.get("magnet"));
        byte[] bytes = null;
        if (magnet.isEmpty()) {
            String encoded = Definition.text(reply.get("bodyBase64"));
            try {
                bytes = encoded.isEmpty() ? new byte[0] : Base64.getDecoder().decode(encoded);
            } catch (IllegalArgumentException e) {
                throw new IOException("the built-in browser sent a damaged response", e);
            }
        }
        Map<String, String> respHeaders = new LinkedHashMap<>();
        Definition.map(reply.get("headers")).forEach((k, v) -> respHeaders.put(k.toLowerCase(Locale.ROOT), Definition.text(v)));
        Browser.Page page = new Browser.Page(status, finalUrl, bytes, magnet.isEmpty() ? null : magnet, Collections.unmodifiableMap(respHeaders));
        return new FetchReply(page, cookies(reply.get("cookies")), Definition.text(reply.get("userAgent")));
    }

    /** Opens an interactive Edge WebView2 sign-in window and returns the cookies and User-Agent captured when closed. */
    public SignInReply signIn(URI uri, String title, Duration timeout) throws IOException, InterruptedException {
        if (!available()) throw new IOException("sign in with browser is only available inside the Windows app");
        Duration effective = timeout == null || timeout.isZero() || timeout.isNegative() ? DEFAULT_SIGNIN_TIMEOUT : timeout;
        Json body = new Json().object()
                .put("url", uri.toString())
                .put("title", title == null ? "" : title)
                .put("timeoutMs", effective.toMillis())
                .endObject();
        Map<String, Object> reply = post("/signin", body.toString(), effective.plusSeconds(15));
        URI finalUrl = uri;
        String rawFinal = Definition.text(reply.get("url"));
        if (!rawFinal.isEmpty()) {
            try {
                finalUrl = URI.create(rawFinal);
            } catch (IllegalArgumentException ignored) {
                // Keep the original URL if needed.
            }
        }
        List<Cookie> parsedCookies = cookies(reply.get("cookies"));
        String header = Definition.text(reply.get("cookieHeader"));
        if (header.isEmpty() && !parsedCookies.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (Cookie c : parsedCookies) {
                if (c.name().isEmpty() || Browser.isIgnoredCookie(c.name())) continue;
                if (!sb.isEmpty()) sb.append("; ");
                sb.append(c.name()).append('=').append(c.value());
            }
            header = sb.toString();
        }
        return new SignInReply(finalUrl, header, parsedCookies, Definition.text(reply.get("userAgent")));
    }

    private Map<String, Object> post(String path, String jsonBody, Duration requestTimeout) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(base.resolve(path))
                .timeout(requestTimeout)
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        Map<String, Object> parsed;
        try {
            parsed = Definition.map(Json.parse(response.body()));
        } catch (IllegalArgumentException e) {
            if (response.statusCode() != 200) throw new IOException("the built-in browser returned error " + response.statusCode());
            throw new IOException("the built-in browser sent an unreadable answer", e);
        }
        if (response.statusCode() != 200) {
            String err = Definition.text(parsed.get("error"));
            throw new IOException(err.isEmpty() ? "the built-in browser returned error " + response.statusCode() : err);
        }
        return parsed;
    }

    private static List<Cookie> cookies(Object raw) {
        List<Cookie> out = new ArrayList<>();
        for (Map<String, Object> o : Json.objects(raw)) {
            String name = Definition.text(o.get("name"));
            if (name.isEmpty()) continue;
            long expires = o.get("expires") instanceof Double d ? d.longValue() : -1L;
            out.add(new Cookie(
                    name,
                    Definition.text(o.get("value")),
                    Definition.text(o.get("domain")),
                    Definition.text(o.getOrDefault("path", "/")),
                    Boolean.TRUE.equals(o.get("secure")),
                    Boolean.TRUE.equals(o.get("httpOnly")),
                    expires));
        }
        return out;
    }
}
