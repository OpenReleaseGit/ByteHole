package app.bytehole.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.Checks;
import app.bytehole.core.Config;
import app.bytehole.core.Home;
import app.bytehole.core.Json;
import app.bytehole.core.Settings;
import app.bytehole.engine.Downloads;
import app.bytehole.engine.SessionView;
import app.bytehole.engine.TorrentView;
import app.bytehole.engine.TorrentView.Phase;
import app.bytehole.net.Link;
import app.bytehole.net.Search;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Drives the whole assistant against a stand-in for OpenAI that behaves as its documentation describes. */
class AssistantTest {
    @TempDir Path temp;
    private HttpServer openAi;
    private KeyPair keys;
    private String base;
    private final Map<String, String> asked = new ConcurrentHashMap<>();
    private final List<Map<String, String>> trades = new CopyOnWriteArrayList<>();
    private final List<Map<?, ?>> requests = new CopyOnWriteArrayList<>();
    private final Deque<String> replies = new ArrayDeque<>();
    private volatile int lifetime = 3600;
    private volatile String scope = "openid email chatgpt.tokens.use.direct", wrongNonce;

    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final List<String> shown = new CopyOnWriteArrayList<>();
    private volatile SessionView view = SessionView.EMPTY;
    private volatile List<TorrentView.FileView> files = List.of();
    private Config config;
    private Assistant assistant;

    @BeforeEach
    void start() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
        openAi = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        base = "http://127.0.0.1:" + openAi.getAddress().getPort();
        RSAPublicKey key = (RSAPublicKey) keys.getPublic();
        serve("/.well-known/openid-configuration", body -> Json.write(Map.of("jwks_uri", base + "/jwks", "revocation_endpoint", base + "/revoke")));
        serve("/jwks", body -> Json.write(Map.of("keys", List.of(Map.of("kty", "RSA", "kid", "k1", "n", code(key.getModulus().toByteArray()), "e", code(key.getPublicExponent().toByteArray()))))));
        serve("/revoke", body -> { trades.add(form(body)); return ""; });
        serve("/token", body -> {
            Map<String, String> trade = form(body);
            trades.add(trade);
            return Json.write(Map.of("access_token", "access" + trades.size(), "refresh_token", "refresh" + trades.size(), "expires_in", lifetime,
                    "scope", scope, "id_token", idToken(trade.get("client_id"))));
        });
        serve("/v1/models", body -> Json.write(Map.of("models", List.of(Map.of("slug", "hidden", "visibility", "hide"), Map.of("slug", "gpt-test", "display_name", "GPT Test", "visibility", "list")))));
        serve("/v1/responses", body -> {
            requests.add((Map<?, ?>) Json.parse(body));
            return replies.isEmpty() ? message("Nothing to add.") : replies.poll();
        });
        openAi.start();

        Downloads downloads = (Downloads) Proxy.newProxyInstance(Downloads.class.getClassLoader(), new Class<?>[] {Downloads.class}, (p, method, args) -> switch (method.getName()) {
            case "view" -> view;
            case "files" -> files;
            default -> {
                calls.add(method.getName() + (args == null ? "" : java.util.Arrays.toString(args)));
                yield null;
            }
        });
        config = new Config(temp.resolve("settings"));
        SignIn signIn = new SignIn(temp, new SignIn.Addresses(base, base + "/authorize", base + "/token", base + "/v1"), this::browser);
        assistant = new Assistant(Home.at(temp), new Toolbox.App(downloads, config, new Search(config), new Checks(downloads, config, () -> Link.UNKNOWN, m -> { }),
                () -> Link.UNKNOWN, () -> false, () -> calls.add("overdrive"), result -> calls.add("bring " + result.title())), signIn, shown::add);
    }

    @AfterEach
    void stop() {
        assistant.close();
        openAi.stop(0);
    }

    // ---- The stand-in ----

    private interface Answer { String to(String body) throws Exception; }

    private void serve(String path, Answer answer) {
        openAi.createContext(path, exchange -> {
            try (exchange) {
                byte[] reply = answer.to(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, reply.length == 0 ? -1 : reply.length);
                if (reply.length > 0) exchange.getResponseBody().write(reply);
            } catch (Exception e) {
                throw new IOException(e);
            }
        });
    }

    /** Plays the user, who allows everything. */
    private void browser(String address) {
        asked.clear();
        asked.putAll(form(URI.create(address).getRawQuery()));
        visit(asked.get("redirect_uri") + "?state=wrong&code=stolen");
        visit(asked.get("redirect_uri") + "?state=" + asked.get("state") + "&code=c0de&client_id=oaiapp_1");
    }

    private static void visit(String address) {
        try (HttpClient client = HttpClient.newHttpClient()) {
            client.send(HttpRequest.newBuilder(URI.create(address)).build(), HttpResponse.BodyHandlers.discarding());
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private String idToken(String client) throws Exception {
        String head = code("{\"alg\":\"RS256\",\"kid\":\"k1\"}".getBytes(StandardCharsets.UTF_8)), body = code(Json.write(Map.of("iss", base, "aud", client, "sub", "u",
                "email", "me@example.com", "exp", System.currentTimeMillis() / 1000 + 600, "nonce", wrongNonce != null ? wrongNonce : asked.getOrDefault("nonce", ""))).getBytes(StandardCharsets.UTF_8));
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(keys.getPrivate());
        signer.update((head + "." + body).getBytes(StandardCharsets.US_ASCII));
        return head + "." + body + "." + code(signer.sign());
    }

    private static String code(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }

    private static Map<String, String> form(String text) {
        Map<String, String> values = new HashMap<>();
        for (String pair : text.split("&")) {
            String[] parts = pair.split("=", 2);
            values.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        return values;
    }

    private static String events(Map<String, Object> item) {
        return "event: response.output_item.done\ndata: " + Json.write(Map.of("type", "response.output_item.done", "item", item))
                + "\n\ndata: {\"type\":\"response.completed\",\"response\":{}}\n\n";
    }

    private static String message(String text) {
        return events(Map.of("type", "message", "role", "assistant", "content", List.of(Map.of("type", "output_text", "text", text))));
    }

    private static String call(String tool, Map<String, Object> args) {
        return events(Map.of("type", "function_call", "namespace", "bytehole", "name", tool, "call_id", "c1", "arguments", Json.write(args)));
    }

    // ---- Helpers ----

    private static void await(String what, BooleanSupplier done) throws InterruptedException {
        for (int i = 0; i < 200 && !done.getAsBoolean(); i++) Thread.sleep(50);
        assertTrue(done.getAsBoolean(), what);
    }

    private void connect() throws InterruptedException {
        assistant.connect();
        await("signed in: " + assistant.signIn().problem(), () -> assistant.talk(true).contains("You're connected"));
    }

    private List<Map<String, Object>> notes() { return Json.objects(((Map<?, ?>) Json.parse(assistant.talk(true))).get("notes")); }

    private Map<String, Object> last() { return notes().getLast(); }

    private String lastOutput() {
        return String.valueOf(Json.objects(requests.getLast().get("input")).stream().filter(i -> "function_call_output".equals(i.get("type"))).toList().getLast().get("output"));
    }

    // ---- Tests ----

    @Test
    void registersSignsInRenewsAndSignsOut() throws Exception {
        lifetime = 1;       // every request has to renew it
        connect();
        assertEquals("dynamic_agent_client", asked.get("client_id"));
        assertEquals("S256", asked.get("code_challenge_method"));
        assertTrue(asked.get("ext_agent_host_id").startsWith("urn:uuid:"));
        Map<String, String> trade = trades.getFirst();
        assertEquals("c0de", trade.get("code"), "the answer with the wrong state is ignored");
        assertEquals("oaiapp_1", trade.get("client_id"));
        assertEquals(asked.get("code_challenge"), code(MessageDigest.getInstance("SHA-256").digest(trade.get("code_verifier").getBytes(StandardCharsets.US_ASCII))));
        assertEquals("me@example.com", assistant.signIn().email());
        assertEquals("refresh_token", trades.get(1).get("grant_type"));
        assertEquals("refresh1", trades.get(1).get("refresh_token"));

        int before = trades.size();
        assistant.disconnect();
        await("revoked", () -> trades.size() > before && "refresh_token".equals(trades.getLast().get("token_type_hint")));
        assertFalse(assistant.signIn().isConnected());
        assistant.connect();
        await("signed in again", () -> assistant.signIn().isConnected());
        assertEquals("oaiapp_1", asked.get("client_id"), "one registration per install");
    }

    @Test
    void refusesAForgedAnswerAndMissingPermission() throws Exception {
        wrongNonce = "replayed";
        assistant.connect();
        await("refused", () -> !assistant.signIn().problem().isEmpty());
        assertFalse(assistant.signIn().isConnected());
        wrongNonce = null;
        scope = "openid email";
        assistant.connect();
        await("no plan", () -> assistant.signIn().problem().contains("permission"));
        assertFalse(assistant.signIn().isConnected());
    }

    @Test
    void actsOnAFaultAndSaysSo() throws Exception {
        connect();
        view = FaultWatchTest.session(false, FaultWatchTest.torrent("abc", Phase.DOWNLOADING, 0, 5, 0));
        replies.add(call("find_peers", Map.of("id", "abc")));
        replies.add(message("Ubuntu ran out of people to download from, , , so I asked for more."));
        assistant.report(Fault.Kind.STALLED, "abc", "Ubuntu has stopped moving.");
        await("answered", () -> last().get("text").toString().startsWith("Ubuntu ran out"));
        assertTrue(calls.contains("hunt[abc]"));
        assertFalse(assistant.talk().contains("Ubuntu"), "a fault stays out of the chat");
        await("on screen, because the voice is off", () -> shown.contains("Ubuntu ran out of people to download from, so I asked for more."));
        assertEquals(List.of("Asked for more peers for Ubuntu"), last().get("did"));
        Map<?, ?> request = requests.getFirst();
        assertEquals("gpt-test", request.get("model"));
        assertEquals(false, request.get("store"));
        assertEquals(true, request.get("stream"));
        assertEquals("namespace", Json.objects(request.get("tools")).getFirst().get("type"));
        String sent = Json.write(request.get("input"));
        assertTrue(sent.contains("FAULT") && sent.contains("stalled") && sent.contains("cpu_cores"));
        assertFalse(sent.contains("/downloads"), "folder paths stay on this PC");
    }

    @Test
    void asksFirstWhenTheUserWantsThat() throws Exception {
        connect();
        Settings.set(config, "aiActs", "false");
        view = FaultWatchTest.session(false, FaultWatchTest.torrent("abc", Phase.DOWNLOADING, 0, 5, 0));
        replies.add(call("set_paused", Map.of("id", "abc", "paused", true)));
        replies.add(message("Shall I pause it?"));
        assistant.ask("pause it", "abc");
        await("card", () -> !Json.objects(last().get("cards")).isEmpty());
        assertFalse(calls.contains("pause[abc]"));
        int card = ((Double) Json.objects(last().get("cards")).getFirst().get("id")).intValue();
        assertTrue(assistant.decide(card, true));
        assertTrue(calls.contains("pause[abc]"));
        assertFalse(assistant.decide(card, true), "a card works once");
    }

    @Test
    void toolsRefuseWhatIsNotSafe() throws Exception {
        connect();
        view = FaultWatchTest.session(false, FaultWatchTest.torrent("abc", Phase.DOWNLOADING, 1e6, 50, 5));
        for (String[] attempt : new String[][] {{"delete_everything", "{}"}, {"set_paused", "{\"id\":\"zzz\",\"paused\":true}"}, {"suggest_download", "{\"result\":3,\"why\":\"x\"}"},
                {"set_gentle_mode", "{\"mode\":\"shutdown\"}"}, {"tune", "{\"utp\":\"rm -rf\"}"}, {"get_torrent", "nonsense"}}) {
            int before = notes().size();
            replies.add(events(Map.of("type", "function_call", "name", attempt[0], "call_id", "c1", "arguments", attempt[1])));
            replies.add(message("Sorry, no."));
            assistant.ask("go", null);
            await(attempt[0], () -> notes().size() == before + 2);
            assertTrue(lastOutput().contains("error"), attempt[0] + ": " + lastOutput());
        }
        assertEquals(List.of(), calls);
        // Removing needs the user's own click, and tuning is held to the safe range.
        replies.add(call("suggest_action", Map.of("action", "remove", "why", "It is dead.", "id", "abc")));
        replies.add(call("tune", Map.of("max_connections", 999999)));
        replies.add(message("Your call."));
        assistant.ask("remove it", null);
        await("answered", () -> "Your call.".equals(last().get("text")));
        assertEquals(List.of("tryOut[{maxConnections=3000}]"), calls);
    }

    @Test
    void checksAPublishedChecksum() throws Exception {
        connect();
        Files.writeString(temp.resolve("disk.iso"), "hello");
        TorrentView plain = FaultWatchTest.torrent("abc", Phase.SEEDING, 0, 0, 0);
        view = FaultWatchTest.session(false, new TorrentView("abc", "Disk", Phase.SEEDING, 1, 5, 5, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, null, null, temp.toString(), List.of(), List.of(), plain.extra()));
        files = List.of(new TorrentView.FileView(0, "disk.iso", 5, 5, true, false), new TorrentView.FileView(1, "../settings", 5, 5, true, false));
        replies.add(call("verify_checksum", Map.of("id", "abc", "file", 0, "checksum", "2CF24DBA5FB0A30E26E83B2AC5B9E29E1B161E5C1FA7425E73043362938B9824")));
        replies.add(message("It matches."));
        assistant.ask("check it", null);
        await("checked", () -> "It matches.".equals(last().get("text")));
        assertTrue(lastOutput().contains("\"matches\":true"), lastOutput());
        replies.add(call("verify_checksum", Map.of("id", "abc", "file", 1, "checksum", "2CF24DBA5FB0A30E26E83B2AC5B9E29E1B161E5C1FA7425E73043362938B9824")));
        replies.add(message("Cannot."));
        assistant.ask("and that one", null);
        await("refused", () -> "Cannot.".equals(last().get("text")));
        assertTrue(lastOutput().contains("outside"), lastOutput());
    }

    @Test
    void chatGptJokesAtMostOnceInTwentyMinutes() throws Exception {
        connect();
        shown.clear();
        requests.clear();
        replies.add(message("Boss, , that is my kind of cargo."));
        assistant.quip(new Banter.Joke(Banter.Topic.ADULT, "", "the app's joke"));
        assertEquals(List.of("Boss, that is my kind of cargo."), shown);
        assertEquals(1, requests.size());
        assertFalse(requests.getFirst().containsKey("tools"));
        assistant.quip(new Banter.Joke(Banter.Topic.MOVIE, "Film", "the app's joke"));
        assertEquals("the app's joke", shown.getLast());
        assertEquals(1, requests.size());
        config.set("ownJokeAt", Long.toString(System.currentTimeMillis() - 21 * 60_000));
        replies.add(message(""));
        assistant.quip(new Banter.Joke(Banter.Topic.MOVIE, "Film", "another of the app's"));
        assertEquals(2, requests.size());
        assertTrue(Json.write(requests.getLast()).contains("Film"));
        assertEquals("another of the app's", shown.getLast(), "an empty answer falls back");
        assertFalse(assistant.talk(true).contains("cargo"));
    }

    @Test
    void faultsAreToldWithoutASignIn() throws Exception {
        assistant.report(Fault.Kind.STALLED, "abc", "Ubuntu has stopped moving.");
        await("shown", () -> !notes().isEmpty());
        assertEquals("Ubuntu has stopped moving.", last().get("text"));
        assertEquals("app", last().get("from"));
        await("told", () -> shown.contains("Ubuntu has stopped moving."));
        assertFalse(assistant.talk().contains("Ubuntu"));
        assertTrue(requests.isEmpty());
    }

    @Test
    void aFaultLeavesOnlyItsDecisionOnScreen() throws Exception {
        connect();
        view = FaultWatchTest.session(false, FaultWatchTest.torrent("abc", Phase.DOWNLOADING, 0, 5, 0));
        replies.add(call("suggest_action", Map.of("action", "remove", "why", "Nobody has it.", "id", "abc")));
        replies.add(message("Nobody has this one any more. I put a button on screen."));
        assistant.report(Fault.Kind.STALLED, "abc", "Ubuntu has stopped moving.");
        await("card", () -> summary().contains("Nobody has it."));
        assertFalse(assistant.talk().contains("Nobody"));
        assertTrue(assistant.decide(((Double) Json.objects(last().get("cards")).getFirst().get("id")).intValue(), false));
        assertFalse(summary().contains("Nobody has it."));
        assertEquals(List.of(), calls);
        // The next question knows about it.
        assistant.ask("why?", null);
        await("remembered", () -> Json.write(requests.getLast().get("input")).contains("Nobody has this one"));
    }

    @Test
    void readsErrorsInTheStream() throws Exception {
        connect();
        replies.add("data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":\"subscription_sharing_usage_limit_exceeded\"}}}\n\n");
        assistant.ask("hello", null);
        await("limit", () -> last().get("text").toString().contains("usage limit"));
        assertTrue(summary().contains("\"limit\":true"));
        try {
            ChatGpt.read(new ByteArrayInputStream("data: {\"type\":\"response.output_text.delta\",\"delta\":\"Hi\"}\n\n".getBytes(StandardCharsets.UTF_8)));
            throw new AssertionError("half an answer was accepted");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("broke off"));
        }
    }

    private String summary() {
        Json j = new Json().object();
        assistant.summary(j);
        return j.endObject().toString();
    }

    // ---- The tuner and the voice's words ----

    @Test
    void tunerKeepsOnlyWhatHelps() {
        List<String> told = new ArrayList<>();
        Downloads downloads = (Downloads) Proxy.newProxyInstance(Downloads.class.getClassLoader(), new Class<?>[] {Downloads.class}, (p, method, args) -> method.getName().equals("view") ? view : null);
        Tuner tuner = new Tuner(downloads, config, told::add);
        view = FaultWatchTest.session(false, FaultWatchTest.torrent("abc", Phase.DOWNLOADING, 1e6, 50, 5));
        assertEquals(null, tuner.start(Map.of("maxConnections", "600"), 0));
        for (int t = 0; t <= 100; t++) tuner.tick(false, t);
        assertEquals("1500", Settings.get(config, "maxConnections"));
        assertEquals(null, tuner.start(Map.of("maxConnections", "600"), 200));
        view = FaultWatchTest.session(false, FaultWatchTest.torrent("abc", Phase.DOWNLOADING, 3e6, 50, 5));
        for (int t = 200; t <= 300; t++) tuner.tick(false, t);
        assertEquals("600", Settings.get(config, "maxConnections"));
        assertEquals(2, told.size());
    }

    @Test
    void speaksWithoutMarksAndNotForever() {
        assertEquals("It runs at 12 megabytes per second.", Voice.spoken("It runs at **12 MB/s**. https://example.com".replace(". https", ". https")));
        assertTrue(Voice.spoken("This is one sentence of many. ".repeat(40)).length() <= 421);
    }

    @Test
    void moreCommasAreALongerPause() {
        assertEquals(List.of(new Voice.Phrase("Heads up,", 200), new Voice.Phrase("Ubuntu 26.10 slowed down.", 480), new Voice.Phrase("Two people were sending,", 700), new Voice.Phrase("so I asked for more.", 480)),
                Voice.phrases("Heads up, Ubuntu 26.10 slowed down. Two people were sending, , , so I asked for more."));
        assertEquals(List.of(new Voice.Phrase("Hi, this is ByteHole.", 480)), Voice.phrases("Hi, this is ByteHole."));
        assertEquals(List.of(new Voice.Phrase("Ready?", 480), new Voice.Phrase("It is 1,200 megabytes.", 0)), Voice.phrases("Ready? It is 1,200 megabytes"));
        assertEquals("Two people, so I asked.", Assistant.onScreen("Two people,,, so I asked."));
    }

    @Test
    void cutsTheVoicesOwnSilenceAndAddsThePause() {
        byte[] sound = new byte[2000 * 2];
        for (int i = 800; i < 1000; i++) sound[2 * i] = 0x20;
        float[] out = Voice.trimmed(sound, 1000, 500);
        assertEquals(25 + 200 + 50 + 500, out.length);
        assertEquals(0.25f, out[25]);
    }
}
