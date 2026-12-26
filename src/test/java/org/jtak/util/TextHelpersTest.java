package org.jtak.util;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The small helpers that clean and read short texts. */
class TextHelpersTest {
    private static String refused(Runnable read) {
        return assertThrows(IllegalArgumentException.class, read::run).getMessage();
    }

    @Test
    void endsAreTrimmed() {
        assertEquals("a/b", Trim.ends("//a/b/ ", "/ "));
        assertEquals("//a/b", Trim.end("//a/b//", "/"));
        assertEquals("", Trim.ends("///", "/"));
        assertEquals("", Trim.end("///", "/"));
        assertEquals("", Trim.ends(null, "/"));
        assertEquals("", Trim.end(null, "/"));
    }

    @Test
    void headersCarryOnlyPlainText() {
        assertEquals("a b~%7F%25%0A%C3%A9,", HeaderText.encode("a b~\u007f%\n\u00e9,", ""));
        assertEquals("a%2Cb", HeaderText.encode("a,b", ","));
    }

    @Test
    void textThatIsNotANumberIsNamed() {
        assertEquals(-7, Numbers.wholeNumber(" -7 "));
        assertEquals("\"7.5\" is not a whole number", refused(() -> Numbers.wholeNumber("7.5")));
        assertEquals("\"many\" is not a number", refused(() -> Numbers.decimal("many")));
        assertEquals("\"NaN\" is not a finite number", refused(() -> Numbers.decimal("NaN")));
    }

    @Test
    void textThatIsNotAPositionIsRefused() {
        assertEquals("enter an MGRS reference such as 18S UJ 23478 06483", refused(() -> Mgrs.parse("somewhere")));
        assertEquals(refused(() -> PositionText.parse("somewhere")), refused(() -> PositionText.parse("1".repeat(10_000))));
    }

    @Test
    void objectsWriteThemselvesAsJson() {
        Json.JsonWritable self = () -> List.of(1, "two");
        assertEquals("{\"a\":[1,\"two\"],\"b\":[true,null]}", Json.write(Json.map("a", self, "b", new Object[] {true, null})));
    }

    @Test
    void numbersAreShownRoundedAndPlain() {
        assertEquals(java.util.List.of(1.24, 1.0, -2.5), java.util.List.of(Numbers.round(1.2351, 2), Numbers.round(1.2351, 0), Numbers.round(-2.4999, 2)));
        assertEquals(List.of("7", "7.5", "-3", "999999999999999", "1.0E15"), java.util.stream.DoubleStream.of(7, 7.5, -3, 999_999_999_999_999.0, 1e15).mapToObj(Numbers::text).toList());
    }
}
