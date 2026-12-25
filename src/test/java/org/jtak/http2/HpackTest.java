package org.jtak.http2;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Header blocks that break the rules of RFC 7541, and the table that lives across blocks. */
class HpackTest {
    private static final int LARGE_LIST = 1 << 16;
    private static final int DEFAULT_TABLE = 4096;
    private static final String FIELD_A_B = "4001610162";
    private static final String NEWEST_FIELD = "be";

    private static List<Hpack.Field> decode(Hpack.Decoder d, String hex) throws Hpack.HpackException {
        return d.decode(HexFormat.of().parseHex(hex));
    }

    @Test
    void brokenBlocksAreRefusedWithTheirReason() {
        for (String[] c : new String[][] {
                {"80", "index 0"},
                {NEWEST_FIELD, "index past the dynamic table"},
                {"ff", "truncated integer"},
                {"ffffffffffffffffff", "integer too large"},
                {"8220", "table size update after a header field"},
                {"3fe21f", "table size update above the limit"},
                {"40", "truncated string"},
                {"400561", "string past the end of the block"},
                {"4084ffffffff", "Huffman string contains EOS"},
                {"408118", "bad Huffman padding"},
                {"40821fff", "bad Huffman padding"}}) {
            Hpack.Decoder d = new Hpack.Decoder(DEFAULT_TABLE, LARGE_LIST);
            assertEquals(c[1], assertThrows(Hpack.HpackException.class, () -> decode(d, c[0]), c[0]).getMessage(), c[0]);
        }
    }

    @Test
    void theTableForgetsFieldsThatNoLongerFit() throws Exception {
        List<Hpack.Field> field = List.of(new Hpack.Field("a", "b"));
        Hpack.Decoder d = new Hpack.Decoder(100, LARGE_LIST);
        assertEquals(field, decode(d, FIELD_A_B));
        assertEquals(field, decode(d, NEWEST_FIELD));
        assertEquals(List.of(), decode(d, "20"));
        assertThrows(Hpack.HpackException.class, () -> decode(d, NEWEST_FIELD), "a field stayed in a table of size zero");

        assertEquals(field, decode(d, "3f45" + FIELD_A_B));
        String large = HexFormat.of().formatHex("x".repeat(80).getBytes(StandardCharsets.US_ASCII));
        assertEquals(80, decode(d, "40016150" + large).getFirst().value().length());
        assertThrows(Hpack.HpackException.class, () -> decode(d, NEWEST_FIELD), "a field larger than the table left older ones in it");
    }
}
