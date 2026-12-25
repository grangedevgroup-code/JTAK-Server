package org.jtak.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** The JSON reader and writer. */
class JsonTest {
    private static final int TOO_DEEP = 100_000;

    @Test
    void everyKindOfValueIsRead() {
        assertEquals(Map.of("text", "a\"\\/\b\f\n\r\t\u00e9", "list", List.of(1L, -2L, 1.5, 1e3), "yes", true, "no", false, "empty", Map.of()),
                Json.parse(" {\"text\":\"a\\\"\\\\\\/\\b\\f\\n\\r\\t\\u00e9\",\"list\":[ 1 , -2,1.5,1e3 ],\r\n\"yes\":true,\"no\":false,\"empty\":{}}\t"));
        assertEquals(1e20, Json.parse("100000000000000000000"));
        assertEquals(Arrays.asList(null, List.of()), Json.parse("[null,[]]"));
    }

    @Test
    void brokenTextIsRefused() {
        for (String text : List.of("", "{", "[", "[1", "[1 2]", "{\"a\"}", "{\"a\":1", "{\"a\":1 \"b\"}", "{a:1}", "\"open", "\"\\", "\"\\x\"", "\"\\u12\"", "\"\\u12zz\"",
                "\"\\u+123\"", "\"\\u-001\"", "\"\u0001\"", "tru", "nul", "-", "1.2.3", "1 2", "?", "[".repeat(TOO_DEEP), "{\"a\":".repeat(TOO_DEEP))) {
            Json.ParseException e = assertThrows(Json.ParseException.class, () -> Json.parse(text), text.substring(0, Math.min(text.length(), 20)));
            assertTrue(e.getMessage().contains("at offset"), e.getMessage());
        }
        assertThrows(Json.ParseException.class, () -> Json.parseObject("[1]"));
    }

    @Test
    void whatIsWrittenReadsBackTheSame() {
        Map<String, Object> value = Json.map("text", "quote \" slash \\ lines \n\r\t\u2028\u2029 bell \u0007", "numbers", List.of(1L, 0.25), "nothing", null);
        assertEquals(value, Json.parse(Json.write(value)));
        assertEquals("[1.5,null,null]", Json.write(List.of(1.5f, Float.NaN, Double.POSITIVE_INFINITY)));
        assertEquals("[\"PT1S\"]", Json.write(List.of(java.time.Duration.ofSeconds(1))));
    }

    @Test
    void fieldsWrittenAsTextAreStillRead() {
        Map<String, Object> m = Json.map("number", " 2.5 ", "word", "many", "flag", " TRUE ", "list", "a, ,b", "mixed", Arrays.asList("a", null, 3L));
        assertEquals(2.5, Json.dbl(m, "number", 0));
        assertEquals(7, Json.dbl(m, "word", 7));
        assertEquals(7, Json.dbl(m, "missing", 7));
        assertTrue(Json.bool(m, "flag", false));
        assertTrue(Json.bool(m, "missing", true));
        assertEquals(List.of("a", "b"), Json.strings(m, "list"));
        assertEquals(List.of("a", "3"), Json.strings(m, "mixed"));
        assertEquals(Map.of(), Json.obj(m, "word"));
    }
}
