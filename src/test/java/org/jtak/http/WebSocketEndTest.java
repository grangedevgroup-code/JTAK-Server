package org.jtak.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.jtak.util.Interruptible;
import org.jtak.util.TlsPair;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** How a WebSocket connection ends when the other side does not play along. */
class WebSocketEndTest {
    private static final Duration PING = Duration.ofMillis(200);
    private static final Duration SOON = Duration.ofSeconds(3);
    private static final Duration SHORT = Duration.ofMillis(100);
    private static final int CLOSE_FRAME = 0x88;
    private static final int PING_FRAME = 0x89;
    private static final int TEXT_FRAME = 0x81;
    private static final int PONG_FRAME = 0x8a;
    private static final int MASKED = 0x80;
    private final List<String> heard = new CopyOnWriteArrayList<>();
    private final CompletableFuture<WebSocket> opened = new CompletableFuture<>();
    private final CompletableFuture<Void> ended = new CompletableFuture<>();
    private TlsPair pair;

    @BeforeEach
    void open() throws Exception {
        pair = new TlsPair();
        pair.far.setSoTimeout((int) SOON.toMillis());
        Response r = WebSocket.accept(handshake(), null, 1000, PING, ws -> {
            opened.complete(ws);
            for (WebSocket.Message m; (m = ws.read()) != null; ) {
                heard.add(m.asText());
            }
        });
        Thread.ofVirtual().start(() -> {
            try {
                r.upgrade.run(pair.near, pair.near.getInputStream(), pair.near.getOutputStream());
                ended.complete(null);
            } catch (IOException e) {
                ended.complete(null);
            }
        });
    }

    private static Request handshake() {
        return TestRequests.of("GET", "/ws", Map.of("upgrade", "websocket", "connection", "Upgrade", "sec-websocket-key", "a2V5", "sec-websocket-version", "13"), new byte[0]);
    }

    @AfterEach
    void close() throws IOException {
        pair.close();
    }

    private void send(int first, String text) throws IOException {
        byte[] frame = new byte[6 + text.length()];
        frame[0] = (byte) first;
        frame[1] = (byte) (MASKED | text.length());
        System.arraycopy(text.getBytes(StandardCharsets.US_ASCII), 0, frame, 6, text.length());
        pair.far.getOutputStream().write(frame);
    }

    /** Reads frames up to the wanted one and returns the close code in it, or 0. */
    private int next(int wanted) throws IOException {
        DataInputStream in = new DataInputStream(pair.far.getInputStream());
        while (true) {
            int kind = in.readUnsignedByte();
            byte[] data = in.readNBytes(in.readUnsignedByte());
            if (kind == wanted) {
                return data.length < 2 ? 0 : (data[0] & 0xff) << 8 | data[1] & 0xff;
            }
        }
    }

    @Test
    void whoeverIsToldToLeaveIsNotHeardAnymore() throws Exception {
        send(TEXT_FRAME, "before");
        WebSocket ws = opened.get(SOON.toSeconds(), TimeUnit.SECONDS);
        next(PING_FRAME);
        ws.close(WebSocket.CLOSE_POLICY_VIOLATION);
        assertEquals(WebSocket.CLOSE_POLICY_VIOLATION, next(CLOSE_FRAME));
        send(TEXT_FRAME, "after");
        ended.get(SOON.toSeconds(), TimeUnit.SECONDS);
        assertEquals(List.of("before"), heard);
    }

    @Test
    void aThreadThatWasToldToStopStillSaysGoodbye() throws Exception {
        WebSocket ws = opened.get(SOON.toMillis(), TimeUnit.MILLISECONDS);
        Thread.currentThread().interrupt();
        ws.close(WebSocket.CLOSE_NORMAL);
        assertTrue(Thread.interrupted(), "the thread forgot that it was told to stop");
        assertEquals(WebSocket.CLOSE_NORMAL, next(CLOSE_FRAME));
    }

    @Test
    void whoeverClosesSecondWaitsUntilTheGoodbyeIsSent() throws Exception {
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch mayWrite = new CountDownLatch(1);
        OutputStream slow = new FilterOutputStream(OutputStream.nullOutputStream()) {
            @Override
            public void flush() {
                writing.countDown();
                Interruptible.succeeded(() -> mayWrite.await(SOON.toMillis(), TimeUnit.MILLISECONDS));
            }
        };
        CompletableFuture<WebSocket> second = new CompletableFuture<>();
        Response r = WebSocket.accept(handshake(), null, 1000, SOON, second::complete);
        // The session is over at once, so its end is the first to close.
        Thread first = Thread.ofVirtual().start(() -> runQuietly(r, slow));
        assertTrue(writing.await(SOON.toMillis(), TimeUnit.MILLISECONDS));
        Thread later = Thread.ofVirtual().start(() -> second.join().close(WebSocket.CLOSE_NORMAL));
        assertFalse(later.join(SHORT), "the second one went on before the goodbye was sent");
        mayWrite.countDown();
        assertTrue(later.join(SOON) && first.join(SOON));
    }

    private void runQuietly(Response r, OutputStream out) {
        try {
            r.upgrade.run(pair.near, InputStream.nullInputStream(), out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void aClientThatDoesNotAnswerTheCloseIsCutOff() throws Exception {
        opened.get(SOON.toSeconds(), TimeUnit.SECONDS).close(WebSocket.CLOSE_POLICY_VIOLATION);
        ended.get(SOON.toSeconds(), TimeUnit.SECONDS);
        assertTrue(pair.isNearEnded(), "the connection stays open");
    }

    @Test
    void aSilentClientIsDroppedAndOneThatAnswersStays() throws Exception {
        for (int i = 0; i < 8; i++) {
            next(PING_FRAME);
            send(PONG_FRAME, "");
        }
        assertTrue(!ended.isDone(), "a client that answers every ping was dropped");
        assertEquals(WebSocket.CLOSE_GOING_AWAY, next(CLOSE_FRAME));
        ended.get(SOON.toSeconds(), TimeUnit.SECONDS);
    }

    @Test
    void aLongMessageOnASlowLinkIsHeardToItsEnd() throws Exception {
        String slow = "slowly";
        OutputStream out = pair.far.getOutputStream();
        out.write(new byte[] {(byte) TEXT_FRAME, (byte) (MASKED | slow.length()), 0, 0, 0, 0});
        for (char letter : slow.toCharArray()) {
            Interruptible.pause(PING.toMillis());
            out.write(letter);
        }
        Interruptible.pauseUntil(SOON, () -> !heard.isEmpty());
        assertEquals(List.of(slow), heard);
    }

    @Test
    void aClientThatStoppedReadingCannotHoldUpItsRemoval() throws Exception {
        WebSocket ws = opened.get(SOON.toSeconds(), TimeUnit.SECONDS);
        Thread writer = Thread.ofVirtual().start(() -> {
            try {
                while (true) {
                    ws.sendBinary(new byte[1 << 20]);
                }
            } catch (IOException e) {
                heard.add("send ended");
            }
        });
        Thread.sleep(PING.toMillis() / 2);
        assertTimeoutPreemptively(SOON, () -> ws.close(WebSocket.CLOSE_POLICY_VIOLATION));
        assertTrue(writer.join(SOON), "the send still waits");
        ended.get(SOON.toSeconds(), TimeUnit.SECONDS);
        assertEquals(List.of("send ended"), heard);
    }

    /** Nobody closes this one, so only the unanswered ping can tell that the client is stuck. */
    @Test
    void aStuckClientIsFoundByThePing() throws Exception {
        WebSocket ws = opened.get(SOON.toSeconds(), TimeUnit.SECONDS);
        CompletableFuture<Void> sent = CompletableFuture.runAsync(() -> {
            try {
                while (!ws.isClosed()) {
                    ws.sendBinary(new byte[1 << 20]);
                    pong();
                }
            } catch (IOException e) {
                heard.add("send ended");
            }
        });
        sent.get(2 * SOON.toSeconds(), TimeUnit.SECONDS);
        ended.get(SOON.toSeconds(), TimeUnit.SECONDS);
        assertTrue(pair.isNearEnded(), "the connection stays open");
    }

    private void pong() throws IOException {
        Socket far = pair.far;
        if (!far.isClosed()) {
            send(PONG_FRAME, "");
        }
    }

    @Test
    void aConversationEndsWhenAMessageIsCutOff() throws Exception {
        try (TlsPair other = new TlsPair()) {
            CompletableFuture<List<String>> got = new CompletableFuture<>();
            Request q = TestRequests.of("GET", "/ws", Map.of("upgrade", "websocket", "connection", "Upgrade", "sec-websocket-key", "a2V5", "sec-websocket-version", "13"), new byte[0]);
            Response r = WebSocket.accept(q, null, 1000, PING, ws -> {
                List<String> all = new CopyOnWriteArrayList<>();
                ws.converse(m -> all.add(m.asText()), () -> {
                    Thread.sleep(PING.toMillis());
                    return null;
                });
                got.complete(all);
            });
            Thread.ofVirtual().start(() -> org.jtak.util.Closing.quietly(() -> r.upgrade.run(other.near, other.near.getInputStream(), other.near.getOutputStream())));
            other.far.getOutputStream().write(new byte[] {(byte) TEXT_FRAME, (byte) (MASKED | 2), 0, 0, 0, 0, 'o', 'k', (byte) TEXT_FRAME, (byte) (MASKED | 9), 0, 0});
            other.far.close();
            assertEquals(List.of("ok"), got.get(SOON.toSeconds(), TimeUnit.SECONDS));
        }
    }

    /** Answers a handshake in which these headers differ from a good one, where an empty value leaves the header out. */
    private static Response answer(String method, String[] protocols, String... changes) {
        Map<String, String> headers = new java.util.HashMap<>(Map.of("upgrade", "websocket", "connection", "keep-alive, Upgrade", "sec-websocket-key", "a2V5", "sec-websocket-version", "13"));
        for (int i = 0; i < changes.length; i += 2) {
            headers.put(changes[i], changes[i + 1]);
        }
        headers.values().removeIf(String::isEmpty);
        return WebSocket.accept(TestRequests.of(method, "/ws", headers, new byte[0]), protocols, 1000, ws -> { });
    }

    @Test
    void onlyAWholeHandshakeIsAccepted() {
        assertEquals(101, answer("GET", null).status);
        assertEquals(426, answer("POST", null).status);
        for (String[] none : new String[][] {{"upgrade", ""}, {"upgrade", "h2c"}, {"connection", ""}, {"connection", "keep-alive"}}) {
            assertEquals(426, answer("GET", null, none).status, String.join("=", none));
        }
        for (String[] bad : new String[][] {{"sec-websocket-key", ""}, {"sec-websocket-key", " "}, {"sec-websocket-version", "8"}, {"sec-websocket-version", ""}}) {
            Response r = answer("GET", null, bad);
            assertEquals("400 13", r.status + " " + r.headers.get("Sec-WebSocket-Version"), String.join("=", bad));
        }
    }

    @Test
    void theFirstKnownProtocolIsPicked() {
        String[] known = {"b", "c"};
        assertEquals("c", answer("GET", known, "sec-websocket-protocol", "a, c, b").headers.get("Sec-WebSocket-Protocol"));
        for (Response none : List.of(answer("GET", known), answer("GET", known, "sec-websocket-protocol", "x"), answer("GET", null, "sec-websocket-protocol", "b"))) {
            assertEquals("101 null", none.status + " " + none.headers.get("Sec-WebSocket-Protocol"));
        }
    }
}
