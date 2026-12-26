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
    void anArrayMayHoldNothingInAPlace() {
        assertEquals("[1,null,\"a\"]", Json.write(new Object[] {1, null, "a"}));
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

    @Test
    void nestingEndsAtTheLimit() {
        int deepest = 256;
        for (String[] pair : new String[][] {{"[", "]"}, {"{\"a\":", "}"}}) {
            String inside = pair[0].equals("[") ? "" : "{}";
            int levels = pair[0].equals("[") ? deepest : deepest - 1;
            Json.parse(pair[0].repeat(levels) + inside + pair[1].repeat(levels));
            assertThrows(Json.ParseException.class, () -> Json.parse(pair[0].repeat(levels + 1) + inside + pair[1].repeat(levels + 1)));
        }
        String manyInARow = "[" + "[],".repeat(2 * deepest) + "{\"a\":[1]}," + "{},".repeat(2 * deepest) + "{\"a\":1},".repeat(2 * deepest) + "[1],".repeat(2 * deepest) + "0]";
        assertEquals(8 * deepest + 2, ((List<?>) Json.parse(manyInARow)).size());
    }

    @Test
    void spacesMayStandBetweenEverything() {
        assertEquals(Map.of("a", 1L, "b", List.of(), "c", Map.of(), "d", List.of(0L, 9L)), Json.parse(" { \"a\" : 1 , \"b\" : [ ] , \"c\" : { } , \"d\" : [ 0 , 9 ] } "));
        assertEquals("AB", Json.parse("\"\\u0041\\u0042\""));
        assertEquals("\"\\u001f \"", Json.write("\u001f "));
    }

    @Test
    void prettyTextIsIndented() {
        String text = Json.pretty(Json.map("name", "x", "none", Map.of(), "list", List.of(1L, Json.map("deep", true)), "empty", List.of(), "left over"));
        assertEquals("{\n  \"name\": \"x\",\n  \"none\": {},\n  \"list\": [\n    1,\n    {\n      \"deep\": true\n    }\n  ],\n  \"empty\": []\n}\n", text);
        assertEquals("{\"a\":[1,{}],\"b\":2}", Json.write(Json.map("a", List.of(1L, Map.of()), "b", 2L)));
    }

    @Test
    void changesAreMergedIntoACopy() {
        Map<String, List<String>> resultsByObject = Map.of(
                "{\"a\":\"b\"}", List.of("{\"a\":\"c\"}", "{\"a\":\"c\"}", "{\"b\":\"c\"}", "{\"a\":\"b\",\"b\":\"c\"}", "{\"a\":null}", "{}", "{\"z\":null}", "{\"a\":\"b\"}"),
                "{\"a\":[\"b\"]}", List.of("{\"a\":\"c\"}", "{\"a\":\"c\"}", "{\"a\":[1]}", "{\"a\":[1]}"),
                "{\"a\":{\"b\":\"c\"}}", List.of("{\"a\":{\"b\":\"d\",\"c\":null}}", "{\"a\":{\"b\":\"d\"}}", "{\"a\":{\"b\":null}}", "{\"a\":{}}", "{\"a\":[1]}", "{\"a\":[1]}"),
                "{}", List.of("{\"a\":{\"bb\":{\"ccc\":null}}}", "{\"a\":{\"bb\":{}}}"));
        resultsByObject.forEach((text, cases) -> {
            Map<String, Object> object = Json.parseObject(text);
            for (int i = 0; i < cases.size(); i += 2) {
                assertEquals(cases.get(i + 1), Json.write(Json.merged(object, Json.parseObject(cases.get(i)))), text + " with " + cases.get(i));
            }
            assertEquals(text, Json.write(object));
        });
    }

    @Test
    void fieldsOfAnotherKindGiveTheDefault() {
        Map<String, Object> m = Json.map("number", 7.5, "text", " 12 ", "word", "x", "yes", " TRUE ", "no", "no", "on", true, "off", false, "map", Json.map("k", "v"), "list", Arrays.asList(Json.map("k", 1L), "x", null));
        assertEquals(List.of(7L, 12L, 3L, 3L, 3L), List.of(Json.num(m, "number", 3), Json.num(m, "text", 3), Json.num(m, "word", 3), Json.num(m, "none", 3), Json.num(m, "map", 3)));
        assertEquals(List.of(7.5, 12.0, 3.0, 3.0, 3.0), List.of(Json.dbl(m, "number", 3), Json.dbl(m, "text", 3), Json.dbl(m, "word", 3), Json.dbl(m, "none", 3), Json.dbl(m, "map", 3)));
        assertEquals(List.of(true, false, true, false, true, false), List.of(Json.bool(m, "yes", false), Json.bool(m, "no", true), Json.bool(m, "on", false), Json.bool(m, "off", true), Json.bool(m, "none", true), Json.bool(m, "none", false)));
        assertEquals("v", Json.obj(m, "map").get("k"));
        assertEquals(Map.of(), Json.obj(m, "text"));
        assertEquals(List.of(Map.of("k", 1L)), Json.objects(m, "list"));
        assertEquals(List.of(), Json.objects(m, "text"));
    }
}
