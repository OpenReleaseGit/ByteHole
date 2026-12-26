package app.bytehole.core;

/** Builds a JSON document one piece at a time. Commas are placed automatically. */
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
}
