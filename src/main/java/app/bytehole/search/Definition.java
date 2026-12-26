package app.bytehole.search;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;

/**
 * A site described in the YAML layout Jackett calls Cardigann. Only the layout is shared: this reader and the bundled
 * files were written for ByteHole, because Jackett's own are under the GPL.
 */
record Definition(String id, String name, String description, String type, String charset, double requestDelay, List<URI> links,
        List<Provider.Setting> settings, Map<String, String> categories, Map<String, Object> login, Map<String, Object> search, Map<String, Object> download) {

    private static final int LONGEST = 512 * 1024;

    URI link() { return links.getFirst(); }

    static Definition read(String yaml) throws IOException {
        if (yaml.length() > LONGEST) throw new IOException("the file is too large");
        Object document;
        try {
            // This reader only ever makes maps, lists and text, never objects named by the file.
            document = new Load(LoadSettings.builder().setAllowDuplicateKeys(false).setMaxAliasesForCollections(50).build()).loadFromString(yaml);
        } catch (YamlEngineException e) {
            throw new IOException("the file is not valid YAML", e);
        }
        Map<String, Object> top = map(document);
        String id = text(top.get("id")), name = text(top.get("name"));
        if (!id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,60}") || name.isBlank()) throw new IOException("the file has no usable id and name");
        List<URI> links = new ArrayList<>();
        for (Object each : list(top.get("links"))) {
            try {
                String raw = text(each).strip();
                if (raw.isEmpty()) continue;
                URI uri = URI.create(raw.endsWith("/") ? raw : raw + "/");
                if (uri.getHost() != null && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())) && !links.contains(uri)) {
                    links.add(uri);
                }
            } catch (IllegalArgumentException e) {
                // The next link may do.
            }
        }
        if (links.isEmpty()) throw new IOException("the file has no web address under links");
        Map<String, Object> search = map(top.get("search")), login = map(top.get("login")), rows = map(search.get("rows"));
        if (text(rows.get("selector")).isEmpty() || !map(search.get("fields")).containsKey("title")) throw new IOException("the file does not say where results and their titles are");
        if (login.containsKey("captcha")) throw new IOException("the site asks for a captcha to sign in, which ByteHole cannot answer");
        String method = text(login.getOrDefault("method", "form"));
        if (!List.of("form", "post", "get", "cookie").contains(method)) throw new IOException("the sign-in method " + method + " is not supported");

        Map<String, String> categories = new LinkedHashMap<>();
        Map<String, Object> caps = map(top.get("caps"));
        map(caps.get("categories")).forEach((k, v) -> categories.put(k, text(v)));
        for (Object each : list(caps.get("categorymappings"))) categories.put(text(map(each).get("id")), text(map(each).get("cat")));

        double delay;
        try {
            delay = Double.parseDouble(text(top.getOrDefault("requestDelay", "0")));
        } catch (NumberFormatException e) {
            throw new IOException("requestDelay is not a number");
        }
        return new Definition(id, name.strip(), text(top.get("description")), text(top.getOrDefault("type", "public")), text(top.getOrDefault("encoding", "UTF-8")),
                delay, List.copyOf(links), settings(top, login, method), categories, login, search, map(top.get("download")));
    }

    private static List<Provider.Setting> settings(Map<String, Object> top, Map<String, Object> login, String method) {
        List<Provider.Setting> settings = new ArrayList<>();
        for (Object each : list(top.get("settings"))) {
            Map<String, Object> s = map(each);
            String name = text(s.get("name"));
            String type = text(s.getOrDefault("type", "text"));
            if (type.startsWith("info_")) type = "info";
            boolean optional = "true".equalsIgnoreCase(text(s.get("optional"))) || name.equals("user_agent");
            List<String[]> options = new ArrayList<>();
            map(s.get("options")).forEach((value, label) -> options.add(new String[] {value, text(label)}));
            settings.add(new Provider.Setting(name, type, text(s.getOrDefault("label", s.get("name"))), text(s.get("default")), options, optional));
        }
        if (settings.isEmpty() && !login.isEmpty()) {
            if (method.equals("cookie")) {
                settings.add(new Provider.Setting("cookie", "password", "Cookie", "", List.of(), false));
                settings.add(new Provider.Setting("user_agent", "text", "User-Agent (optional)", "", List.of(), true));
            } else {
                settings.add(new Provider.Setting("username", "text", "User name", "", List.of(), false));
                settings.add(new Provider.Setting("password", "password", "Password", "", List.of(), false));
            }
        }
        return settings;
    }

    /** Never null, so that readers can look up parts that a file leaves out. Keys become text. */
    static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> m)) return Map.of();
        Map<String, Object> map = new LinkedHashMap<>();
        m.forEach((k, v) -> { if (v != null) map.put(String.valueOf(k), v); });
        return map;
    }

    /** A single value counts as a list of one. */
    static List<?> list(Object value) { return value == null ? List.of() : value instanceof List<?> l ? l : List.of(value); }

    static String text(Object value) { return value == null ? "" : value.toString(); }
}
