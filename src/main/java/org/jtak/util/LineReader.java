package org.jtak.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Reads a text file line by line, with memory from the budget for a long line until the next one is read. */
public final class LineReader implements AutoCloseable {
    private static final int BUFFER_BYTES = 64 << 10;

    private final InputStream in;
    private final MemoryBudget.Room room;
    private final byte[] buffer = new byte[BUFFER_BYTES];
    private final Turns turns = new Turns();
    private int start;
    private int end;

    public LineReader(InputStream in, MemoryBudget.Room room) {
        this.in = in;
        this.room = room;
    }

    /** The next line, where characters that cannot be decoded are replaced, or null at the end. */
    public String next() throws IOException {
        turns.next();
        room.holdOne(0);
        ByteArrayOutputStream line = null;
        long expected = MemoryBudget.SMALL_BYTES;
        while (start < end || fill()) {
            int stop = start;
            while (stop < end && buffer[stop] != '\n') {
                stop++;
            }
            boolean isWhole = stop < end;
            if (isWhole && line == null) {
                return take(stop);
            }
            line = line == null ? new ByteArrayOutputStream() : line;
            if (line.size() + stop - start > expected) {
                expected = 2L * (line.size() + stop - start);
                room.holdOne(expected);
            }
            line.write(buffer, start, stop - start);
            start = isWhole ? stop + 1 : stop;
            if (isWhole) {
                break;
            }
        }
        return line == null ? null : line.toString(StandardCharsets.UTF_8);
    }

    private String take(int stop) {
        String line = new String(buffer, start, stop - start, StandardCharsets.UTF_8);
        start = stop + 1;
        return line;
    }

    private boolean fill() throws IOException {
        start = 0;
        end = Math.max(0, in.read(buffer));
        return end > 0;
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}
