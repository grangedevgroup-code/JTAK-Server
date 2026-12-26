package org.jtak.util;

import java.nio.charset.StandardCharsets;

/** Recognizes a picture by its first bytes. */
public final class ImageType {
    private static final int HEADER_BYTES = 12;
    private static final int WEBP_NAME_OFFSET = 8;

    private ImageType() {
    }

    /** The media type of a JPEG, PNG, GIF or WebP picture, or null for anything else. */
    public static String of(byte[] data) {
        String header = new String(data, 0, Math.min(data.length, HEADER_BYTES), StandardCharsets.ISO_8859_1);
        if (header.startsWith("\u00ff\u00d8")) {
            return "image/jpeg";
        }
        if (header.startsWith("\u0089PNG")) {
            return "image/png";
        }
        if (header.startsWith("GIF8")) {
            return "image/gif";
        }
        return header.startsWith("RIFF") && header.startsWith("WEBP", WEBP_NAME_OFFSET) ? "image/webp" : null;
    }
}
