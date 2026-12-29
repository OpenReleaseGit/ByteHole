package app.bytehole.net;

import app.bytehole.core.Json;
import app.bytehole.net.Search.Result;
import app.bytehole.net.Search.Type;
import app.bytehole.search.Provider;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** AI models that their publishers share as torrents: the aitorrent collection on Hugging Face, and LlamaTor on GitHub. */
final class OpenModels {
    static final String FACE = "https://huggingface.co/";
    private static final String LLAMATOR = "https://raw.githubusercontent.com/Nondzu/LlamaTor/torrents/";
    private static final String HINTS = "ai model models llm gguf llama weights";
    private static final Pattern YEAR = Pattern.compile("^(20\\d\\d)-");

    private OpenModels() {}

    static Provider aitorrent() {
        String name = "Hugging Face aitorrent";
        return new ShelfProvider("aitorrent", name, "AI models shared as torrents", HINTS,
                () -> readFace(name, Web.get(FACE + "api/models?author=aitorrent&full=true").text()), null);
    }

    static Provider llamator() {
        String name = "LlamaTor";
        return new ShelfProvider("llamator", name, "AI models from Hugging Face, as torrents", HINTS,
                () -> readTree(name, Web.get("https://api.github.com/repos/Nondzu/LlamaTor/git/trees/torrents?recursive=1").text()), null);
    }

    /** Hugging Face's list of one publisher's models, each with the files it holds. */
    static List<Result> readFace(String source, String json) throws IOException {
        List<Result> results = new ArrayList<>();
        for (Map<String, Object> model : Json.objects(parse(json))) {
            String id = String.valueOf(model.get("id"));
            if (!id.matches("[\\w.-]+/[\\w.-]+") || !(model.get("siblings") instanceof List<?> files)) continue;
            Matcher year = YEAR.matcher(String.valueOf(model.get("lastModified")));
            int made = year.find() ? Integer.parseInt(year.group(1)) : 0;
            String license = "";
            if (model.get("tags") instanceof List<?> tags) {
                for (Object tag : tags) if (String.valueOf(tag).startsWith("license:")) license = String.valueOf(tag).substring(8);
            }
            for (Object each : files) {
                String file = each instanceof Map<?, ?> m ? String.valueOf(m.get("rfilename")) : "";
                if (!file.endsWith(".torrent")) continue;
                results.add(model(source, title(file), FACE + id + "/resolve/main/" + path(file), made, Search.number(model.get("downloads")), license, FACE + id));
            }
        }
        return results;
    }

    /** GitHub's list of the files in LlamaTor. They are named after the model's publisher and the model: {@code TheBloke_CodeLlama-13B-GGUF.torrent}. */
    static List<Result> readTree(String source, String json) throws IOException {
        List<Result> results = new ArrayList<>();
        if (!(parse(json) instanceof Map<?, ?> root)) return results;
        for (Map<String, Object> file : Json.objects(root.get("tree"))) {
            String at = String.valueOf(file.get("path"));
            if (!at.startsWith("torrents/") || !at.endsWith(".torrent")) continue;
            String name = title(at);
            int split = name.indexOf('_');
            String page = split > 0 && name.matches("[\\w.-]+") ? FACE + name.substring(0, split) + "/" + name.substring(split + 1) : "";
            results.add(model(source, split > 0 ? name.substring(split + 1) + " (" + name.substring(0, split) + ")" : name, LLAMATOR + path(at), 0, -1, "", page));
        }
        return results;
    }

    private static Result model(String source, String title, String link, int year, long downloads, String license, String page) {
        return new Result(title, -1, -1, -1, source, link, Type.DATA, "AI model", "AI model", year, downloads > 0 ? downloads : -1, license, "", page);
    }

    private static String title(String file) { return file.substring(file.lastIndexOf('/') + 1).replaceFirst("(\\.gguf)?\\.torrent$", ""); }

    private static String path(String file) { return Web.encode(file).replace("+", "%20").replace("%2F", "/"); }

    private static Object parse(String json) throws IOException {
        try {
            return Json.parse(json);
        } catch (IllegalArgumentException e) {
            throw new IOException("its list could not be read", e);
        }
    }
}
