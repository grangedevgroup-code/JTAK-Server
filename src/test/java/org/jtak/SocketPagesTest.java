package org.jtak;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.jtak.cot.CotEvent;
import org.jtak.proto.TakProto;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.PASSWORD;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The pages that stay open: calls, the message stream and TAK messages over a web socket. */
class SocketPagesTest {
    private static final int WAIT_SECONDS = 10;
    private static final int QUIET_MS = 500;
    private static final int SHOWN_CHARACTERS = 200;
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        live = new LiveServer(c -> { });
    }

    @AfterEach
    void stop() {
        live.close();
    }

    /** An open page that keeps what it receives, and shows the end as the code it was closed with. */
    static final class Page implements WebSocket.Listener {
        private final BlockingQueue<String> received = new LinkedBlockingQueue<>();
        private final StringBuilder part = new StringBuilder();
        private volatile boolean isPaused;
        final WebSocket socket;

        Page(LiveServer live, String who, String path) throws Exception {
            URI address = URI.create("ws://127.0.0.1:" + live.config.httpPort + path);
            socket = HttpClient.newHttpClient().newWebSocketBuilder().header("Authorization", ServerTest.basic(who, PASSWORD))
                    .buildAsync(address, this).get(WAIT_SECONDS, TimeUnit.SECONDS);
        }

        void say(String text) throws Exception {
            socket.sendText(text, true).get(WAIT_SECONDS, TimeUnit.SECONDS);
        }

        void say(byte[] data) throws Exception {
            socket.sendBinary(ByteBuffer.wrap(data), true).get(WAIT_SECONDS, TimeUnit.SECONDS);
        }

        String next(String wanted) throws Exception {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
            String latest = "nothing";
            while (System.nanoTime() < end) {
                String text = received.poll(1, TimeUnit.SECONDS);
                if (text != null && text.contains(wanted)) {
                    return text;
                }
                latest = text == null ? latest : text;
            }
            throw new AssertionError("nothing with " + wanted + " arrived, the last message was " + latest.substring(0, Math.min(latest.length(), SHOWN_CHARACTERS)));
        }

        void quiet(String unwanted) throws Exception {
            String text = received.poll(QUIET_MS, TimeUnit.MILLISECONDS);
            while (text != null) {
                assertFalse(text.contains(unwanted), text);
                text = received.poll(QUIET_MS, TimeUnit.MILLISECONDS);
            }
        }

        @Override
        public CompletionStage<?> onText(WebSocket from, CharSequence text, boolean last) {
            part.append(text);
            if (last) {
                received.add(part.toString());
                part.setLength(0);
            }
            if (!isPaused) {
                from.request(1);
            }
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket from, int code, String reason) {
            received.add("closed " + code);
            return null;
        }

        @Override
        public void onError(WebSocket from, Throwable error) {
            received.add("closed by an error");
        }
    }

    @Test
    void peopleInTheSameGroupCallEachOther() throws Exception {
        live.addUser("bea", false, "Blue");
        Page blair = new Page(live, BLUE, "/api/calls/ws");
        Page bea = new Page(live, "bea", "/api/calls/ws");
        Page remy = new Page(live, RED, "/api/calls/ws");
        String beaId = Json.str(Json.parseObject(bea.next("hello")), "id", "");
        blair.next("\"users\":[\"bea\"]");
        String room = "room-0001-aaaa";
        blair.say("not json");
        blair.say(json("t", "nothing known"));
        blair.say(json("t", "ring", "room", "!", "to", List.of("bea")));
        blair.say(json("t", "ring", "room", room, "to", "bea"));
        blair.say(json("t", "ring", "room", room, "to", List.of("bea", RED), "video", true));
        assertTrue(bea.next("\"t\":\"ring\"").contains("\"video\":true"));
        remy.quiet("\"t\":\"ring\"");
        remy.say(json("t", "ring", "room", room, "to", List.of(BLUE)));
        remy.say(json("t", "decline", "room", room));
        remy.say(json("t", "decline", "room", "none"));
        remy.say(json("t", "join", "room", room));
        remy.next("you were not invited");
        blair.say(json("t", "join", "room", room));
        blair.next("\"peers\":[]");
        blair.say(json("t", "join", "room", room));
        bea.say(json("t", "decline", "room", room));
        blair.next("\"declined\"");
        bea.say(json("t", "join", "room", room));
        bea.next("\"t\":\"peers\"");
        blair.next("\"joined\"");
        blair.say(json("t", "signal", "to", beaId, "data", "not an object"));
        blair.say(json("t", "signal", "to", "somebody", "data", Json.map("sdp", "x")));
        blair.say(json("t", "signal", "to", beaId, "data", Json.map("sdp", "offer")));
        bea.next("\"offer\"");
        bea.say(json("t", "ring", "room", "room-0002-bbbb", "to", List.of()));
        bea.say(json("t", "join", "room", "room-0002-bbbb"));
        blair.next("\"left\"");
        bea.socket.abort();
        blair.next("\"users\":[]");
        blair.say(json("t", "leave"));
        assertEquals("0", ServerTest.waitFor(() -> live.server.calls.status().get("calls").toString(), "0", WAIT_SECONDS * 1000L));
    }

    @Test
    void oneUserCannotFillTheServerWithCalls() throws Exception {
        Page blair = new Page(live, BLUE, "/api/calls/ws");
        for (int k = 0; k < 500; k++) {
            blair.say(json("t", "ring", "room", "room-" + (1_000_000 + k), "to", List.of()));
            if (k >= 20) {
                blair.next("too many calls");
            }
        }
        assertTrue((int) live.server.calls.status().get("calls") <= 20, live.server.calls.status().toString());
        blair.say(json("t", "join", "room", "room-1000000"));
        blair.next("\"peers\"");
    }

    @Test
    void theStreamComesInThreeForms() throws Exception {
        Page xml = new Page(live, BLUE, "/api/stream?format=xml");
        Page full = new Page(live, BLUE, "/api/stream?format=full");
        Page plain = new Page(live, BLUE, "/api/stream");
        Page red = new Page(live, RED, "/api/stream");
        plain.say("words from the page are ignored");
        try (ServerTest.TakClient device = live.device(BLUE, "STREAM-1", "Streamer")) {
            device.send(LiveServer.event("MARK-1", "a-n-G", 5, 6));
            assertTrue(xml.next("MARK-1").startsWith("<"));
            assertTrue(full.next("MARK-1").contains("\"xml\""));
            assertFalse(plain.next("MARK-1").contains("\"xml\""));
            red.quiet("MARK-1");
            full.socket.abort();
            plain.socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(WAIT_SECONDS, TimeUnit.SECONDS);
            plain.next("closed 1000");
            device.send(LiveServer.event("MARK-2", "a-n-G", 5, 6));
            xml.next("MARK-2");
        }
    }

    @Test
    void devicesUseTakMessagesOverASocket() throws Exception {
        Page device = new Page(live, BLUE, "/takproto/1");
        device.say(new byte[] {(byte) 0xff, 0, 1});
        device.say(TakProto.encodeEvent(CotEvent.parse(ServerTest.sa("WS-1", "Webby"))));
        assertEquals("here", ServerTest.waitFor(() -> live.server.broker.byUid("WS-1") == null ? "" : "here", "here", WAIT_SECONDS * 1000L));
        device.say("text is refused");
        device.next("closed 1003");
        live.gone("WS-1");
        Page dropped = new Page(live, BLUE, "/takproto/1");
        dropped.say(ServerTest.sa("WS-2", "Webby").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("here", ServerTest.waitFor(() -> live.server.broker.byUid("WS-2") == null ? "" : "here", "here", WAIT_SECONDS * 1000L));
        dropped.socket.abort();
        live.gone("WS-2");
        live.server.changeConfig(c -> c.maxClients = 0);
        new Page(live, BLUE, "/takproto/1").next("closed 1013");
    }

    @Test
    void theLogPageShowsNewLinesOnly() throws Exception {
        java.util.logging.Logger log = java.util.logging.Logger.getLogger("org.jtak.SocketPagesTest");
        log.warning("before the page was open");
        Page page = new Page(live, ADMIN, "/api/logs/stream");
        for (int k = 0; k < 3; k++) {
            log.warning("line " + k + " while open");
        }
        assertNotNull(page.next("line 0 while open"));
        page.next("line 1 while open");
        page.next("line 2 while open");
        page.socket.abort();
    }
    /** A page that misses who is in its call cannot connect to them, so it has to start over instead. */
    @Test
    void aPageThatFallsBehindInACallIsToldToConnectAgain() throws Exception {
        String room = "room-0003-cccc";
        Page blair = new Page(live, BLUE, "/api/calls/ws");
        Page chief = new Page(live, ADMIN, "/api/calls/ws");
        String blairId = Json.str(Json.parseObject(blair.next("hello")), "id", "");
        chief.next("\"users\":[\"blair\"]");
        chief.say(json("t", "ring", "room", room, "to", List.of(BLUE)));
        blair.next("\"t\":\"ring\"");
        blair.say(json("t", "join", "room", room));
        blair.next("\"peers\"");
        chief.say(json("t", "join", "room", room));
        blair.isPaused = true;
        String large = json("t", "signal", "to", blairId, "data", Json.map("sdp", "x".repeat(50_000)));
        for (int k = 0; k < 2000 && !chief.received.toString().contains("\"left\""); k++) {
            chief.say(large);
        }
        blair.isPaused = false;
        blair.socket.request(1);
        blair.next("closed 1013");
        chief.next("\"left\"");
        new Page(live, BLUE, "/api/calls/ws").next("hello");
    }
}
