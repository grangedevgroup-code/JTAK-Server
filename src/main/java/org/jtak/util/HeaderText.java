package org.jtak.util;

import java.nio.charset.StandardCharsets;

/** Writes any text into a header, which only takes printable ASCII. */
public final class HeaderText {
    private static final int FIRST_PRINTABLE = 0x20;
    private static final int LAST_PRINTABLE = 0x7e;

    private HeaderText() {
    }

    /** The text with percent signs, these separators and everything but printable ASCII percent-encoded as UTF-8. */
    public static String encode(String text, String separators) {
        StringBuilder out = new StringBuilder();
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            if (b >= FIRST_PRINTABLE && b <= LAST_PRINTABLE && b != '%' && separators.indexOf(b) < 0) {
                out.append((char) b);
            } else {
                out.append(String.format("%%%02X", b));
            }
        }
        return out.toString();
    }
}
