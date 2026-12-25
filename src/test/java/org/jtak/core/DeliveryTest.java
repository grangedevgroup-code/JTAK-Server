package org.jtak.core;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.jtak.Config;
import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Delivery that goes on when one part of it fails. */
class DeliveryTest {
    private static final int IDLE_SECONDS = 60;
    private static final Set<String> TEAM = Set.of("Blue");
    private final Config config = new Config();
    private final Broker broker = new Broker(() -> config);

    /** A connection that keeps the ids of the events written to it. */
    static final class Received implements Client.Sink {
        final List<String> ids = new CopyOnWriteArrayList<>();

        @Override
        public void write(byte[] data, boolean protobuf) {
            ids.add(CotEvent.parse(data).uid);
        }

        @Override
        public void flush() {
            // Nothing is buffered.
        }

        @Override
        public void close() {
            // Nothing to close.
        }
    }

    @AfterEach
    void stop() {
        broker.shutdown();
    }

    private Client device(String uid, Received sink) {
        return device(broker, uid, sink);
    }

    static Client device(Broker broker, String uid, Received sink) {
        Client c = new Client("tcp", "test", new Identity(uid, false, TEAM, TEAM, "tcp"), sink, 100);
        broker.register(c);
        CotEvent position = CotEvent.create(uid, "a-f-G-U-C", 60);
        position.detail.add("contact").attr("callsign", uid).attr("endpoint", "*:-1:stcp");
        broker.receive(c, position);
        return c;
    }

    static void await(java.util.function.BooleanSupplier done, String what) throws InterruptedException {
        Instant end = Instant.now().plus(Duration.ofSeconds(10));
        while (!done.getAsBoolean()) {
            assertTrue(Instant.now().isBefore(end), what);
            Thread.sleep(20);
        }
    }

    @Test
    void aMessageThatCannotBeKeptForOnePersonStillReachesTheOthers() throws Exception {
        Received online = new Received();
        Client sender = device("SENDER", new Received());
        device("ONLINE", online);
        broker.onUndelivered((m, d) -> {
            throw new java.io.UncheckedIOException(new java.io.IOException("the disk is full"));
        });
        CotEvent chat = CotEvent.create("CHAT-1", "b-t-f", 60);
        org.jtak.util.Xml to = chat.detail.add("marti");
        to.add("dest").attr("uid", "OFFLINE");
        to.add("dest").attr("uid", "ONLINE");
        broker.receive(sender, chat);
        await(() -> online.ids.contains("CHAT-1"), "the person who is online got nothing");
    }

    @Test
    void listenersThatFailDoNotStopDelivery() throws Exception {
        Received got = new Received();
        device("WATCHER", got);
        broker.addListener(m -> {
            throw new IllegalStateException("a listener failed");
        });
        broker.onRouteOnly(m -> {
            throw new IllegalStateException("a listener failed");
        });
        broker.publish(Message.server(CotEvent.create("PUBLISHED", "b-m-p-s-m", 60)));
        broker.broadcast(CotEvent.create("ROUTED", "b-m-p-s-m", 60));
        await(() -> got.ids.containsAll(List.of("PUBLISHED", "ROUTED")), "events were lost");
    }

    @Test
    void alertsKeepRepeatingAfterAFailure() throws Exception {
        Received got = new Received();
        device("WATCHER", got);
        Client hurt = device("HURT", new Received());
        broker.setRepeaterSeconds(1);
        CotEvent alert = CotEvent.create("HURT-9-1-1", "b-a-o-tbl", 60);
        alert.detail.add("emergency").attr("type", "911 Alert");
        broker.receive(hurt, alert);
        await(() -> got.ids.contains(alert.uid), "the alert was not sent");
        AtomicInteger failures = new AtomicInteger();
        broker.setDeliveryFilter((m, c) -> {
            if (failures.getAndIncrement() == 0) {
                throw new IllegalStateException("the delivery check failed");
            }
            return true;
        });
        await(() -> failures.get() > 0, "the alert was not repeated");
        got.ids.clear();
        await(() -> got.ids.contains(alert.uid), "alerts stopped repeating after one failure");
    }

    @Test
    void onlyConnectionsIdleForTooLongAreClosed() {
        Client quiet = device("QUIET", new Received());
        Client busy = device("BUSY", new Received());
        quiet.lastSeen = Instant.now().minusSeconds(IDLE_SECONDS + 1);
        config.idleTimeoutSec = 0;
        broker.sweep();
        assertFalse(quiet.isClosed(), "a connection was closed though there is no limit");
        config.idleTimeoutSec = IDLE_SECONDS;
        broker.sweep();
        assertEquals(List.of(true, false), List.of(quiet.isClosed(), busy.isClosed()));
    }
}
