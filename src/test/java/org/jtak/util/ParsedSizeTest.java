package org.jtak.util;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ParsedSizeTest {
    private static final int PARTS = 50_000;

    private static byte[] list(String open, String part, String close) {
        return (open + part.repeat(PARTS) + close).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void noXmlDocumentTakesMoreThanTheEstimate() {
        for (String part : List.of("<a/>", "<a></a>", "<a b=''/>", "<a b='' c=''/>", "<a><b/></a>", "<link uid='1' point='47.1,-122.9,0' type='b-m-p-w'/>")) {
            byte[] document = list("<r>", part, "</r>");
            long needed = Xml.parse(document).memory();
            assertTrue(ParsedSize.of(document) >= needed, part + " needs " + needed + " but the estimate is " + ParsedSize.of(document));
        }
    }

    /** Measured, because nothing in the server counts parsed JSON. */
    @Test
    void noJsonDocumentTakesMoreThanTheEstimate() {
        for (String part : List.of("{},", "[],", "1,", "\"\",", "\"abcdefgh\",", "{\"a\":1},", "{\"a\":\"\",\"b\":{}},")) {
            byte[] document = list("[", part, "1]");
            String text = new String(document, StandardCharsets.UTF_8);
            long before = usedMemory();
            Object parsed = Json.parse(text);
            long needed = usedMemory() - before;
            assertEquals(PARTS + 1, ((List<?>) parsed).size());
            assertTrue(ParsedSize.of(document) + document.length >= needed, part + " needs " + needed + " but the estimate is " + ParsedSize.of(document));
        }
    }

    private static long usedMemory() {
        System.gc();
        return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
    }

    @Test
    void aFileIsEstimatedLikeItsContent(@TempDir Path folder) throws Exception {
        byte[] document = list("<r>", "<a b=''/>", "</r>");
        assertEquals(ParsedSize.of(document), ParsedSize.of(Files.write(folder.resolve("large.xml"), document)));
    }

    @Test
    void ordinaryDocumentsTakeNothingExtra() {
        assertEquals(0, ParsedSize.of("<event version='2.0' uid='a'/>".getBytes(StandardCharsets.UTF_8)));
        assertEquals(0, ParsedSize.of("x".repeat(PARTS).getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void anXmlDocumentWithTooManyPartsIsRefused() {
        String document = "<r>" + "<a b='c'/>".repeat(PARTS) + "</r>";
        long needed = (long) PARTS * (Xml.ELEMENT_BYTES + Xml.ATTRIBUTE_BYTES) + Xml.ELEMENT_BYTES;
        assertEquals(PARTS, Xml.parse(document, needed).children.size());
        Xml.XmlException refused = assertThrows(Xml.XmlException.class, () -> Xml.parse(document, needed - 1));
        assertEquals("it has more elements and attributes than fit into the memory of this server", refused.getMessage());
    }
}
