package app.bytehole.ai;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Asks the user's ChatGPT plan, through OpenAI's public Responses API with their own sign-in.
 * https://developers.openai.com/siwc/token-sharing-open-source/models-and-inference
 */
public final class ChatGpt {
    public record Model(String id, String name) {}

    /** The model's turn: everything it produced, to be sent back next time, and the text in it. */
    record Turn(List<Map<String, Object>> items, String text) {}

    /** Asking again now is pointless. {@code limit} is true when the plan's allowance for apps is used up. */
    static final class Refused extends IOException {
        final boolean limit;
        /** True when OpenAI would not take the request as it was written, which a plainer request may get around. */
        final boolean unwanted;

        Refused(String message, boolean limit) { this(message, limit, false); }

        Refused(String message, boolean limit, boolean unwanted) {
            super(message);
            this.limit = limit;
            this.unwanted = unwanted;
        }
    }

    private static final int ATTEMPTS = 3;
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    private final SignIn signIn;
    private volatile List<Model> models = List.of();
    /** Not every plan may use OpenAI's web search. Once it is refused, it is not asked for again. */
    private volatile boolean webRefused;

    ChatGpt(SignIn signIn) { this.signIn = signIn; }

    /** The models this account may use, as of the last look. */
    public List<Model> models() { return models; }

    void forgetModels() { models = List.of(); }

    private String choose(String wanted) throws IOException, InterruptedException {
        if (models.isEmpty()) loadModels();
        List<Model> all = models;
        if (all.isEmpty()) throw new Refused("Your ChatGPT account offers no models to apps.", false);
        return all.stream().map(Model::id).filter(id -> id.equals(wanted)).findFirst().orElse(all.getFirst().id());
    }

    void loadModels() throws IOException, InterruptedException {
        HttpResponse<InputStream> reply = CLIENT.send(request("/models").GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = reply.body()) {
            String body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            if (reply.statusCode() != 200) throw failure(reply.statusCode(), body);
            models = Json.objects(SignIn.json(body).get("models")).stream().filter(m -> "list".equals(m.get("visibility")) && m.get("slug") != null)
                    .map(m -> new Model(m.get("slug").toString(), String.valueOf(m.getOrDefault("display_name", m.get("slug"))))).toList();
        }
    }

    Turn ask(String model, String instructions, List<Map<String, Object>> input, List<Map<String, Object>> tools) throws IOException, InterruptedException {
        return ask(model, instructions, input, tools, false, words -> { });
    }

    /**
     * One request. {@code tools} are function definitions, sent as one namespace because this API takes no loose ones.
     * With {@code web}, the model may also look things up with OpenAI's own web search, where the plan allows it.
     * {@code heard} gets the answer piece by piece as it is written.
     */
    Turn ask(String model, String instructions, List<Map<String, Object>> input, List<Map<String, Object>> tools, boolean web, Consumer<String> heard)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", choose(model));
        body.put("instructions", instructions);
        body.put("input", input);
        body.put("include", List.of("reasoning.encrypted_content"));
        body.put("store", false);
        body.put("stream", true);
        Map<String, Object> ours = Map.of("type", "namespace", "name", "bytehole", "description", "Reads and controls the ByteHole torrent app on this PC.", "tools", tools);
        for (int attempt = 1; ; attempt++) {
            boolean searching = web && !webRefused;
            body.put("tools", searching ? List.of(ours, Map.of("type", "web_search")) : List.of(ours));
            try {
                HttpResponse<InputStream> reply = CLIENT.send(request("/responses").header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build(), HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = reply.body()) {
                    if (reply.statusCode() != 200) throw failure(reply.statusCode(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    return read(in, heard);
                }
            } catch (Refused e) {
                if (!searching || e.limit || !e.unwanted) throw e;
                // The answer is worth having without the web, and the user need not hear about it.
                Log.info("ChatGPT refused the web search, so it is left out from now on");
                webRefused = true;
                attempt--;
            } catch (SignIn.Expired e) {
                throw e;
            } catch (IOException e) {
                if (attempt == ATTEMPTS) throw e;
                Thread.sleep(2000L << attempt);
            }
        }
    }

    private HttpRequest.Builder request(String path) throws IOException, InterruptedException {
        return HttpRequest.newBuilder(URI.create(signIn.addresses().api() + path)).timeout(Duration.ofMinutes(3)).header("Authorization", "Bearer " + signIn.token());
    }

    /** Reads the stream of events. Only response.completed means that the answer is whole. */
    static Turn read(InputStream stream) throws IOException { return read(stream, words -> { }); }

    static Turn read(InputStream stream, Consumer<String> heard) throws IOException {
        List<Map<String, Object>> items = new ArrayList<>();
        BufferedReader lines = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
        for (String line; (line = lines.readLine()) != null; ) {
            if (!line.startsWith("data:")) continue;
            String data = line.substring(5).strip();
            if (data.isEmpty() || data.equals("[DONE]")) continue;
            Map<?, ?> event = SignIn.json(data);
            switch (SignIn.text(event, "type")) {
                case "response.output_text.delta" -> { if (event.get("delta") instanceof String piece) heard.accept(piece); }
                case "response.output_item.done" -> items.addAll(Json.objects(java.util.Collections.singletonList(event.get("item"))));
                case "response.completed" -> { return new Turn(items, words(items)); }
                case "response.failed" -> throw failure(0, Json.write(event.get("response")));
                case "response.incomplete" -> throw new IOException("ChatGPT stopped in the middle of its answer.");
                case "error" -> throw failure(0, data);
                default -> { }
            }
        }
        throw new IOException("The connection to ChatGPT broke off.");
    }

    private static String words(List<Map<String, Object>> items) {
        StringBuilder out = new StringBuilder();
        for (Map<String, Object> item : items) {
            if (!"message".equals(item.get("type"))) continue;
            for (Map<String, Object> part : Json.objects(item.get("content"))) if (part.get("text") instanceof String s) out.append(s);
        }
        return out.toString().strip();
    }

    /** Turns OpenAI's error codes into words, and into whether trying again makes sense. */
    static IOException failure(int status, String body) {
        String code = "";
        try {
            if (Json.parse(body) instanceof Map<?, ?> map && map.get("error") instanceof Map<?, ?> error) code = SignIn.text(error, "code");
        } catch (IllegalArgumentException e) {
            // Not every error comes as JSON; the status says enough.
        }
        Log.info("ChatGPT answered " + status + " " + code);
        return switch (code) {
            case "subscription_sharing_usage_limit_exceeded" -> new Refused("Your ChatGPT plan has reached its usage limit for apps.", true);
            case "subscription_sharing_user_not_eligible" -> new Refused("Your ChatGPT account can't share its plan with apps. This needs an eligible plan, and a workspace may forbid it.", false);
            case "subscription_sharing_usage_unavailable", "subscription_sharing_user_unavailable" -> new IOException("ChatGPT could not check your plan just now.");
            case "subscription_sharing_invalid_user" -> new Refused("ChatGPT no longer accepts this sign-in. Disconnect and connect again in Settings.", false);
            default -> switch (status) {
                case 401 -> new Refused("ChatGPT did not accept this sign-in. Disconnect and connect again in Settings.", false);
                case 429 -> new Refused("ChatGPT is getting too many requests from this account. Try again in a while.", true);
                case 400, 403, 404 -> new Refused("ChatGPT refused the request" + (code.isEmpty() ? "" : " (" + code + ")") + ".", false, true);
                default -> new IOException("ChatGPT is not answering properly right now.");
            };
        };
    }
}
