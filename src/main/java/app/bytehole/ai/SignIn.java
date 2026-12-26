package app.bytehole.ai;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.net.Web;
import app.bytehole.win.Windows;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Sign in with ChatGPT, as OpenAI describes it for open-source apps: the browser asks the user, a page on this PC
 * receives the answer, and each install registers itself, so there is no secret in the source.
 * https://developers.openai.com/siwc/token-sharing-open-source/sign-in
 */
public final class SignIn {
    /** Where OpenAI answers. Tests use their own. */
    record Addresses(String issuer, String authorize, String token, String api) {
        static final Addresses OPENAI = new Addresses("https://auth.openai.com", "https://auth.openai.com/api/accounts/authorize",
                "https://auth.openai.com/api/accounts/oauth/token", "https://api.openai.com/v1");
    }

    /** The sign-in is over and the user has to do it again. */
    static final class Expired extends IOException {
        Expired() { super("Your ChatGPT sign-in has ended. Connect again in Settings."); }
    }

    private static final String NEW_CLIENT = "dynamic_agent_client", CALLBACK = "/auth/callback", PLAN = "chatgpt.tokens.use.direct";
    private static final String SCOPES = "openid profile email offline_access resource.invoke " + PLAN;
    private static final long PATIENCE_MINUTES = 5, REFRESH_EARLY_SECONDS = 300;
    private static final List<String> DEAD = List.of("invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired",
            "refresh_token_invalidated", "refresh_token_reused");
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Addresses at;
    private final Vault vault;
    private final Consumer<String> browser;
    private final Object refreshing = new Object();
    private volatile CompletableFuture<Map<String, String>> waiting;
    private volatile String problem = "";

    public SignIn(Path data) { this(data, Addresses.OPENAI, SignIn::browse); }

    SignIn(Path data, Addresses at, Consumer<String> browser) {
        this.at = at;
        this.browser = browser;
        this.vault = new Vault(data.resolve("chatgpt.dat"));
    }

    // ---- What the interface shows ----

    public boolean isConnected() { return !vault.get("refresh").isEmpty() || !vault.get("access").isEmpty(); }

    public boolean isWaiting() { return waiting != null; }

    public String email() { return isConnected() ? vault.get("email") : ""; }

    /** Why the last attempt failed, or empty. */
    public String problem() { return problem; }

    Addresses addresses() { return at; }

    // ---- Signing in and out ----

    /** Opens the browser and waits for the user there. Runs in the background; a second call starts over. */
    public void begin(Runnable done) {
        cancel();
        problem = "";
        CompletableFuture<Map<String, String>> answer = new CompletableFuture<>();
        waiting = answer;
        Thread.ofVirtual().name("sign-in").start(() -> {
            String failure = "";
            try {
                signIn(answer);
            } catch (TimeoutException e) {
                failure = "Nobody finished the sign-in in the browser. Try again.";
            } catch (IOException e) {
                failure = e.getMessage() == null ? "OpenAI could not be reached." : e.getMessage();
            } catch (GeneralSecurityException | RuntimeException | ExecutionException e) {
                Log.info("ChatGPT sign-in failed: " + e.getClass().getSimpleName());
                failure = "The answer from OpenAI could not be verified.";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                // A newer attempt owns these by now if this one was replaced.
                if (waiting == answer) {
                    waiting = null;
                    problem = failure;
                }
            }
            if (failure.isEmpty() && isConnected()) done.run();
        });
    }

    public void cancel() {
        CompletableFuture<Map<String, String>> old = waiting;
        waiting = null;
        if (old != null) old.cancel(false);
    }

    private void signIn(CompletableFuture<Map<String, String>> answer) throws IOException, InterruptedException, GeneralSecurityException, ExecutionException, TimeoutException {
        String state = random(), nonce = random(), verifier = random() + random();
        HttpServer door = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 4);
        try {
            door.createContext(CALLBACK, exchange -> receive(exchange, state, answer));
            door.start();
            String here = "http://127.0.0.1:" + door.getAddress().getPort() + CALLBACK;
            String known = vault.get("client");
            if (vault.get("host").isEmpty()) vault.put(Map.of("host", "urn:uuid:" + UUID.randomUUID()));

            Map<String, String> ask = new LinkedHashMap<>();
            ask.put("client_id", known.isEmpty() ? NEW_CLIENT : known);
            if (known.isEmpty()) ask.put("agent_name_hint", "ByteHole");
            else if (!vault.get("email").isEmpty()) ask.put("login_hint", vault.get("email"));
            ask.put("ext_agent_host_id", vault.get("host"));
            ask.put("response_type", "code");
            ask.put("redirect_uri", here);
            ask.put("scope", SCOPES);
            ask.put("resource", at.api);
            ask.put("state", state);
            ask.put("nonce", nonce);
            ask.put("code_challenge_method", "S256");
            ask.put("code_challenge", base64(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII))));
            browser.accept(at.authorize + "?" + form(ask));

            Map<String, String> reply;
            try {
                reply = answer.get(PATIENCE_MINUTES, TimeUnit.MINUTES);
            } catch (java.util.concurrent.CancellationException e) {
                return;
            }
            if (reply.containsKey("error")) {
                throw new IOException(reply.get("error").equals("access_denied") ? "The sign-in was cancelled in the browser." : "OpenAI refused the sign-in (" + reply.get("error") + ").");
            }
            String issued = reply.getOrDefault("client_id", "");
            if (known.isEmpty() && (issued.isEmpty() || issued.equals(NEW_CLIENT)) || !known.isEmpty() && !issued.isEmpty() && !issued.equals(known)) {
                throw new IOException("OpenAI did not finish registering ByteHole. Try again.");
            }
            String client = known.isEmpty() ? issued : known;
            vault.put(Map.of("client", client));

            Map<String, String> trade = new LinkedHashMap<>();
            trade.put("grant_type", "authorization_code");
            trade.put("client_id", client);
            trade.put("code", reply.getOrDefault("code", ""));
            trade.put("code_verifier", verifier);
            trade.put("redirect_uri", here);
            trade.put("resource", at.api);
            Map<?, ?> tokens = post(at.token, trade);
            Map<?, ?> person = verify(text(tokens, "id_token"), client, nonce);
            if (!List.of(text(tokens, "scope").split(" ")).contains(PLAN)) {
                throw new IOException("ByteHole was not given permission to use your ChatGPT plan. Connect again and allow it.");
            }
            keep(tokens);
            vault.put(Map.of("email", text(person, "email")));
        } finally {
            // A moment for the browser to load the page that says it worked.
            door.stop(1);
        }
    }

    private static void receive(HttpExchange exchange, String state, CompletableFuture<Map<String, String>> answer) throws IOException {
        try (exchange) {
            Map<String, String> query = new HashMap<>();
            String raw = exchange.getRequestURI().getRawQuery();
            for (String pair : raw == null ? new String[0] : raw.split("&")) {
                int split = pair.indexOf('=');
                if (split > 0) query.put(pair.substring(0, split), URLDecoder.decode(pair.substring(split + 1), StandardCharsets.UTF_8));
            }
            // Anything on this PC could call this address; only the browser we sent knows the state.
            boolean ours = state.equals(query.get("state"));
            byte[] page = page(!ours ? "This sign-in is out of date" : query.containsKey("error") ? "Not connected" : "Almost there",
                    !ours ? "Start again from ByteHole's settings." : "You can close this tab and go back to ByteHole.").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(ours ? 200 : 400, page.length);
            exchange.getResponseBody().write(page);
            if (ours) answer.complete(query);
        }
    }

    private static String page(String title, String line) {
        return "<!doctype html><meta charset=utf-8><title>ByteHole</title><body style=\"margin:0;height:100vh;display:grid;place-content:center;"
                + "text-align:center;background:#08070f;color:#f4eefc;font:16px 'Segoe UI',sans-serif\"><h1 style=\"font-weight:600\">" + title
                + "</h1><p style=\"color:#9d92b0\">" + line + "</p>";
    }

    /** Ends the sign-in at OpenAI and forgets it here. The registration stays, for the next time. */
    public void signOut() {
        cancel();
        String token = vault.get("refresh"), client = vault.get("client");
        vault.put(Map.of("access", "", "refresh", "", "expires", "", "email", ""));
        problem = "";
        if (token.isEmpty()) return;
        Thread.ofVirtual().name("sign-out").start(() -> {
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    String where = text(discovery(), "revocation_endpoint");
                    HttpResponse<String> reply = send(where, Map.of("token", token, "token_type_hint", "refresh_token", "client_id", client));
                    if (reply.statusCode() == 200) return;
                    if (reply.statusCode() < 500) break;
                } catch (IOException | IllegalArgumentException e) {
                    Log.info("Could not reach OpenAI to end the sign-in: " + e.getClass().getSimpleName());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                try {
                    Thread.sleep(2000L << attempt);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            problem = "ByteHole forgot your sign-in, but OpenAI could not confirm it. You can also remove ByteHole in ChatGPT's settings.";
        });
    }

    // ---- Tokens ----

    /** A token that is good for a request now, renewed first when it is about to run out. */
    String token() throws IOException, InterruptedException {
        synchronized (refreshing) {     // two refreshes at once would invalidate each other's token
            if (!isConnected()) throw new Expired();
            String expires = vault.get("expires");
            if (!expires.isEmpty() && Long.parseLong(expires) - REFRESH_EARLY_SECONDS > System.currentTimeMillis() / 1000) return vault.get("access");
            Map<String, String> trade = new LinkedHashMap<>();
            trade.put("grant_type", "refresh_token");
            trade.put("client_id", vault.get("client"));
            trade.put("refresh_token", vault.get("refresh"));
            trade.put("resource", at.api);
            try {
                keep(post(at.token, trade));
            } catch (Expired e) {
                vault.put(Map.of("access", "", "refresh", "", "expires", ""));
                problem = e.getMessage();
                throw e;
            }
            return vault.get("access");
        }
    }

    private void keep(Map<?, ?> tokens) throws IOException {
        if (text(tokens, "access_token").isEmpty()) throw new IOException("OpenAI's answer had no access in it.");
        long lasts = tokens.get("expires_in") instanceof Double d ? d.longValue() : 3600;
        Map<String, String> changes = new HashMap<>();
        changes.put("access", text(tokens, "access_token"));
        changes.put("expires", Long.toString(System.currentTimeMillis() / 1000 + lasts));
        if (!text(tokens, "refresh_token").isEmpty()) changes.put("refresh", text(tokens, "refresh_token"));
        vault.put(changes);
    }

    private Map<?, ?> verify(String idToken, String client, String nonce) throws IOException, InterruptedException, GeneralSecurityException {
        String[] parts = idToken.split("\\.");
        if (parts.length != 3) throw new GeneralSecurityException("not a token");
        Map<?, ?> header = json(new String(unbase64(parts[0]), StandardCharsets.UTF_8));
        Map<?, ?> claims = json(new String(unbase64(parts[1]), StandardCharsets.UTF_8));
        if (!"RS256".equals(header.get("alg"))) throw new GeneralSecurityException("unexpected signature type");
        Map<String, Object> key = Json.objects(json(Web.get(text(discovery(), "jwks_uri")).text()).get("keys")).stream()
                .filter(k -> "RSA".equals(k.get("kty")) && String.valueOf(header.get("kid")).equals(k.get("kid"))).findFirst()
                .orElseThrow(() -> new GeneralSecurityException("unknown key"));
        Signature check = Signature.getInstance("SHA256withRSA");
        check.initVerify(KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(
                new BigInteger(1, unbase64(text(key, "n"))), new BigInteger(1, unbase64(text(key, "e"))))));
        check.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        if (!check.verify(unbase64(parts[2]))) throw new GeneralSecurityException("bad signature");
        boolean forUs = client.equals(claims.get("aud")) || claims.get("aud") instanceof List<?> many && many.contains(client);
        boolean fresh = claims.get("exp") instanceof Double end && end > System.currentTimeMillis() / 1000.0 - 60;
        if (!at.issuer.equals(claims.get("iss")) || !forUs || !fresh || !nonce.equals(claims.get("nonce"))) throw new GeneralSecurityException("wrong claims");
        return claims;
    }

    private Map<?, ?> discovery() throws IOException, InterruptedException {
        return json(Web.get(at.issuer + "/.well-known/openid-configuration").text());
    }

    private Map<?, ?> post(String address, Map<String, String> fields) throws IOException, InterruptedException {
        HttpResponse<String> reply = send(address, fields);
        if (reply.statusCode() == 200) return json(reply.body());
        String body = reply.body();
        Log.info("OpenAI's sign-in answered " + reply.statusCode());
        if (DEAD.stream().anyMatch(body::contains)) throw new Expired();
        throw new IOException("OpenAI's sign-in answered with error " + reply.statusCode() + ". Try again later.");
    }

    private static HttpResponse<String> send(String address, Map<String, String> fields) throws IOException, InterruptedException {
        return CLIENT.send(HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(30)).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(fields))).build(), HttpResponse.BodyHandlers.ofString());
    }

    // ---- Small things ----

    static Map<?, ?> json(String text) throws IOException {
        try {
            if (Json.parse(text) instanceof Map<?, ?> map) return map;
        } catch (IllegalArgumentException e) {
            // Falls through to the message below.
        }
        throw new IOException("OpenAI's answer made no sense.");
    }

    static String text(Map<?, ?> map, String key) { return map.get(key) instanceof String s ? s : ""; }

    private static String form(Map<String, String> fields) {
        return String.join("&", fields.entrySet().stream().map(f -> f.getKey() + "=" + Web.encode(f.getValue()).replace("+", "%20")).toList());
    }

    private static String random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return base64(bytes);
    }

    private static String base64(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }

    private static byte[] unbase64(String text) { return Base64.getUrlDecoder().decode(text); }

    /** Opens a web address in the user's browser. */
    public static void browse(String address) {
        String[] command = Windows.PRESENT ? new String[] {"rundll32.exe", "url.dll,FileProtocolHandler", address} : new String[] {"xdg-open", address};
        try {
            new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException e) {
            Log.info("No browser to open: " + Arrays.asList(command).getFirst());
        }
    }
}
