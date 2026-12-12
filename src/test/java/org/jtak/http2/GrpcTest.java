package org.jtak.http2;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
}
