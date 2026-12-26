package org.jtak.http2;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.zip.GZIPOutputStream;
import org.jtak.util.MemoryBudget;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Framing of gRPC messages and calls that end badly. */
class GrpcTest {
    private static final int MAX_MESSAGE_BYTES = 1 << 20;
    private static final long WAIT_SECONDS = 2;

    // A server that answers each call with one message and leaves the call open.
    private static Thread answerOnceAndStayOpen(ServerSocket ss, byte[] answer, CountDownLatch done) {
        return Thread.ofVirtual().start(() -> {
            try (Socket s = ss.accept()) {
                Http2.serve(s, st -> {
                    st.input().readAllBytes();
                    st.sendHeaders(Http2.fields(":status", "200", "content-type", "application/grpc"), false);
                    byte[] framed = Grpc.frame(answer);
                    st.sendData(framed, 0, framed.length, false);
                    try {
                        done.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            } catch (IOException e) {
                // The client closed the connection.
            }
        });
    }

    @Test
    @Timeout(30)
    void theFirstResponseArrivesEvenWhenTheServerNeverEndsTheCall() throws Exception {
        byte[] answer = "serving".getBytes(StandardCharsets.UTF_8);
        try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            CountDownLatch done = new CountDownLatch(1);
            answerOnceAndStayOpen(ss, answer, done);
            Socket s = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort());
            try (Http2 c = Http2.client(s)) {
                byte[] got = Grpc.firstResponse(c, "x", "/svc/HealthCheck", List.of(), new byte[0], MAX_MESSAGE_BYTES,
                        WAIT_SECONDS);
                assertArrayEquals(answer, got);
                Grpc.Status late = assertThrows(Grpc.Status.class, () -> Grpc.unary(c, "x", "/svc/HealthCheck",
                        List.of(), new byte[0], MAX_MESSAGE_BYTES, WAIT_SECONDS));
                assertEquals(Grpc.DEADLINE_EXCEEDED, late.code, "a unary call should wait for the end of the call");
            } finally {
                done.countDown();
            }
        }
    }

    private static byte[] compressed(byte[] text) throws IOException {
        ByteArrayOutputStream zipped = new ByteArrayOutputStream();
        try (GZIPOutputStream z = new GZIPOutputStream(zipped)) {
            z.write(text);
        }
        byte[] framed = Grpc.frame(zipped.toByteArray());
        framed[0] = 1;
        return framed;
    }

    private static byte[] read(byte[] sent, int max, String encoding) throws IOException {
        return Grpc.read(new ByteArrayInputStream(sent), max, encoding, MemoryBudget.UNLIMITED);
    }

    @Test
    void messagesAreReadWholeAndWithinTheLimit() throws Exception {
        byte[] text = new byte[1000];
        assertArrayEquals(text, read(Grpc.frame(text), text.length, null));
        assertArrayEquals(text, read(compressed(text), text.length, "gzip"));
        assertNull(read(new byte[0], 1, null), "a finished sender has no next message");
        for (byte[] tooLarge : new byte[][] {Grpc.frame(text), compressed(text)}) {
            Grpc.Status e = assertThrows(Grpc.Status.class, () -> read(tooLarge, text.length - 1, "gzip"));
            assertEquals(Grpc.RESOURCE_EXHAUSTED, e.code);
        }
        assertEquals(Grpc.UNIMPLEMENTED, assertThrows(Grpc.Status.class, () -> read(compressed(text), text.length, "br")).code);
        assertThrows(EOFException.class, () -> read(new byte[3], 1, null));
        byte[] large = Grpc.frame(new byte[(int) (2 * MemoryBudget.SMALL_BYTES)]);
        try (MemoryBudget.Holding none = MemoryBudget.of(1).holding(() -> { })) {
            Grpc.Status refused = assertThrows(Grpc.Status.class, () -> Grpc.read(new ByteArrayInputStream(large), large.length, null, none));
            assertEquals(Grpc.RESOURCE_EXHAUSTED, refused.code);
        }
        assertThrows(EOFException.class, () -> read(java.util.Arrays.copyOf(Grpc.frame(text), 100), text.length, null));
    }

    // Runs one call against a server that ends it with this action.
    private static void call(Http2.Handler handler, Call check) throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                try (Socket s = ss.accept()) {
                    Http2.serve(s, handler);
                } catch (IOException e) {
                    // The client closed the connection.
                }
            });
            try (Http2 c = Http2.client(new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort()))) {
                check.run(c);
            }
        }
    }

    /** What a test expects of one call. */
    private interface Call {
        void run(Http2 connection) throws Exception;
    }

    private static Grpc.Status failure(Http2 c) {
        return assertThrows(Grpc.Status.class, () -> Grpc.unary(c, "x", "/svc/Call", List.of(), new byte[] {1}, MAX_MESSAGE_BYTES, WAIT_SECONDS));
    }

    @Test
    @Timeout(30)
    void theReasonForAFailedCallReachesTheClient() throws Exception {
        call(st -> {
            Grpc.ServerCall server = new Grpc.ServerCall(st, MAX_MESSAGE_BYTES);
            assertEquals("/svc/Call", server.path());
            assertArrayEquals(new byte[] {1}, server.recv());
            assertNull(server.recv());
            server.finish(new Grpc.Status(Grpc.RESOURCE_EXHAUSTED, "100% full: caf\u00e9"));
            server.finish(Grpc.OK, "a second ending is ignored");
        }, c -> {
            Grpc.Status e = failure(c);
            assertEquals(Grpc.RESOURCE_EXHAUSTED, e.code);
            assertEquals("100% full: caf\u00e9", e.getMessage());
        });
        call(st -> new Grpc.ServerCall(st, MAX_MESSAGE_BYTES).finish(new IOException("disk broke")), c -> assertEquals("disk broke", failure(c).getMessage()));
        call(st -> new Grpc.ServerCall(st, MAX_MESSAGE_BYTES).finish(Grpc.OK, ""), c -> assertEquals("the call ended without a response", failure(c).getMessage()));
        call(st -> st.sendHeaders(Http2.fields(":status", "503"), true), c -> assertEquals("the server answered with HTTP 503", failure(c).getMessage()));
        call(st -> st.sendHeaders(Http2.fields(":status", "200"), true), c -> assertEquals("the call ended without a status", failure(c).getMessage()));
        call(st -> st.sendHeaders(Http2.fields(":status", "200", "grpc-status", "5"), true), c -> assertEquals("gRPC status 5", failure(c).getMessage()));
        call(st -> new Grpc.ServerCall(st, MAX_MESSAGE_BYTES).finish(5, ""), c -> assertEquals("gRPC status 5", failure(c).getMessage()));
        call(st -> st.sendHeaders(Http2.fields("grpc-status", "5", "grpc-message", "gone"), true), c -> assertEquals("gone", failure(c).getMessage()));
        call(st -> st.sendHeaders(Http2.fields(":status", "200", "grpc-status", "seven", "grpc-message", "50%"), true), c -> {
            Grpc.Status e = failure(c);
            assertEquals(Grpc.UNKNOWN, e.code);
            assertEquals("50%", e.getMessage(), "a message that is not encoded is kept as sent");
        });
    }

    @Test
    @Timeout(30)
    void callsOfSeveralThreadsShareAConnection() throws Exception {
        int callers = 8;
        call(st -> {
            Grpc.ServerCall server = new Grpc.ServerCall(st, MAX_MESSAGE_BYTES);
            server.send(server.recv());
            server.finish(Grpc.OK, "");
        }, c -> {
            try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<byte[]>> answers = IntStream.range(0, callers).mapToObj(caller -> threads.submit(() ->
                        Grpc.unary(c, "x", "/svc/Call", List.of(), new byte[] {(byte) caller}, MAX_MESSAGE_BYTES, WAIT_SECONDS))).toList();
                for (int caller = 0; caller < callers; caller++) {
                    assertArrayEquals(new byte[] {(byte) caller}, answers.get(caller).get());
                }
            }
        });
    }

    @Test
    @Timeout(30)
    void theFirstOfSeveralAnswersCountsWhenTheCallEndsWell() throws Exception {
        call(st -> {
            Grpc.ServerCall server = new Grpc.ServerCall(st, MAX_MESSAGE_BYTES);
            server.send(new byte[] {7});
            server.send(new byte[] {8});
            server.finish(Grpc.OK, "");
        }, c -> assertArrayEquals(new byte[] {7}, Grpc.unary(c, "x", "/svc/Call", List.of(), new byte[] {1}, MAX_MESSAGE_BYTES, WAIT_SECONDS)));
    }
}
