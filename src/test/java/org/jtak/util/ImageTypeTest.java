package org.jtak.util;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Pictures are known by their first bytes, however short the data is. */
class ImageTypeTest {
    private static byte[] bytes(String latin1) {
        return latin1.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void eachPictureKindIsRecognized() {
        Map.of("\u00ff\u00d8\u00ff", "image/jpeg", "\u0089PNG\r\n", "image/png", "GIF89a", "image/gif", "RIFF\0\0\0\0WEBPVP8 ", "image/webp")
                .forEach((start, type) -> assertEquals(type, ImageType.of(bytes(start))));
    }

    @Test
    void anythingElseIsNotAPicture() {
        for (String other : new String[] {"", "\u00ff", "\u0089PN", "GIF", "RIFF", "RIFF\0\0\0\0WAVEfmt ", "<svg/>", "\0\0\0\0\0\0\0\0WEBP"}) {
            assertNull(ImageType.of(bytes(other)), other);
        }
    }
}
