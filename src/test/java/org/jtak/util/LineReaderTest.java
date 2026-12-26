package org.jtak.util;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Text read line by line, however long a line is. */
class LineReaderTest {
    private static final int LONG_CHARS = 200_000;

    private static List<String> lines(String text, MemoryBudget.Room room) throws IOException {
        List<String> out = new ArrayList<>();
        try (LineReader reader = new LineReader(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), room)) {
            for (String line = reader.next(); line != null; line = reader.next()) {
                out.add(line);
            }
        }
        return out;
    }

    @Test
    void everyLineComesOnceWhereverTheBufferEnds() throws Exception {
        assertEquals(List.of(), lines("", MemoryBudget.UNLIMITED));
        assertEquals(List.of("one", "", "last"), lines("one\n\nlast", MemoryBudget.UNLIMITED));
        for (int length = (64 << 10) - 3; length <= (64 << 10) + 2; length++) {
            String filler = "é" + "x".repeat(length - 2);
            assertEquals(List.of(filler, "after", ""), lines(filler + "\nafter\n\n", MemoryBudget.UNLIMITED), "a line of " + length + " bytes");
        }
        try (LineReader damaged = new LineReader(new ByteArrayInputStream(new byte[] {(byte) 0xff, 'x'}), MemoryBudget.UNLIMITED)) {
            assertEquals("\ufffdx", damaged.next());
        }
    }

    @Test
    void onlyALongLineAsksForMemoryUntilTheNextOneIsRead() throws Exception {
        List<Long> asked = new ArrayList<>();
        String text = "x".repeat(LONG_CHARS);
        assertEquals(List.of("a", text, "b"), lines("a\n" + text + "\nb\n", asked::add));
        assertTrue(asked.stream().max(Long::compare).orElseThrow() >= 6L * LONG_CHARS, "the long line asked for " + asked);
        assertEquals(0, asked.getLast());
        assertThrows(IOException.class, () -> lines(text, bytes -> {
            if (bytes > 0) {
                throw new IOException("no memory");
            }
        }));
    }
}
