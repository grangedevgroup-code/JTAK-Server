package org.jtak.http2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Talks to one side of an HTTP/2 connection in raw frames, the way a broken or hostile peer would. */
@Timeout(60)
class Http2FramesTest {
    private static final int TIMEOUT_MS = 10_000;
    private static final int MANY_STREAMS = 256;
    private static final byte[] NOTHING = new byte[0];
    private static final byte[] REQUEST = Hpack.encode(List.of(new Hpack.Field(":method", "POST"), new Hpack.Field(":path", "/x")));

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
}
