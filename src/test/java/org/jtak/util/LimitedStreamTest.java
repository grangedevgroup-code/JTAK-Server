package org.jtak.util;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LimitedStreamTest {
    private static final int LIMIT = 10;

    @Test
    void aStreamMayHoldExactlyItsLimit() throws IOException {
        assertEquals(LIMIT, new LimitedStream(new ByteArrayInputStream(new byte[LIMIT]), LIMIT).readAllBytes().length);
        InputStream single = new LimitedStream(new ByteArrayInputStream(new byte[] {7}), 1);
        assertEquals(7, single.read());
        assertEquals(-1, single.read());
    }

    @Test
    void oneByteMoreIsRefused() throws IOException {
        InputStream large = new LimitedStream(new ByteArrayInputStream(new byte[LIMIT + 1]), LIMIT);
        assertEquals("the file is larger than the limit", assertThrows(IOException.class, large::readAllBytes).getMessage());
        InputStream single = new LimitedStream(new ByteArrayInputStream(new byte[2]), 1);
        single.read();
        assertThrows(IOException.class, single::read);
    }
}
