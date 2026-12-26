package org.jtak.util;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CsvTest {
    @Test
    void quotedFieldsKeepCommasQuotesAndLineBreaks() {
        assertEquals(List.of(List.of("a,b", "say \"hi\"", "two\nlines"), List.of("", "x", "")), Csv.parse("\"a,b\",\"say \"\"hi\"\"\",\"two\nlines\"\n\"\",x,\n"));
    }

    @Test
    void strayAndMissingQuotesAreKept() {
        assertEquals(List.of(List.of("5\" pipe", "a\"b\"")), Csv.parse("5\" pipe,a\"b\""));
        assertEquals(List.of(List.of("never closed\n")), Csv.parse("\"never closed\n"));
    }

    @Test
    void emptyTextHasNoRows() {
        assertEquals(List.of(), Csv.parse(""));
        assertEquals(List.of(List.of(""), List.of("")), Csv.parse("\n\"\""));
    }
}
