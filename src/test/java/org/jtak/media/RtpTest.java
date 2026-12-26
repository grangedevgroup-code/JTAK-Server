package org.jtak.media;

import java.nio.ByteBuffer;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Reading media packets with every optional part. */
class RtpTest {
    private static final int VERSION_2 = 0x80;
    private static final int PADDING = 0x20;
    private static final int EXTENSION = 0x10;

    private static byte[] packet(int flags, byte... rest) {
        return ByteBuffer.allocate(12 + rest.length).put((byte) (VERSION_2 | flags)).put((byte) (0x80 | 96)).putShort((short) 7)
                .putInt(9000).putInt(0xfffffff0).put(rest).array();
    }

    @Test
    void sourcesExtensionsAndPaddingAreLeftOutOfTheMedia() {
        byte[] media = {1, 2, 3};
        Rtp.Parsed plain = Rtp.parse(packet(0, media));
        assertArrayEquals(media, plain.payload());
        assertEquals(new Rtp.Header(true, 96, 7, 9000, 0xfffffff0L), plain.header());
        assertArrayEquals(media, Rtp.parse(packet(1, (byte) 9, (byte) 9, (byte) 9, (byte) 9, (byte) 1, (byte) 2, (byte) 3)).payload());
        assertArrayEquals(media, Rtp.parse(packet(EXTENSION, new byte[] {0, 0, 0, 1, 9, 9, 9, 9, 1, 2, 3})).payload());
        assertArrayEquals(media, Rtp.parse(packet(PADDING, new byte[] {1, 2, 3, 0, 2})).payload());
    }

    @Test
    void cutPacketsAreRefused() {
        assertNull(Rtp.parse(new byte[11]));
        assertNull(Rtp.parse(new byte[20]), "a packet of another version was read");
        assertNull(Rtp.parse(packet(2, new byte[4])), "a source list was read past the end");
        assertNull(Rtp.parse(packet(EXTENSION, new byte[3])), "half an extension header was read");
        assertNull(Rtp.parse(packet(EXTENSION, new byte[] {0, 0, 0, 2, 9, 9, 9, 9})), "an extension was read past the end");
        assertNull(Rtp.parse(packet(PADDING, new byte[] {1, 0})), "padding of no bytes was accepted");
        assertNull(Rtp.parse(packet(PADDING, new byte[] {1, 9})), "padding longer than the media was accepted");
    }
}
