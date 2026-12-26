package org.jtak.cot;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jtak.cot.StreamReader.Frame;
import org.jtak.cot.StreamReader.TooLargeException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Messages are found however the network cuts them up, and damaged ones end the connection. */
class StreamReaderTest {
    private static final int LIMIT = 100_000;
    private static final int FIRST_BUFFER = 16 * 1024;

    /** An announced size costs an attacker nothing, so only what arrived may take memory. */
    @Test
    void memoryIsOnlyTakenForWhatArrivedAndOnlyUntilTheNextMessage() throws Exception {
        List<Long> asked = new ArrayList<>();
        byte[] large = frame(message(LIMIT));
        assertNull(new StreamReader(new ByteArrayInputStream(large, 0, 10), LIMIT, asked::add).next());
        assertEquals(List.of(), asked);
        InputStream small = new SequenceInputStream(new ByteArrayInputStream(frame(message(10))), new ByteArrayInputStream(frame(message(10))));
        StreamReader reader = new StreamReader(new SequenceInputStream(new ByteArrayInputStream(large), small), LIMIT, asked::add);
        assertEquals(LIMIT, reader.next().data().length);
        assertTrue(asked.getLast() >= 3L * LIMIT, "the reader asked for " + asked);
        assertEquals(10, reader.next().data().length);
        assertEquals(0, asked.getLast());
        int before = asked.size();
        assertEquals(10, reader.next().data().length);
        assertEquals(before, asked.size(), "small messages need no memory of their own");
    }

    /** A tiny element takes far more memory than the few bytes it is sent as. */
    @Test
    void aMessageOfManyPartsHoldsMemoryForThemUntilTheNextOne() throws Exception {
        byte[] dense = ("<event uid='a'>" + "<a/>".repeat(2000) + "</event>").getBytes(StandardCharsets.UTF_8);
        byte[] both = Arrays.copyOf(dense, 2 * dense.length);
        System.arraycopy(dense, 0, both, dense.length, dense.length);
        List<Long> asked = new ArrayList<>();
        StreamReader reader = new StreamReader(new ByteArrayInputStream(both), LIMIT, asked::add);
        for (int message = 1; message <= 2; message++) {
            byte[] data = reader.next().data();
            assertArrayEquals(dense, data);
            assertTrue(asked.getLast() >= CotEvent.parse("<event uid='a' type='t'><detail>" + "<a/>".repeat(2000) + "</detail></event>").detail.memory(), "asked for " + asked);
        }
        assertNull(reader.next());
        assertEquals(0, asked.getLast());
    }

    @Test
    void theConnectionEndsWhenThereIsNoMemoryForAMessage() {
        StreamReader reader = new StreamReader(new ByteArrayInputStream(frame(message(LIMIT))), LIMIT, bytes -> {
            throw new IOException("no memory");
        });
        assertEquals("no memory", assertThrows(IOException.class, reader::next).getMessage());
    }

    // Hands out at most this many bytes per read, as a slow connection does.
    private static InputStream inPieces(byte[] data, int most) {
        return new ByteArrayInputStream(data) {
            @Override
            public synchronized int read(byte[] b, int off, int length) {
                return super.read(b, off, Math.min(length, most));
            }
        };
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    private static byte[] frame(byte[] message) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(StreamReader.MAGIC);
        int left = message.length;
        for (; left > 0x7f; left >>>= 7) {
            out.write(left & 0x7f | 0x80);
        }
        out.write(left);
        out.writeBytes(message);
        return out.toByteArray();
    }

    private static byte[] message(int size) {
        byte[] out = new byte[size];
        Arrays.fill(out, (byte) 'm');
        return out;
    }

    private static StreamReader binary(byte[] data, int most) {
        StreamReader r = new StreamReader(inPieces(data, most), LIMIT);
        r.useProtobuf();
        return r;
    }

    @Test
    void binaryMessagesAreFoundWhereverTheyAreCut() throws IOException {
        byte[] first = message(300);
        byte[] second = message(FIRST_BUFFER * 3);
        byte[] stray = {1, 2, 3};
        for (int most : new int[] {1, 2, 7, 1000, LIMIT}) {
            StreamReader r = binary(join(stray, frame(first), stray, frame(second)), most);
            assertArrayEquals(first, r.next().data(), most + " bytes at a time");
            Frame large = r.next();
            assertArrayEquals(second, large.data(), most + " bytes at a time");
            assertTrue(large.protobuf());
            assertNull(r.next());
        }
    }

    @Test
    void textMessagesAreFoundWhereverTheyAreCut() throws IOException {
        String event = "<event uid=\"a>b\" type='a-f'><detail/></event>";
        String empty = "<event uid=\"c\"/>";
        for (int most = 1; most < event.length(); most++) {
            StreamReader r = new StreamReader(inPieces(("noise" + event + empty).getBytes(StandardCharsets.UTF_8), most), LIMIT);
            assertEquals(event, new String(r.next().data(), StandardCharsets.UTF_8));
            assertEquals(empty, new String(r.next().data(), StandardCharsets.UTF_8));
            assertNull(r.next());
        }
    }

    @Test
    void strayBytesDoNotCountTowardsTheSizeOfAMessage() throws IOException {
        byte[] largest = message(LIMIT);
        for (int most : new int[] {1000, FIRST_BUFFER, LIMIT}) {
            assertArrayEquals(largest, binary(join(message(FIRST_BUFFER - 10), frame(largest)), most).next().data(), most + " bytes at a time");
        }
    }

    @Test
    void messagesOverTheLimitAreRefused() {
        assertThrows(TooLargeException.class, () -> binary(frame(message(LIMIT + 1)), LIMIT).next());
        byte[] endless = join("<event uid=\"".getBytes(StandardCharsets.UTF_8), message(LIMIT));
        byte[] unfinished = join("<event>".getBytes(StandardCharsets.UTF_8), message(LIMIT));
        for (byte[] data : new byte[][] {endless, unfinished}) {
            assertThrows(TooLargeException.class, () -> new StreamReader(inPieces(data, LIMIT), LIMIT).next());
        }
    }

    @Test
    void aLengthOfSevenBytesIsRefused() {
        byte[] sevenBytes = {(byte) StreamReader.MAGIC, (byte) 0x81, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0, 'x'};
        assertEquals("bad TAK protocol frame length", assertThrows(IOException.class, () -> binary(sevenBytes, LIMIT).next()).getMessage());
    }

    @Test
    void aConnectionThatEndsInsideAMessageGivesNothing() throws IOException {
        byte[] whole = frame(message(200));
        for (int length = 0; length < whole.length; length++) {
            assertNull(binary(Arrays.copyOf(whole, length), LIMIT).next(), "a message cut to " + length + " bytes was accepted");
        }
    }

    @Test
    void aStreamThatKeepsReturningNothingIsEnded() {
        InputStream silent = new InputStream() {
            @Override
            public int read() {
                return 0;
            }

            @Override
            public int read(byte[] b, int off, int length) {
                return 0;
            }
        };
        assertThrows(EOFException.class, () -> new StreamReader(silent, LIMIT).next());
    }

    /** Looking again at everything that came so far would take minutes for a message this long. */
    @Test
    void aLongMessageInSmallPiecesIsReadOnlyOnce() {
        int size = 2_000_000;
        for (String text : java.util.List.of("<event uid=\"" + "x".repeat(size) + "\"/>", "<event uid=\"a\">" + "x".repeat(size) + "</event>")) {
            byte[] data = text.getBytes(StandardCharsets.US_ASCII);
            StreamReader reader = new StreamReader(inPieces(data, 16), 2 * size);
            Frame got = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), reader::next);
            assertEquals(data.length, got.data().length);
        }
    }

    @Test
    void anXmlEventWithoutAnEndIsRefusedAtTheLimit() {
        byte[] endless = ("<event uid=\"" + "x".repeat(LIMIT + FIRST_BUFFER)).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        StreamReader reader = new StreamReader(inPieces(endless, 1000), LIMIT);
        assertThrows(StreamReader.TooLargeException.class, reader::next);
    }

    private static byte[] event(int size) {
        String start = "<event uid=\"a\">";
        String end = "</event>";
        return (start + "x".repeat(size - start.length() - end.length()) + end).getBytes(StandardCharsets.US_ASCII);
    }

    @Test
    void aMessageOfExactlyTheLimitIsAccepted() throws IOException {
        for (int most : new int[] {1000, FIRST_BUFFER, LIMIT + FIRST_BUFFER}) {
            StreamReader r = new StreamReader(inPieces(join(message(300), event(LIMIT), event(50)), most), LIMIT);
            assertEquals(LIMIT, r.next().data().length);
            assertEquals(50, r.next().data().length);
            StreamReader tooLarge = new StreamReader(inPieces(event(LIMIT + 1), most), LIMIT);
            assertThrows(TooLargeException.class, tooLarge::next, most + " bytes at a time");
            assertArrayEquals(message(LIMIT), binary(frame(message(LIMIT)), most).next().data());
        }
    }

    /** The marks of one message must not count for the next one. */
    @Test
    void manyMessagesInARowAreFound() throws IOException {
        String[] events = {"<event uid='it is \"a\"'>one</event>", "<event a='>'/>", "<event>" + "y".repeat(500) + "</event>", "<event/>", "<event uid=\"b\">two</event>"};
        byte[] all = String.join("", events).repeat(3).getBytes(StandardCharsets.US_ASCII);
        for (int most : new int[] {1, 5, 64, all.length}) {
            StreamReader r = new StreamReader(inPieces(all, most), LIMIT);
            for (int k = 0; k < 3 * events.length; k++) {
                assertEquals(events[k % events.length], new String(r.next().data(), StandardCharsets.US_ASCII), most + " bytes at a time");
            }
            assertNull(r.next());
        }
    }

    @Test
    void aBinaryMessageAmongTextIsRecognized() throws IOException {
        StreamReader r = new StreamReader(inPieces(join(event(40), frame(message(5)), event(41)), LIMIT), LIMIT);
        assertEquals("40 false", describe(r.next()));
        assertEquals("5 true", describe(r.next()));
        assertEquals("41 false", describe(r.next()));
        assertTrue(!r.isProtobuf());
        r.useProtobuf();
        assertTrue(r.isProtobuf());
        assertNull(new StreamReader(new ByteArrayInputStream(new byte[0]), LIMIT).next());
    }

    private static String describe(Frame frame) {
        return frame.data().length + " " + frame.protobuf();
    }

    @Test
    void aLengthOfSixBytesIsReadAndMeasured() {
        byte[] sixBytes = {(byte) StreamReader.MAGIC, (byte) 0x81, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 1, 'x'};
        assertThrows(TooLargeException.class, () -> binary(sixBytes, LIMIT).next());
    }
}
