package org.jtak.api;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jtak.TestHosts;
import org.jtak.cot.CotEvent;
import org.jtak.util.Interruptible;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Stored events sent to another address, at once or with the pauses they came with. */
@Timeout(30)
class DeliveryOfStoredEventsTest {
    private static final Instant FIRST = Instant.parse("2026-01-02T03:04:05Z");
    private static final Duration PLENTY = Duration.ofMinutes(1);

    private static CotEvent event(String uid, long seconds) {
        CotEvent e = CotEvent.create(uid, "a-f-G", 600);
        e.time = FIRST.plusSeconds(seconds);
        return e;
    }

    private static Map<String, Object> deliver(LegacyRoutes.Delivery to, Duration limit, CotEvent... events) {
        Map<String, Object> state = new ConcurrentHashMap<>();
        Interruptible.finished(() -> LegacyRoutes.deliver(state, to, List.of(events), limit));
        return state;
    }

    private static String received(ServerSocket target) throws IOException {
        try (Socket s = target.accept()) {
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void aStoppedDeliverySaysSo() throws Exception {
        try (ServerSocket target = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            LegacyRoutes.Delivery to = new LegacyRoutes.Delivery("tcp", "127.0.0.1", target.getLocalPort(), true, 1);
            Map<String, Object> state = new ConcurrentHashMap<>();
            Thread sender = Thread.ofVirtual().start(Interruptible.loop(() -> LegacyRoutes.deliver(state, to, List.of(event("ONE", 0), event("TWO", 600)), PLENTY)));
            Interruptible.pauseUntil(PLENTY, () -> state.containsKey("bytesSent"));
            sender.interrupt();
            sender.join();
            assertEquals("ERROR", state.get("status"));
            assertEquals(false, state.get("active"));
            assertTrue(state.get("message").toString().contains("needed the memory"), "the reason is " + state.get("message"));
        }
    }

    @Test
    void aReplayKeepsThePausesAtItsSpeed() throws Exception {
        try (ServerSocket target = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            LegacyRoutes.Delivery to = new LegacyRoutes.Delivery("tcp", "127.0.0.1", target.getLocalPort(), true, 20);
            Instant began = Instant.now();
            Map<String, Object> state = deliver(to, PLENTY, event("ONE", 0), event("TWO", 10), event("EARLIER", 5));
            long took = Duration.between(began, Instant.now()).toMillis();
            String all = received(target);
            assertEquals("DONE", state.get("status"), state.toString());
            assertTrue(took >= 500 && took < 5000, "ten seconds at twenty times the speed took " + took + " ms");
            assertTrue(all.indexOf("ONE") < all.indexOf("TWO") && all.indexOf("TWO") < all.indexOf("EARLIER"), all);
            assertEquals((long) all.length(), state.get("bytesSent"));
        }
    }

    @Test
    void aDeliveryEndsAtItsTimeLimit() throws Exception {
        try (ServerSocket target = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            LegacyRoutes.Delivery to = new LegacyRoutes.Delivery("tcp", "127.0.0.1", target.getLocalPort(), true, 100);
            Map<String, Object> state = deliver(to, Duration.ofMillis(200), event("ONE", 0), event("TWO", 40));
            assertEquals("ERROR", state.get("status"));
            assertTrue(String.valueOf(state.get("message")).contains("ask for fewer events"), state.toString());
            assertEquals(false, state.get("active"));
        }
    }

    @Test
    void aHostThatIsNotFoundIsReported() {
        for (String proto : List.of("udp", "tcp")) {
            Map<String, Object> state = deliver(new LegacyRoutes.Delivery(proto, TestHosts.UNKNOWN, 9, false, 1), PLENTY, event("ONE", 0));
            assertEquals(List.of("ERROR", false), List.of(state.get("status"), state.get("active")), proto + " gave " + state);
            assertTrue(!String.valueOf(state.get("message")).isBlank(), proto + " gave no reason");
        }
    }
}
