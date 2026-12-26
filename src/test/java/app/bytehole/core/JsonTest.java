package app.bytehole.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JsonTest {
    @Test
    void readsBackWhatItWrites() {
        String text = new Json().object().put("name", "a \"b\" \\ \n é").put("n", 12.5).put("on", true).key("list").array().value(1).value("x").endArray().endObject().toString();
        Map<?, ?> read = (Map<?, ?>) Json.parse(text);
        assertEquals("a \"b\" \\ \n é", read.get("name"));
        assertEquals(12.5, read.get("n"));
        assertEquals(true, read.get("on"));
        assertEquals(List.of(1.0, "x"), read.get("list"));
        assertNull(Json.parse(" null "));
        assertEquals("é", Json.parse("\"\\u00e9\""));
    }

    @Test
    void refusesBrokenText() {
        for (String bad : new String[] {"", "{", "[1,]", "{\"a\"}", "\"open", "1 2", "\"\\u12\"", "[".repeat(100_000)}) {
            assertThrows(IllegalArgumentException.class, () -> Json.parse(bad), bad.substring(0, Math.min(10, bad.length())));
        }
    }
}
