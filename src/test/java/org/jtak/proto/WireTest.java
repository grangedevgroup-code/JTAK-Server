package org.jtak.proto;

import java.util.List;
import org.jtak.proto.Wire.Reader;
import org.jtak.proto.Wire.WireException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Damaged and cut-off protobuf data is refused, and every kind of field can be skipped. */
class WireTest {
    private static final int GROUP_START = 3;

    private static byte[] bytes(int... values) {
        byte[] out = new byte[values.length];
        for (int k = 0; k < values.length; k++) {
            out[k] = (byte) values[k];
        }
        return out;
    }

    private static int key(int field, int wireType) {
        return field << 3 | wireType;
    }

    private static Reader atFirstField(int... values) {
        Reader r = new Reader(bytes(values));
        assertTrue(r.next());
        return r;
    }

    private static void refused(String reason, Runnable read) {
        assertEquals(reason, assertThrows(WireException.class, read::run).getMessage());
    }

    @Test
    void damagedNumbersAreRefused() {
        refused("bad field number", () -> atFirstField(key(0, Wire.VARINT)));
        refused("truncated varint", () -> atFirstField(key(1, Wire.VARINT), 0x80).varint());
        refused("varint too long", () -> atFirstField(key(1, Wire.VARINT), 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff).varint());
        refused("truncated fixed64", () -> atFirstField(key(1, Wire.FIXED64), 1, 2, 3, 4, 5, 6, 7).fixed64());
        refused("truncated fixed32", () -> atFirstField(key(1, Wire.FIXED32), 1, 2, 3).fixed32());
    }

    @Test
    void lengthsPastTheEndAreRefused() {
        int[] hugeLength = {key(1, Wire.BYTES), 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0x01};
        for (int[] data : List.of(new int[] {key(1, Wire.BYTES), 3, 'a', 'b'}, hugeLength)) {
            refused("truncated length-delimited field", () -> atFirstField(data).bytes());
            refused("truncated sub-message", () -> atFirstField(data).sub());
        }
    }

    @Test
    void anInnerMessageCannotReadPastItsOwnEnd() {
        Reader inner = atFirstField(key(1, Wire.BYTES), 2, key(1, Wire.BYTES), 4, 's', 'e', 'c', 'r').sub();
        assertTrue(inner.next());
        refused("truncated length-delimited field", inner::bytes);
    }

    @Test
    void numbersOfEitherWidthAreRead() {
        int bits = Float.floatToIntBits(1.5f);
        assertEquals(1.5, atFirstField(key(1, Wire.FIXED32), bits, bits >> 8, bits >> 16, bits >> 24).dbl());
        assertEquals(-2, atFirstField(key(1, Wire.FIXED32), 0xfe, 0xff, 0xff, 0xff).fixed32());
        Reader whole = atFirstField(key(1, Wire.VARINT), 7);
        assertEquals(0, whole.dbl(), "a whole number in a field for decimals was not passed over");
        assertFalse(whole.next());
    }

    @Test
    void everyKindOfFieldIsSkipped() {
        Reader r = new Reader(bytes(key(1, Wire.VARINT), 0x96, 1, key(2, Wire.FIXED64), 1, 2, 3, 4, 5, 6, 7, 8, key(3, Wire.BYTES), 2, 'h', 'i',
                key(4, Wire.FIXED32), 1, 2, 3, 4, key(5, Wire.BYTES), 1, '!'));
        for (int field = 1; field <= 4; field++) {
            assertTrue(r.next());
            assertEquals(field, r.field);
            r.skip();
        }
        assertTrue(r.next());
        assertArrayEquals(bytes('!'), r.bytes());
        assertFalse(r.next());
        refused("unsupported wire type 3", () -> atFirstField(key(1, GROUP_START)).skip());
    }

    @Test
    void onlyEmptyValuesAreLeftOut() {
        assertEquals(0, new Wire.Writer().dbl(1, 0).str(1, "").str(1, null).msg(1, new Wire.Writer()).size());
        Reader minusZero = new Reader(new Wire.Writer().dbl(1, -0.0).toByteArray());
        assertTrue(minusZero.next());
        assertEquals(-0.0, minusZero.dbl());
        assertTrue(new Reader(new Wire.Writer().msg(1, new Wire.Writer().str(2, "a")).toByteArray()).next());
    }
}
