package org.jtak.util;

import java.nio.channels.ClosedChannelException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A file of lines stays readable after a line was cut off. */
class LineFileTest {
    @TempDir
    Path dir;

    private String after(String before, String... lines) throws Exception {
        Path file = dir.resolve("lines.txt");
        if (before == null) {
            Files.deleteIfExists(file);
        } else {
            Files.writeString(file, before);
        }
        try (LineFile out = new LineFile(file)) {
            for (String line : lines) {
                out.append(line);
            }
            out.force();
        }
        return Files.readString(file);
    }

    @Test
    void linesAreAddedAfterWhatIsThere() throws Exception {
        assertEquals("one\ntwo\n", after(null, "one", "two"));
        assertEquals("one\n", after("", "one"));
        assertEquals("zero\none\n", after("zero\n", "one"));
        assertEquals("\u00e9\n", after("", "\u00e9"));
    }

    @Test
    void aCutOffLineIsNotContinued() throws Exception {
        for (String cut : List.of("half", "one\nhal", "x")) {
            assertEquals(cut + "\none\ntwo\n", after(cut, "one", "two"));
        }
    }

    @Test
    void aClosedFileTakesNoMoreLines() throws Exception {
        LineFile out = new LineFile(dir.resolve("closed.txt"));
        out.close();
        assertThrows(ClosedChannelException.class, () -> out.append("late"));
        assertThrows(ClosedChannelException.class, out::force);
    }
}
