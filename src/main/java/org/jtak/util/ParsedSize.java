package org.jtak.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** Estimates how much memory the parts of an XML or JSON document take once it is parsed, beside its text. */
public final class ParsedSize {
    private static final int OBJECT_BYTES = 64;
    private static final int MEMBER_BYTES = 160;
    private static final int LIST_BYTES = 32;
    private static final int LIST_VALUE_BYTES = 64;
    // The parts of a shorter document cannot take much.
    private static final int SHORT_DOCUMENT_BYTES = 1 << 10;
    private static final int FILE_PART_BYTES = 64 << 10;

    private ParsedSize() {
    }

    public static long of(byte[] document) {
        if (document.length < SHORT_DOCUMENT_BYTES) {
            return 0;
        }
        return sum(document, document.length);
    }

    /** The same for a document in a file, which is not kept in memory for this. */
    public static long of(Path document) throws IOException {
        long bytes = 0;
        try (InputStream in = Files.newInputStream(document)) {
            byte[] part = new byte[FILE_PART_BYTES];
            for (int size; (size = in.read(part)) > 0; ) {
                bytes += sum(part, size);
            }
        }
        return bytes;
    }

    private static long sum(byte[] characters, int size) {
        long bytes = 0;
        for (int index = 0; index < size; index++) {
            bytes += costOf(characters[index]);
        }
        return bytes;
    }

    // Every part of a document starts with one of these characters or ends the one before it.
    private static int costOf(byte character) {
        return switch (character) {
            case '<' -> Xml.ELEMENT_BYTES;
            case '=' -> Xml.ATTRIBUTE_BYTES;
            case '{' -> OBJECT_BYTES;
            case ':' -> MEMBER_BYTES;
            case '[' -> LIST_BYTES;
            case ',' -> LIST_VALUE_BYTES;
            default -> 0;
        };
    }
}
