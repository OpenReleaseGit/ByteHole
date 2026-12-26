package app.bytehole.core;

/** Builds a JSON document one piece at a time, placing commas automatically, and reads documents back with {@link #parse}. */
public final class Json {
    private final StringBuilder out = new StringBuilder(4096);
    private boolean needComma;

    public Json object() { return open('{'); }
    public Json array() { return open('['); }
    public Json endObject() { return close('}'); }
    public Json endArray() { return close(']'); }

    public Json key(String name) {
        comma();
        quote(name);
        out.append(':');
        needComma = false;
        return this;
    }

    public Json value(String text) {
        comma();
        if (text == null) out.append("null");
        else quote(text);
        needComma = true;
        return this;
    }

    public Json value(double number) {
        comma();
        if (Double.isNaN(number) || Double.isInfinite(number)) out.append("null");
        else if (number == Math.rint(number) && Math.abs(number) < 1e15) out.append((long) number);
        else out.append(Math.round(number * 1000) / 1000.0);
        needComma = true;
        return this;
    }

    public Json value(boolean flag) {
        comma();
        out.append(flag);
        needComma = true;
        return this;
    }

    public Json put(String name, String text) { return key(name).value(text); }
    public Json put(String name, double number) { return key(name).value(number); }
    public Json put(String name, boolean flag) { return key(name).value(flag); }

    /** Writes what {@link #parse} returns: maps, lists, text, numbers, booleans and null. */
    public Json value(Object document) {
        switch (document) {
            case null -> value((String) null);
            case java.util.Map<?, ?> map -> {
                object();
                map.forEach((name, item) -> key(String.valueOf(name)).value(item));
                endObject();
            }
            case Iterable<?> list -> {
                array();
                list.forEach(this::value);
                endArray();
            }
            case Number number -> value(number.doubleValue());
            case Boolean flag -> value(flag.booleanValue());
            default -> value(document.toString());
        }
        return this;
    }

    public static String write(Object document) { return new Json().value(document).toString(); }

    @Override
    public String toString() { return out.toString(); }

    private Json open(char bracket) {
        comma();
        out.append(bracket);
        needComma = false;
        return this;
    }

    private Json close(char bracket) {
        out.append(bracket);
        needComma = true;
        return this;
    }

    private void comma() {
        if (needComma) out.append(',');
    }

    private void quote(String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        out.append('"');
    }

    /** Reads a document into maps, lists, strings, doubles, booleans and nulls. */
    public static Object parse(String text) {
        Reader reader = new Reader(text);
        Object value = reader.value(0);
        reader.space();
        if (reader.at < text.length()) throw reader.wrong();
        return value;
    }

    /** The document as a list of objects; anything else in it is left out. */
    @SuppressWarnings("unchecked")
    public static java.util.List<java.util.Map<String, Object>> objects(Object document) {
        if (!(document instanceof java.util.List<?> list)) return java.util.List.of();
        return list.stream().filter(java.util.Map.class::isInstance).map(o -> (java.util.Map<String, Object>) o).toList();
    }

    private static final class Reader {
        private static final int MAX_DEPTH = 64;
        final String text;
        int at;

        Reader(String text) { this.text = text; }

        IllegalArgumentException wrong() { return new IllegalArgumentException("Not valid JSON at character " + at); }

        void space() { while (at < text.length() && Character.isWhitespace(text.charAt(at))) at++; }

        char next() {
            if (at >= text.length()) throw wrong();
            return text.charAt(at++);
        }

        boolean take(char wanted) {
            space();
            if (at >= text.length() || text.charAt(at) != wanted) return false;
            at++;
            return true;
        }

        Object value(int depth) {
            if (depth > MAX_DEPTH) throw wrong();
            space();
            if (take('{')) {
                java.util.Map<String, Object> map = new java.util.LinkedHashMap<>();
                if (take('}')) return map;
                do {
                    if (!take('"')) throw wrong();
                    String name = string();
                    if (!take(':')) throw wrong();
                    map.put(name, value(depth + 1));
                } while (take(','));
                if (!take('}')) throw wrong();
                return map;
            }
            if (take('[')) {
                java.util.List<Object> list = new java.util.ArrayList<>();
                if (take(']')) return list;
                do list.add(value(depth + 1)); while (take(','));
                if (!take(']')) throw wrong();
                return list;
            }
            if (take('"')) return string();
            int start = at;
            while (at < text.length() && "+-.0123456789abcdefghijklmnopqrstuvwxyzE".indexOf(text.charAt(at)) >= 0) at++;
            String word = text.substring(start, at);
            return switch (word) {
                case "true" -> true;
                case "false" -> false;
                case "null" -> null;
                default -> {
                    try {
                        yield Double.parseDouble(word);
                    } catch (NumberFormatException e) {
                        throw wrong();
                    }
                }
            };
        }

        private String string() {
            StringBuilder out = new StringBuilder();
            for (char c; (c = next()) != '"'; ) {
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                char escaped = next();
                switch (escaped) {
                    case 'n' -> out.append('\n');
                    case 't' -> out.append('\t');
                    case 'r' -> out.append('\r');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'u' -> {
                        if (at + 4 > text.length()) throw wrong();
                        out.append((char) Integer.parseInt(text.substring(at, at += 4), 16));
                    }
                    default -> out.append(escaped);
                }
            }
            return out.toString();
        }
    }
}
