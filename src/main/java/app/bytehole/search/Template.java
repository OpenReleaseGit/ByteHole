package app.bytehole.search;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The part of Go's template language that site definitions use: variables, if, range, and a few functions. */
final class Template {
    private static final Pattern TOKEN = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"|`([^`]*)`|([()])|([^\\s()\"`]+)");

    private final Map<String, Object> values;

    private Template(Map<String, Object> values) { this.values = values; }

    /** Names in {@code values} have no leading dot, such as {@code Config.username}. Unknown names are empty. */
    static String fill(String text, Map<String, Object> values) {
        if (text == null || !text.contains("{{")) return text;
        List<String> parts = new ArrayList<>();     // text and actions in turn, starting with text
        int at = 0;
        while (true) {
            int open = text.indexOf("{{", at);
            if (open < 0) break;
            int close = text.indexOf("}}", open);
            if (close < 0) throw new IllegalArgumentException("a template is not closed: " + text);
            String before = text.substring(at, open), action = text.substring(open + 2, close);
            if (action.startsWith("- ")) { before = before.stripTrailing(); action = action.substring(1); }
            at = close + 2;
            if (action.endsWith(" -")) {
                action = action.substring(0, action.length() - 1);
                while (at < text.length() && Character.isWhitespace(text.charAt(at))) at++;
            }
            parts.add(before);
            parts.add(action.strip());
        }
        parts.add(text.substring(at));
        StringBuilder out = new StringBuilder();
        int end = new Template(new HashMap<>(values)).block(parts, 0, out, true);
        if (end < parts.size()) throw new IllegalArgumentException("a template has an extra {{ " + parts.get(end) + " }}");
        return out.toString();
    }

    /** Runs from the text at {@code at} to the end, or to the else or end that closes this block, and returns where that is. */
    private int block(List<String> parts, int at, StringBuilder out, boolean live) {
        while (true) {
            if (live) out.append(parts.get(at));
            if (++at >= parts.size()) return at;
            String action = parts.get(at);
            if (action.equals("end") || action.equals("else") || action.startsWith("else if ")) return at;
            if (action.startsWith("if ")) {
                at = branch(parts, at, action.substring(3), out, live);
            } else if (action.startsWith("range ")) {
                at = range(parts, at, action.substring(6), out, live);
            } else if (live && !action.startsWith("/*")) {
                out.append(text(value(action)));
            }
            at++;
        }
    }

    private int branch(List<String> parts, int at, String condition, StringBuilder out, boolean live) {
        boolean met = live && truth(value(condition));
        at = closed(parts, block(parts, at + 1, out, met));
        if (parts.get(at).startsWith("else if ")) return branch(parts, at, parts.get(at).substring(8), out, live && !met);
        if (parts.get(at).equals("else")) at = closed(parts, block(parts, at + 1, out, live && !met));
        return at;
    }

    private int range(List<String> parts, int at, String over, StringBuilder out, boolean live) {
        String index = null, item = null;
        int assign = over.indexOf(":=");
        if (assign > 0) {
            String[] names = over.substring(0, assign).split(",");
            item = names[names.length - 1].strip();
            if (names.length > 1) index = names[0].strip();
            over = over.substring(assign + 2);
        }
        List<?> list = live && value(over) instanceof List<?> l ? l : List.of();
        int end = closed(parts, block(parts, at + 1, out, false)), n = 0;
        for (Object each : list) {
            values.put("", each);
            if (item != null) values.put(item, each);
            if (index != null) values.put(index, String.valueOf(n++));
            block(parts, at + 1, out, true);
        }
        values.remove("");
        return end;
    }

    private static int closed(List<String> parts, int at) {
        if (at >= parts.size()) throw new IllegalArgumentException("a template block has no end");
        return at;
    }

    private Object value(String expression) {
        List<String[]> tokens = new ArrayList<>();
        Matcher m = TOKEN.matcher(expression);
        while (m.find()) {
            if (m.group(1) != null) tokens.add(new String[] {"text", m.group(1).replaceAll("\\\\([\"\\\\])", "$1")});
            else if (m.group(2) != null) tokens.add(new String[] {"text", m.group(2)});
            else tokens.add(new String[] {m.group(3) != null ? "paren" : "word", m.group()});
        }
        int[] at = {0};
        Object value = call(tokens, at);
        if (at[0] < tokens.size()) throw new IllegalArgumentException("a template is not understood: " + expression);
        return value;
    }

    private Object call(List<String[]> tokens, int[] at) {
        if (at[0] >= tokens.size()) throw new IllegalArgumentException("a template is empty");
        String[] first = tokens.get(at[0]);
        if (!first[0].equals("word") || first[1].startsWith(".") || first[1].startsWith("$") || first[1].matches("-?\\d+")) return term(tokens, at);
        at[0]++;
        List<Object> args = new ArrayList<>();
        while (at[0] < tokens.size() && !tokens.get(at[0])[1].equals(")")) args.add(term(tokens, at));
        int needed = switch (first[1]) { case "re_replace" -> 3; case "join", "eq", "ne" -> 2; default -> 1; };
        if (args.size() < needed) throw new IllegalArgumentException("a template gives " + first[1] + " too little");
        return switch (first[1]) {
            case "and" -> args.stream().filter(a -> !truth(a)).findFirst().orElse(args.getLast());
            case "or" -> args.stream().filter(Template::truth).findFirst().orElse(args.getLast());
            case "not" -> truth(args.getFirst()) ? "" : "true";
            case "eq" -> text(args.get(0)).equals(text(args.get(1))) ? "true" : "";
            case "ne" -> text(args.get(0)).equals(text(args.get(1))) ? "" : "true";
            case "join" -> args.get(0) instanceof List<?> l ? String.join(text(args.get(1)), l.stream().map(Template::text).toList()) : text(args.get(0));
            case "re_replace" -> text(args.get(0)).replaceAll(text(args.get(1)), text(args.get(2)));
            default -> throw new IllegalArgumentException("a template uses " + first[1] + ", which is not supported");
        };
    }

    private Object term(List<String[]> tokens, int[] at) {
        String[] token = tokens.get(at[0]++);
        if (token[0].equals("text")) return token[1];
        if (token[1].equals("(")) {
            Object value = call(tokens, at);
            if (at[0] >= tokens.size() || !tokens.get(at[0]++)[1].equals(")")) throw new IllegalArgumentException("a template is missing a )");
            return value;
        }
        if (token[1].startsWith(".")) return values.getOrDefault(token[1].substring(1), "");
        if (token[1].startsWith("$")) return values.getOrDefault(token[1], "");
        return token[1];
    }

    private static boolean truth(Object value) { return value instanceof List<?> l ? !l.isEmpty() : value != null && !value.toString().isEmpty(); }
    private static String text(Object value) { return value == null ? "" : value instanceof List<?> l ? String.join(",", l.stream().map(Template::text).toList()) : value.toString(); }
}
