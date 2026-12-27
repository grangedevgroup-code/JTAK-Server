package org.jtak.http2;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jtak.util.HeldMemory;
import org.jtak.util.Interruptible;
import org.jtak.util.KeptLog;
import org.jtak.util.MemoryBudget;
import org.jtak.util.TlsPair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Talks to one side of an HTTP/2 connection in raw frames, the way a broken or hostile peer would. */
@Timeout(60)
class Http2FramesTest {
    private static final int TIMEOUT_MS = 10_000;
    private static final int MANY_STREAMS = 256;
    private static final byte[] NOTHING = new byte[0];
    private static final List<Hpack.Field> REQUEST_FIELDS = List.of(new Hpack.Field(":method", "POST"), new Hpack.Field(":path", "/x"));
    private static final byte[] REQUEST = Hpack.encode(REQUEST_FIELDS);
    private static final int MIB = 1 << 20;
    private static final int WINDOW_MIB = 16;
    // Credit goes back once a quarter of the window is used up.
    private static final int GIVEN_BACK_MIB = 5;
    private static final int HALF_A_MIB = 512 << 10;
    private static final int INITIAL_WINDOW_SETTING = 4;
    // The token of a partner with a long name and many groups.
    private static final int LONG_TOKEN_CHARS = 8000;

    private record Frame(int type, int flags, int stream, byte[] data) {
        int number(int at) {
            return ByteBuffer.wrap(data).getInt(at);
        }
    }

    /** The test's end of the connection. */
    private static final class Peer implements AutoCloseable {
        final Socket socket;
        final DataInputStream in;

        Peer(Socket socket) throws IOException {
            this.socket = socket;
            socket.setSoTimeout(TIMEOUT_MS);
            this.in = new DataInputStream(socket.getInputStream());
        }

        void send(int type, int flags, int stream, byte[] data) throws IOException {
            socket.getOutputStream().write(ByteBuffer.allocate(9 + data.length).putInt(data.length << 8 | type).put((byte) flags).putInt(stream).put(data).array());
        }

        Frame read() throws IOException {
            int start = in.readInt();
            int flags = in.readUnsignedByte();
            int stream = in.readInt();
            return new Frame(start & 0xff, flags, stream, in.readNBytes(start >>> 8));
        }

        /** Reads up to the next frame of a kind. */
        Frame next(int type) throws IOException {
            Frame f = read();
            while (f.type != type) {
                f = read();
            }
            return f;
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static Socket[] pair() throws IOException {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Socket near = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
            return new Socket[] {near, listener.accept()};
        }
    }

    private static Peer clientOf(Http2.Handler handler) throws IOException {
        Socket[] ends = pair();
        Thread.ofVirtual().start(() -> {
            try {
                Http2.serve(ends[1], handler);
            } catch (IOException e) {
                assertTrue(ends[1].isClosed(), "a failed connection stayed open");
            }
        });
        ends[0].getOutputStream().write(Http2.PREFACE);
        return new Peer(ends[0]);
    }

    private static byte[] bytes(int... values) {
        byte[] b = new byte[values.length];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) values[i];
        }
        return b;
    }

    private static byte[] number(int v) {
        return ByteBuffer.allocate(4).putInt(v).array();
    }

    private static byte[] setting(int id, int value) {
        return ByteBuffer.allocate(6).putShort((short) id).putInt(value).array();
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            all.writeBytes(p);
        }
        return all.toByteArray();
    }

    /** Answers with the whole request body once it has arrived. */
    private static void echo(Http2.Stream s) throws IOException {
        byte[] body = s.input().readAllBytes();
        s.sendHeaders(List.of(new Hpack.Field(":status", "200")), false);
        s.sendData(body, 0, body.length, true);
    }

    @Test
    void brokenFramesEndTheConnectionWithTheirReason() throws Exception {
        record Broken(String what, int code, int type, int flags, int stream, byte[] data) {
        }
        int endHeaders = Http2.END_HEADERS;
        for (Broken b : List.of(
                new Broken("a short ping", Http2.FRAME_SIZE_ERROR, Http2.PING, 0, 0, NOTHING),
                new Broken("a cut reset", Http2.FRAME_SIZE_ERROR, Http2.RST_STREAM, 0, 1, bytes(1)),
                new Broken("a frame size past the limit", Http2.PROTOCOL_ERROR, Http2.SETTINGS, 0, 0, setting(5, 1 << 24)),
                new Broken("a pushed stream", Http2.PROTOCOL_ERROR, Http2.PUSH_PROMISE, 0, 1, NOTHING),
                new Broken("a lone continuation", Http2.PROTOCOL_ERROR, Http2.CONTINUATION, 0, 1, NOTHING),
                new Broken("settings for a stream", Http2.PROTOCOL_ERROR, Http2.SETTINGS, 0, 1, NOTHING),
                new Broken("cut settings", Http2.PROTOCOL_ERROR, Http2.SETTINGS, 0, 0, bytes(0, 1)),
                new Broken("a huge window", Http2.FLOW_CONTROL_ERROR, Http2.SETTINGS, 0, 0, setting(4, -1)),
                new Broken("a tiny frame size", Http2.PROTOCOL_ERROR, Http2.SETTINGS, 0, 0, setting(5, 1)),
                new Broken("a cut window update", Http2.FRAME_SIZE_ERROR, Http2.WINDOW_UPDATE, 0, 0, bytes(1)),
                new Broken("headers on the connection", Http2.PROTOCOL_ERROR, Http2.HEADERS, endHeaders, 0, REQUEST),
                new Broken("headers with only a padding flag", Http2.PROTOCOL_ERROR, Http2.HEADERS, endHeaders | Http2.PADDED, 1, NOTHING),
                new Broken("headers with too much padding", Http2.PROTOCOL_ERROR, Http2.HEADERS, endHeaders | Http2.PADDED, 1, bytes(9, 1)),
                new Broken("headers that do not decode", Http2.COMPRESSION_ERROR, Http2.HEADERS, endHeaders, 1, bytes(0xff, 0xff, 0xff, 0xff, 0xff, 0xff)),
                new Broken("a stream numbered like the server's", Http2.PROTOCOL_ERROR, Http2.HEADERS, endHeaders, 2, REQUEST),
                new Broken("data with only a padding flag", Http2.PROTOCOL_ERROR, Http2.DATA, Http2.PADDED, 1, NOTHING),
                new Broken("data with too much padding", Http2.PROTOCOL_ERROR, Http2.DATA, Http2.PADDED, 1, bytes(9, 1)))) {
            try (Peer p = clientOf(Http2FramesTest::echo)) {
                p.send(b.type, b.flags, b.stream, b.data);
                assertEquals(b.code, p.next(Http2.GOAWAY).number(4), b.what);
                assertThrows(EOFException.class, p::read, b.what);
            }
        }
    }

    @Test
    void oversizedAndCutFramesEndTheConnection() throws Exception {
        try (Peer p = clientOf(Http2FramesTest::echo)) {
            p.socket.getOutputStream().write(bytes(0xff, 0xff, 0xff, 0, 0, 0, 0, 0, 1));
            assertEquals(Http2.FRAME_SIZE_ERROR, p.next(Http2.GOAWAY).number(4));
        }
        try (Peer p = clientOf(Http2FramesTest::echo)) {
            p.socket.getOutputStream().write(bytes(0, 0, 9, 0, 0, 0, 0, 0, 1, 7));
            p.socket.shutdownOutput();
            assertEquals(Http2.SETTINGS, p.next(Http2.SETTINGS).type);
            assertThrows(EOFException.class, () -> p.next(Http2.GOAWAY));
        }
        Socket[] ends = pair();
        try (Socket other = ends[0]) {
            other.getOutputStream().write("GET / HTTP/1.1\r\nHost: example\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            assertThrows(IOException.class, () -> Http2.serve(ends[1], Http2FramesTest::echo), "an HTTP/1.1 client was served");
        }
    }

    @Test
    void splitAndPaddedRequestsAreRead() throws Exception {
        try (Peer p = clientOf(Http2FramesTest::echo)) {
            p.send(Http2.PRIORITY, 0, 1, new byte[5]);
            p.send(0x55, 0, 1, bytes(1));
            p.send(Http2.PING, 0, 0, bytes(1, 2, 3, 4, 5, 6, 7, 8));
            Frame pong = p.next(Http2.PING);
            assertEquals(Http2.ACK, pong.flags);
            assertArrayEquals(bytes(1, 2, 3, 4, 5, 6, 7, 8), pong.data);
            p.send(Http2.PING, Http2.ACK, 0, new byte[8]);
            p.send(Http2.HEADERS, Http2.PADDED | Http2.PRIORITY_FLAG, 1, join(bytes(2), new byte[5], bytes(REQUEST[0]), new byte[2]));
            p.send(Http2.CONTINUATION, Http2.END_HEADERS, 1, java.util.Arrays.copyOfRange(REQUEST, 1, REQUEST.length));
            p.send(Http2.DATA, Http2.PADDED, 1, join(bytes(3), "he".getBytes(StandardCharsets.US_ASCII), new byte[3]));
            p.send(Http2.DATA, Http2.END_STREAM, 1, "llo".getBytes(StandardCharsets.US_ASCII));
            Frame answer = p.next(Http2.DATA);
            assertEquals("hello", new String(answer.data, StandardCharsets.US_ASCII));
            assertEquals(Http2.END_STREAM, answer.flags);
            p.send(Http2.HEADERS, Http2.END_HEADERS, 1, REQUEST);
            assertEquals(Http2.PROTOCOL_ERROR, p.next(Http2.GOAWAY).number(4), "a finished stream was opened again");
        }
        for (int[] wrong : new int[][] {{Http2.DATA, 1}, {Http2.CONTINUATION, 3}}) {
            try (Peer p = clientOf(Http2FramesTest::echo)) {
                p.send(Http2.HEADERS, 0, 1, REQUEST);
                p.send(wrong[0], Http2.END_HEADERS, wrong[1], NOTHING);
                assertEquals(Http2.PROTOCOL_ERROR, p.next(Http2.GOAWAY).number(4), "headers were cut by " + wrong[0]);
            }
        }
    }

    @Test
    void nothingIsAddedToARequestThatEnded() throws Exception {
        CountDownLatch isRead = new CountDownLatch(1);
        CountDownLatch isOver = new CountDownLatch(1);
        try (Peer p = clientOf(s -> {
            isRead.await();
            echo(s);
            isOver.await();
        })) {
            p.send(Http2.HEADERS, Http2.END_HEADERS, 1, REQUEST);
            p.send(Http2.DATA, Http2.END_STREAM, 1, "hello".getBytes(StandardCharsets.US_ASCII));
            p.send(Http2.DATA, 0, 1, " again".getBytes(StandardCharsets.US_ASCII));
            p.send(Http2.PING, 0, 0, new byte[8]);
            p.next(Http2.PING);
            isRead.countDown();
            assertEquals("hello", new String(p.next(Http2.DATA).data, StandardCharsets.US_ASCII), "data sent after the end was read");
            p.send(Http2.HEADERS, Http2.END_HEADERS, 1, REQUEST);
            assertEquals(Http2.PROTOCOL_ERROR, p.next(Http2.GOAWAY).number(4), "a request that ended was opened again while it was answered");
        } finally {
            isOver.countDown();
        }
    }

    @Test
    void endlessHeadersAreRefused() throws Exception {
        try (Peer p = clientOf(Http2FramesTest::echo)) {
            p.send(Http2.HEADERS, 0, 1, REQUEST);
            byte[] part = new byte[1 << 20];
            assertThrows(IOException.class, () -> {
                for (int i = 0; i < 8; i++) {
                    p.send(Http2.CONTINUATION, 0, 1, part);
                }
                p.next(Http2.GOAWAY);
                throw new IOException("refused");
            });
        }
    }

    @Test
    void answersWaitForTheWindowAndStopWhenTheStreamIsReset() throws Exception {
        CompletableFuture<String> reset = new CompletableFuture<>();
        try (Peer p = clientOf(s -> {
            try {
                echo(s);
            } catch (IOException e) {
                reset.complete(e.getMessage() + " " + s.isClosed());
                throw e;
            }
        })) {
            p.send(Http2.SETTINGS, 0, 0, setting(4, 3));
            p.send(Http2.HEADERS, Http2.END_HEADERS, 1, REQUEST);
            p.send(Http2.DATA, Http2.END_STREAM, 1, "window".getBytes(StandardCharsets.US_ASCII));
            assertEquals("win", new String(p.next(Http2.DATA).data, StandardCharsets.US_ASCII));
            p.send(Http2.WINDOW_UPDATE, 0, 1, number(2));
            assertEquals("do", new String(p.next(Http2.DATA).data, StandardCharsets.US_ASCII));
            p.send(Http2.WINDOW_UPDATE, 0, 99, number(2));
            p.send(Http2.RST_STREAM, 0, 1, number(Http2.CANCEL));
            assertEquals("the peer reset the stream (code 8) true", reset.get(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        }
    }

    @Test
    void handlersThatFailOrStopEarlyResetTheirStream() throws Exception {
        try (Peer p = clientOf(s -> {
            if (s.input().read() == 'x') {
                throw new IllegalStateException("broken on purpose");
            }
        })) {
            p.send(Http2.HEADERS, Http2.END_HEADERS, 1, REQUEST);
            p.send(Http2.DATA, 0, 1, bytes('x', 'y'));
            assertEquals(Http2.INTERNAL_ERROR, p.next(Http2.RST_STREAM).number(0));
            p.send(Http2.DATA, 0, 1, bytes('z'));
            p.send(Http2.HEADERS, Http2.END_HEADERS | Http2.END_STREAM, 3, REQUEST);
            Frame quiet = p.next(Http2.RST_STREAM);
            assertEquals(List.of(3, Http2.NO_ERROR), List.of(quiet.stream, quiet.number(0)));
            p.send(Http2.GOAWAY, 0, 0, NOTHING);
            assertThrows(EOFException.class, () -> p.next(Http2.RST_STREAM), "a drained connection stayed open");
        }
    }

    @Test
    void tooManyStreamsAreRefusedOneByOne() throws Exception {
        CompletableFuture<Void> release = new CompletableFuture<>();
        try (Peer p = clientOf(s -> release.get(TIMEOUT_MS, TimeUnit.MILLISECONDS))) {
            for (int i = 0; i <= MANY_STREAMS; i++) {
                p.send(Http2.HEADERS, Http2.END_HEADERS, 2 * i + 1, REQUEST);
            }
            Frame refused = p.next(Http2.RST_STREAM);
            assertEquals(List.of(2 * MANY_STREAMS + 1, Http2.REFUSED_STREAM), List.of(refused.stream, refused.number(0)));
            release.complete(null);
        }
    }

    @Test
    void aStreamCountsUntilItsHandlerEnds() throws Exception {
        CompletableFuture<Void> release = new CompletableFuture<>();
        try (Peer p = clientOf(s -> release.get(TIMEOUT_MS, TimeUnit.MILLISECONDS))) {
            for (int i = 0; i < MANY_STREAMS; i++) {
                p.send(Http2.HEADERS, Http2.END_HEADERS, 2 * i + 1, REQUEST);
                p.send(Http2.RST_STREAM, 0, 2 * i + 1, number(8));
            }
            p.send(Http2.HEADERS, Http2.END_HEADERS, 2 * MANY_STREAMS + 1, REQUEST);
            Frame refused = p.next(Http2.RST_STREAM);
            assertEquals(List.of(2 * MANY_STREAMS + 1, Http2.REFUSED_STREAM), List.of(refused.stream, refused.number(0)));
            release.complete(null);
        }
    }

    @Test
    void clientsLearnWhyTheirRequestsWereDropped() throws Exception {
        Socket[] ends = pair();
        try (Peer server = new Peer(ends[1]); Http2 client = Http2.client(ends[0])) {
            assertArrayEquals(Http2.PREFACE, server.in.readNBytes(Http2.PREFACE.length));
            server.send(Http2.SETTINGS, 0, 0, setting(5, 16_384));
            Http2.Stream answered = client.open(List.of(new Hpack.Field(":path", "/" + "long".repeat(10_000))), false);
            assertEquals(1, server.next(Http2.HEADERS).stream);
            int size = 0;
            Frame part = server.next(Http2.CONTINUATION);
            for (; part.flags == 0; part = server.next(Http2.CONTINUATION)) {
                size += part.data.length;
            }
            assertEquals(List.of(16_384, Http2.END_HEADERS), List.of(size, part.flags));
            Http2.Stream dropped = client.open(List.of(new Hpack.Field(":path", "/late")), true);
            assertEquals(Http2.END_STREAM, server.next(Http2.HEADERS).flags & Http2.END_STREAM);
            server.send(Http2.HEADERS, Http2.END_HEADERS, 77, REQUEST);
            server.send(Http2.GOAWAY, 0, 0, join(number(1), number(Http2.INTERNAL_ERROR)));
            String why = assertThrows(IOException.class, dropped::responseHeaders).getMessage();
            assertEquals("the peer ended the connection (code 2)", why);
            assertTrue(client.isClosed());
            assertEquals(why, assertThrows(IOException.class, () -> client.open(List.of(), true)).getMessage());
            server.send(Http2.HEADERS, Http2.END_HEADERS, 1, Hpack.encode(List.of(new Hpack.Field(":status", "200"))));
            assertEquals("200", answered.responseHeaders().getFirst().value());
            server.send(Http2.HEADERS, Http2.END_HEADERS | Http2.END_STREAM, 1, Hpack.encode(List.of(new Hpack.Field("grpc-status", "0"))));
            assertEquals(-1, answered.input().read());
            assertEquals("grpc-status", answered.trailers().getFirst().name());
            assertEquals(0, answered.input().read(new byte[1], 0, 0));
            answered.reset(Http2.CANCEL);
            assertEquals(1, server.next(Http2.RST_STREAM).stream);
            assertNull(client.closedFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS), "the drained connection stayed open");
            answered.reset(Http2.CANCEL);
            assertThrows(IOException.class, () -> answered.sendData(bytes(1), 0, 1, true));
        }
    }

    @Test
    void aReadEndsWhenThePeerResetsItsStream() throws Exception {
        CompletableFuture<String> ended = new CompletableFuture<>();
        try (Peer p = clientOf(s -> ended.complete(assertThrows(IOException.class, () -> s.input().readAllBytes()).getMessage()))) {
            p.send(Http2.HEADERS, Http2.END_HEADERS, 1, REQUEST);
            p.send(Http2.DATA, 0, 1, bytes(1, 2));
            p.send(Http2.RST_STREAM, 0, 1, number(Http2.CANCEL));
            assertEquals("the peer reset the stream (code 8)", ended.get(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        }
    }

    @Test
    void aWholeBodyThatWasThrownAwayIsNotReadAsAnEmptyOne() throws Exception {
        CompletableFuture<String> ended = new CompletableFuture<>();
        CountDownLatch isReset = new CountDownLatch(1);
        try (Peer p = clientOf(s -> {
            isReset.await();
            ended.complete(assertThrows(IOException.class, () -> s.input().readAllBytes()).getMessage());
        })) {
            p.send(Http2.HEADERS, Http2.END_HEADERS, 1, REQUEST);
            p.send(Http2.DATA, Http2.END_STREAM, 1, bytes(1, 2));
            p.send(Http2.RST_STREAM, 0, 1, number(Http2.CANCEL));
            p.send(Http2.PING, 0, 0, new byte[8]);
            p.next(Http2.PING);
            isReset.countDown();
            assertEquals("the peer reset the stream (code 8)", ended.get(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        }
    }

    @Test
    void aPeerCannotSendPastTheWindowOrTheFrameLimit() throws Exception {
        CompletableFuture<Void> release = new CompletableFuture<>();
        try (Peer p = clientOf(s -> release.get(TIMEOUT_MS, TimeUnit.MILLISECONDS))) {
            p.send(Http2.HEADERS, Http2.END_HEADERS, 1, REQUEST);
            for (int i = 0; i < WINDOW_MIB; i++) {
                p.send(Http2.DATA, 0, 1, new byte[MIB]);
            }
            p.send(Http2.DATA, 0, 1, bytes(1));
            assertEquals(Http2.FLOW_CONTROL_ERROR, p.next(Http2.GOAWAY).number(4));
        } finally {
            release.complete(null);
        }
        try (Peer p = clientOf(Http2FramesTest::echo)) {
            p.send(Http2.HEADERS, 0, 1, REQUEST);
            p.socket.getOutputStream().write(ByteBuffer.allocate(9).putInt(MIB + 1 << 8 | Http2.CONTINUATION).put((byte) 0).putInt(1).array());
            assertEquals(Http2.PROTOCOL_ERROR, p.next(Http2.GOAWAY).number(4));
        }
    }

    // The connections of earlier tests may still be ending.
    private static long usedByNobodyElse() throws InterruptedException {
        Interruptible.pauseUntil(Duration.ofMillis(TIMEOUT_MS), () -> MemoryBudget.SERVER.used() == 0);
        assertEquals(0, MemoryBudget.SERVER.used(), "an earlier connection did not give its memory back");
        return 0;
    }

    /** A partner may stay connected for days and must not count as somebody who holds memory for long. */
    @Test
    void theHeadersOfOrdinaryRequestsHoldNothing() throws Exception {
        usedByNobodyElse();
        CompletableFuture<Void> release = new CompletableFuture<>();
        CompletableFuture<Void> isOpen = new CompletableFuture<>();
        try (Peer p = clientOf(s -> {
            isOpen.complete(null);
            release.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
        })) {
            p.send(Http2.HEADERS, Http2.END_HEADERS, 1, REQUEST);
            isOpen.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            assertEquals(0, MemoryBudget.SERVER.used());
            byte[] withToken = join(REQUEST, Hpack.encode(List.of(new Hpack.Field("authorization", "x".repeat(LONG_TOKEN_CHARS)))));
            for (int stream = 3; stream <= 9; stream += 2) {
                p.send(Http2.HEADERS, Http2.END_HEADERS, stream, withToken);
            }
            p.send(Http2.PING, 0, 0, new byte[8]);
            p.next(Http2.PING);
            assertEquals(0, MemoryBudget.SERVER.used(), "the headers of a few open calls count as memory that is held for long");
        } finally {
            release.complete(null);
        }
    }

    @Test
    void headersHoldMemoryUntilTheirRequestIsAnswered() throws Exception {
        long before = usedByNobodyElse();
        CompletableFuture<Void> release = new CompletableFuture<>();
        byte[] value = new byte[HALF_A_MIB];
        java.util.Arrays.fill(value, (byte) 'x');
        byte[] large = join(REQUEST, bytes(0, 1, 'a', 0x7f), bytes(0x81, 0xff, 0x1f), value);
        try (Peer p = clientOf(s -> release.get(TIMEOUT_MS, TimeUnit.MILLISECONDS))) {
            p.send(Http2.HEADERS, 0, 1, REQUEST);
            p.send(Http2.CONTINUATION, 0, 1, new byte[HALF_A_MIB]);
            Interruptible.pauseUntil(Duration.ofMillis(TIMEOUT_MS), () -> MemoryBudget.SERVER.used() - before >= HALF_A_MIB);
            assertTrue(MemoryBudget.SERVER.used() - before >= HALF_A_MIB, "unfinished headers hold only " + (MemoryBudget.SERVER.used() - before));
        }
        Interruptible.pauseUntil(Duration.ofMillis(TIMEOUT_MS), () -> MemoryBudget.SERVER.used() == before);
        assertEquals(before, MemoryBudget.SERVER.used(), "a connection that ended still holds memory");
        try (Peer p = clientOf(s -> release.get(TIMEOUT_MS, TimeUnit.MILLISECONDS))) {
            p.send(Http2.HEADERS, Http2.END_HEADERS, 1, large);
            Interruptible.pauseUntil(Duration.ofMillis(TIMEOUT_MS), () -> MemoryBudget.SERVER.used() - before >= HALF_A_MIB);
            assertTrue(MemoryBudget.SERVER.used() - before >= HALF_A_MIB, "an open request holds only " + (MemoryBudget.SERVER.used() - before));
            release.complete(null);
            Interruptible.pauseUntil(Duration.ofMillis(TIMEOUT_MS), () -> MemoryBudget.SERVER.used() == before);
            assertEquals(before, MemoryBudget.SERVER.used(), "a request that was answered still holds memory");
        } finally {
            release.complete(null);
        }
    }

    @Test
    void dataThatNobodyHasReadYetHoldsMemory() throws Exception {
        long before = usedByNobodyElse();
        CompletableFuture<Void> release = new CompletableFuture<>();
        CompletableFuture<Long> held = new CompletableFuture<>();
        CompletableFuture<Void> signedIn = new CompletableFuture<>();
        try (Peer p = clientOf(s -> {
            signedIn.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            s.signedIn();
            release.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            s.input().readNBytes(3 * MIB);
            held.complete(MemoryBudget.SERVER.used() - before);
            s.input().read();
        })) {
            p.send(Http2.HEADERS, Http2.END_HEADERS, 1, REQUEST);
            for (int i = 0; i < 3; i++) {
                p.send(Http2.DATA, 0, 1, new byte[MIB]);
            }
            Interruptible.pauseUntil(Duration.ofMillis(TIMEOUT_MS), () -> MemoryBudget.SERVER.used() - before == 3 * MIB);
            assertEquals(3 * MIB, MemoryBudget.SERVER.used() - before);
            HeldMemory.assertHeldByStrangers(3 * MIB);
            signedIn.complete(null);
            HeldMemory.assertHeldBySignedIn(3 * MIB);
            release.complete(null);
            assertEquals(0, held.get(TIMEOUT_MS, TimeUnit.MILLISECONDS), "data that was read still holds memory");
            p.send(Http2.DATA, 0, 1, new byte[MIB]);
        } finally {
            release.complete(null);
        }
        Interruptible.pauseUntil(Duration.ofMillis(TIMEOUT_MS), () -> MemoryBudget.SERVER.used() == before);
        assertEquals(before, MemoryBudget.SERVER.used(), "a connection that ended still holds memory");
    }

    /** Otherwise a connection whose requests are often cut short would stop receiving anything. */
    @Test
    void theWindowOfAnAnswerNobodyReadsIsGivenBack() throws Exception {
        Socket[] ends = pair();
        try (Peer server = new Peer(ends[1]); Http2 client = Http2.client(ends[0])) {
            server.in.readNBytes(Http2.PREFACE.length);
            assertEquals(0, server.next(Http2.WINDOW_UPDATE).stream);
            Http2.Stream cut = client.open(REQUEST_FIELDS, true);
            for (int i = 0; i < GIVEN_BACK_MIB; i++) {
                server.send(Http2.DATA, 0, cut.id, new byte[MIB]);
            }
            server.send(Http2.RST_STREAM, 0, cut.id, number(Http2.INTERNAL_ERROR));
            Frame credit = server.next(Http2.WINDOW_UPDATE);
            assertEquals(List.of(0, GIVEN_BACK_MIB * MIB), List.of(credit.stream, credit.number(0)));
            Http2.Stream late = client.open(REQUEST_FIELDS, true);
            late.fail(new IOException("given up"));
            late.push(new byte[GIVEN_BACK_MIB * MIB], GIVEN_BACK_MIB * MIB);
            assertEquals(GIVEN_BACK_MIB * MIB, server.next(Http2.WINDOW_UPDATE).number(0), "data for a failed request was not given back");
        }
    }

    @Test
    void aServedConnectionEndsWithItsReason() throws Exception {
        Socket[] cut = pair();
        CompletableFuture<Throwable> why = new CompletableFuture<>();
        served(cut[1], why);
        cut[0].getOutputStream().write(Http2.PREFACE);
        cut[0].getInputStream().readNBytes(1);
        cut[0].setSoLinger(true, 0);
        cut[0].close();
        assertTrue(why.get(TIMEOUT_MS, TimeUnit.MILLISECONDS) instanceof java.net.SocketException, "a cut connection ended without its reason");

        Socket[] stopped = pair();
        try (Socket far = stopped[0]) {
            CompletableFuture<Throwable> interrupted = new CompletableFuture<>();
            Thread server = served(stopped[1], interrupted);
            far.getOutputStream().write(Http2.PREFACE);
            far.getInputStream().readNBytes(1);
            server.interrupt();
            assertEquals("interrupted", interrupted.get(TIMEOUT_MS, TimeUnit.MILLISECONDS).getMessage());
            assertTrue(stopped[1].isClosed(), "the connection of a stopped server stayed open");
        }
    }

    private static Thread served(Socket socket, CompletableFuture<Throwable> ended) {
        return Thread.ofVirtual().start(() -> ended.complete(assertThrows(IOException.class, () -> Http2.serve(socket, Http2FramesTest::echo))));
    }

    /** Closing must not wait for the lock that a write holds while the peer reads nothing. */
    @Test
    void aPeerThatStoppedReadingCannotHoldUpTheClose() throws Exception {
        try (TlsPair pair = new TlsPair(); Http2 h = Http2.client(pair.near)) {
            Hpack.Field large = new Hpack.Field("x-large", "a".repeat(8000));
            Thread opener = Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        h.open(List.of(large), false);
                    }
                } catch (IOException e) {
                    assertTrue(h.isClosed(), "a request failed on an open connection");
                }
            });
            assertTrue(!opener.join(Duration.ofSeconds(1)), "the test did not fill the connection");
            assertTimeoutPreemptively(Duration.ofSeconds(3), h::close);
            assertTrue(opener.join(Duration.ofSeconds(3)), "a request still waits on the closed connection");
            assertTrue(pair.near.isClosed());
        }
    }

    @Test
    void creditThatCannotBeSentEndsNothingElse() throws Exception {
        Socket[] ends = pair();
        try (KeptLog log = new KeptLog(Http2.class); Peer server = new Peer(ends[1]); Http2 client = Http2.client(ends[0])) {
            server.in.readNBytes(Http2.PREFACE.length);
            Http2.Stream done = client.open(REQUEST_FIELDS, true);
            server.send(Http2.HEADERS, Http2.END_HEADERS | Http2.END_STREAM, done.id, Hpack.encode(List.of(new Hpack.Field(":status", "200"))));
            assertEquals(1, done.responseHeaders().size());
            Http2.Stream unread = client.open(REQUEST_FIELDS, true);
            Http2.Stream late = client.open(REQUEST_FIELDS, true);
            for (int i = 0; i < GIVEN_BACK_MIB; i++) {
                server.send(Http2.DATA, 0, unread.id, new byte[MIB]);
            }
            server.send(Http2.PING, 0, 0, new byte[8]);
            server.next(Http2.PING);
            ends[0].shutdownOutput();
            unread.reset(Http2.CANCEL);
            assertEquals(1, log.count("window update not sent"));
            late.fail(new IOException("given up"));
            late.push(new byte[GIVEN_BACK_MIB * MIB], GIVEN_BACK_MIB * MIB);
            Interruptible.pauseUntil(Duration.ofMillis(TIMEOUT_MS), () -> log.count("window update not sent") > 1);
            assertEquals(2, log.count("window update not sent"));
            assertTrue(!client.isClosed(), "the connection ended because of a window update");
            assertTimeoutPreemptively(Duration.ofSeconds(10), client::close);
            String reason = assertThrows(IOException.class, () -> done.sendData(NOTHING, 0, 0, true)).getMessage();
            assertTrue(reason.endsWith("closed"), reason);
        }
    }

    /** Without this, a request made in the instant the connection closes would wait forever. */
    @Test
    void aStreamAddedToAClosedConnectionEndsAtOnce() throws Exception {
        Socket[] ends = pair();
        try (Socket far = ends[1]) {
            assertTrue(far.isConnected());
            Http2 client = Http2.client(ends[0]);
            Thread reader = Thread.ofPlatform().daemon().start(() -> {
                try {
                    client.readLoop();
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            Interruptible.pauseUntil(Duration.ofMillis(TIMEOUT_MS), () -> java.util.Arrays.stream(reader.getStackTrace()).anyMatch(call -> call.getMethodName().equals("readFully")));
            client.close();
            // The reader fails because of the closing, which must not count as its reason.
            assertTrue(reader.join(Duration.ofMillis(TIMEOUT_MS)), "the reader goes on after the connection closed");
            Http2.Stream late = client.new Stream(9);
            assertTrue(!late.isClosed());
            client.add(late);
            assertTrue(late.isClosed());
            assertEquals("closed", assertTimeoutPreemptively(Duration.ofSeconds(3), () -> assertThrows(IOException.class, late::responseHeaders)).getMessage());
        }
    }

    /** Without this, a call opened in the instant the peer's settings arrive would stop for good after the small first window. */
    @Test
    void aStreamOpenedWhileTheSettingsArriveMayUseTheWholeWindow() throws Exception {
        Socket[] ends = pair();
        try (Peer server = new Peer(ends[1]); Http2 client = Http2.client(ends[0])) {
            server.in.readNBytes(Http2.PREFACE.length);
            Http2.Stream opening = client.new Stream(1);
            server.send(Http2.SETTINGS, 0, 0, setting(INITIAL_WINDOW_SETTING, MIB));
            server.send(Http2.WINDOW_UPDATE, 0, 0, number(MIB));
            Frame settings = server.next(Http2.SETTINGS);
            while (settings.flags != Http2.ACK) {
                settings = server.next(Http2.SETTINGS);
            }
            client.add(opening);
            Thread.ofVirtual().start(() -> {
                try {
                    opening.sendData(new byte[HALF_A_MIB], 0, HALF_A_MIB, true);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            int arrived = 0;
            Frame data;
            do {
                data = server.next(Http2.DATA);
                arrived += data.data.length;
            } while (data.flags != Http2.END_STREAM);
            assertEquals(HALF_A_MIB, arrived);
        }
    }

    @Test
    void onlyRequestsThePeerWillNotAnswerAreDropped() throws Exception {
        Socket[] ends = pair();
        try (Peer server = new Peer(ends[1]); Http2 client = Http2.client(ends[0])) {
            server.in.readNBytes(Http2.PREFACE.length);
            Http2.Stream first = client.open(REQUEST_FIELDS, false);
            Http2.Stream second = client.open(REQUEST_FIELDS, false);
            server.send(Http2.GOAWAY, 0, 0, join(number(first.id), number(Http2.NO_ERROR)));
            assertEquals("the peer ended the connection (code 0)", assertThrows(IOException.class, second::responseHeaders).getMessage());
            assertTrue(second.isClosed() && !first.isClosed());
            first.sendData(NOTHING, 0, 0, false);
            Frame empty = server.next(Http2.DATA);
            assertEquals(List.of(first.id, 0, 0), List.of(empty.stream, empty.flags, empty.data.length));
        }
    }
}
