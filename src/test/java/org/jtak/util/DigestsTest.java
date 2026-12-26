package org.jtak.util;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DigestsTest {
    // The published SHA-256 example for the text abc.
    private static final String ABC = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    // The key of the second example in RFC 4231.
    private static final byte[] KEY = "Jefe".getBytes(StandardCharsets.UTF_8);

    @Test
    void checksumsMatchThePublishedExample() {
        assertEquals(ABC, Digests.sha256Hex("abc"));
        assertEquals(ABC, Digests.sha256Hex("abc".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void aMissingAlgorithmIsNamed() {
        assertEquals("this Java installation has no ROT-13", assertThrows(IllegalStateException.class, () -> Digests.digest("ROT-13")).getMessage());
        assertEquals("this Java installation has no HmacROT", assertThrows(IllegalStateException.class, () -> Digests.hmac("HmacROT", KEY, KEY)).getMessage());
    }

    @Test
    void keyedChecksumsMatchThePublishedExample() {
        byte[] question = "what do ya want for nothing?".getBytes(StandardCharsets.UTF_8);
        assertEquals("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843", HexFormat.of().formatHex(Digests.hmacSha256(KEY, question)));
    }
}
