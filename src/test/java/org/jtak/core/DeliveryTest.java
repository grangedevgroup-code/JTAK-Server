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
    static class Received implements Client.Sink {
        final List<String> ids = new CopyOnWriteArrayList<>();

        @Override
        public void write(byte[] data) {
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
        return device(broker, uid, uid, sink);
    }

    static Client device(Broker broker, String user, String uid, Received sink) {
        Client c = new Client("tcp", "test", new Identity(user, false, TEAM, TEAM, "tcp"), sink, 100);
        broker.register(c);
        broker.receive(c, position(uid));
        return c;
    }

    private Client anonymous(String kind, Client.Sink sink) {
        Client c = new Client(kind, "test", Identity.anonymous("Blue"), sink, 100);
        broker.register(c);
        return c;
    }

    static CotEvent position(String uid) {
        CotEvent position = CotEvent.create(uid, "a-f-G-U-C", 60);
        position.detail.add("contact").attr("callsign", uid).attr("endpoint", "*:-1:stcp");
        return position;
    }

    private static CotEvent chat(String uid, String to) {
        CotEvent chat = CotEvent.create(uid, "b-t-f", 60);
        chat.detail.add("marti").add("dest").attr("uid", to);
        return chat;
    }

    @Test
    void aPhoneThatIsAlsoHeardOverUdpStillGetsItsChat() throws Exception {
        Client sender = device("SENDER", new Received());
        Received phone = new Received();
        broker.receive(anonymous("tcp", phone), position("PHONE"));
        broker.receive(anonymous("multicast", Client.NOWHERE), position("PHONE"));
        broker.receive(sender, chat("CHAT", "PHONE"));
        CotEvent named = CotEvent.create("BY-NAME", "b-t-f", 60);
        named.detail.add("marti").add("dest").attr("callsign", "PHONE");
        broker.receive(sender, named);
        await(() -> phone.ids.containsAll(List.of("CHAT", "BY-NAME")), "the chat went to the UDP port, which cannot answer");
    }

    @Test
    void chatForAPhoneHeardOnlyOverUdpCountsAsUndelivered() {
        List<String> away = new CopyOnWriteArrayList<>();
        broker.directMessages(new Broker.DirectMessages() {
            @Override
            public void recipientIsAway(Message m, CotEvent.Dest to) {
                away.add(m.event.uid + " to " + to.uid);
            }

            @Override
            public String sending(Message m, CotEvent.Dest to, Client device) {
                throw new AssertionError("nobody can receive this");
            }

            @Override
            public void arrived(List<String> ids) {
                throw new AssertionError("nothing arrived");
            }
        });
        broker.receive(anonymous("udp", Client.NOWHERE), position("PHONE"));
        broker.receive(device("SENDER", new Received()), chat("CHAT", "PHONE"));
        assertEquals(List.of("CHAT to PHONE"), away);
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
        broker.directMessages(new Broker.DirectMessages() {
            @Override
            public void recipientIsAway(Message m, CotEvent.Dest to) {
                throw new java.io.UncheckedIOException(new java.io.IOException("the disk is full"));
            }

            @Override
            public String sending(Message m, CotEvent.Dest to, Client device) {
                throw new java.io.UncheckedIOException(new java.io.IOException("the disk is full"));
            }

            @Override
            public void arrived(List<String> ids) {
                throw new AssertionError("nothing was kept, so nothing can be forgotten");
            }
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
    void anAlertStaysActiveWhenItsSenderDropsOut() {
        Client hurt = device("HURT", new Received());
        CotEvent alert = CotEvent.create("HURT-9-1-1", "b-a-o-tbl", 60);
        alert.detail.add("emergency").attr("type", "911 Alert");
        alert.stale = Instant.now().minusSeconds(1);
        broker.receive(hurt, alert);
        hurt.close();
        broker.sweep();
        assertTrue(broker.isActiveAlert(alert.uid, Set.of()), "the alert ended before anyone cancelled it");

        alert.stale = Instant.now().minus(Broker.ALERT_KEPT_AFTER_SENDER_LEFT).minusSeconds(1);
        broker.sweep();
        assertFalse(broker.isActiveAlert(alert.uid, Set.of()), "an abandoned alert repeats forever");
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

    @Test
    void aPositionEveryoneSeesIsNotReplacedByOneForAFew(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        org.jtak.store.History history = new org.jtak.store.History(dir, () -> config);
        try {
            history.record(new Message(CotEvent.create("open", "a-f-G", 60), null, TEAM));
            CotEvent addressed = CotEvent.create("open", "a-h-G", 60);
            addressed.detail.add("marti").add("dest").attr("uid", "ann");
            Message secret = new Message(addressed, null, TEAM);
            secret.addressTo(List.of());
            history.record(secret);
            assertEquals("a-f-G", history.latest("open").event().type);
        } finally {
            history.close();
        }
    }

    @Test
    void serverAlertsEndWhenTheyAreOldAndOnlyReadersStopThem() {
        CotEvent alert = CotEvent.create("SERVER-ALERT", "b-a-o-tbl", 60);
        alert.detail.add("emergency").attr("type", "911 Alert");
        alert.stale = Instant.now().minus(Broker.ALERT_KEPT_AFTER_SENDER_LEFT).minusSeconds(5);
        Message m = new Message(alert, null, new java.util.LinkedHashSet<>(List.of("Red")));
        broker.publish(m);
        assertTrue(broker.isActiveAlert("SERVER-ALERT", Set.of()));
        assertFalse(broker.cancelRepeat("SERVER-ALERT", new Identity("bo", false, Set.of("Blue"), Set.of("Blue"), "password")));
        assertFalse(broker.cancelRepeat("NO-ALERT", new Identity("chief", true, Set.of(), Set.of(), "password")));
        broker.sweep();
        assertFalse(broker.isActiveAlert("SERVER-ALERT", Set.of()));
        broker.publish(new Message(alert, null, new java.util.LinkedHashSet<>(List.of("Red"))));
        assertTrue(broker.cancelRepeat("SERVER-ALERT", new Identity("chief", true, Set.of(), Set.of(), "password")));
        assertFalse(broker.isActiveAlert("SERVER-ALERT", Set.of()));
    }
}
