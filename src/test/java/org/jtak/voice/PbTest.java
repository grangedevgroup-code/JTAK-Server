package org.jtak.voice;

import java.io.ByteArrayOutputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Reading voice messages that are cut off or lie about their length. */
class PbTest {
    private static final int TEXT_FIELD = 0x0a;

    private static byte[] bytes(int... values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int value : values) {
            out.write(value);
        }
        return out.toByteArray();
    }

    @Test
    void aTextWithAnImpossibleLengthIsRefused() {
        assertEquals("a", Pb.parse(bytes(TEXT_FIELD, 1, 'a')).str(1));
        for (byte[] damaged : List.of(bytes(TEXT_FIELD), bytes(TEXT_FIELD, 0x80), bytes(TEXT_FIELD, 2, 'a'),
                bytes(TEXT_FIELD, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 1, 'a'))) {
            assertNull(Pb.parse(damaged));
        }
    }
}
