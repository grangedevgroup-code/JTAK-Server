package org.jtak;

import org.jtak.auth.Identity;
import org.jtak.core.Broker;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.util.Xml;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Routing tables in the broker. */
class BrokerTest {
    private static Client client(String kind) {
        Identity id = new Identity("anonymous", false, Set.of("__ANON__"), Set.of("__ANON__"), kind);
        return new Client(kind, "test", id, new Client.Sink() {
            @Override
            public void write(byte[] data, boolean protobuf) {
                // Test sink drops writes.
            }

            @Override
            public void flush() {
                // Test sink has nothing to flush.
            }

            @Override
            public void close() {
                // Test sink has nothing to close.
            }
        }, 100);
    }

    private static final Duration DELIVERY_WAIT = Duration.ofSeconds(5);

    // A connection that keeps every event written to it.
    private static Client recording(String kind, List<CotEvent> got) {
        Identity id = new Identity("anonymous", false, Set.of("__ANON__"), Set.of("__ANON__"), kind);
        return new Client(kind, "test", id, new Client.Sink() {
            @Override
            public void write(byte[] data, boolean protobuf) {
                // Events arrive through the message write below.
            }

            @Override
            public void write(Message m, boolean protobuf) {
                got.add(CotEvent.parse(m.xml()));
            }

            @Override
            public void flush() {
                // Nothing is buffered.
            }

            @Override
            public void close() {
                // Nothing to close.
            }
        }, 100);
    }

    private static CotEvent waitFor(List<CotEvent> got, String type) throws InterruptedException {
        Instant end = Instant.now().plus(DELIVERY_WAIT);
        while (Instant.now().isBefore(end)) {
            for (CotEvent e : got) {
                if (e.type.equals(type)) {
                    return e;
                }
            }
            Thread.sleep(20);
        }
        return null;
    }

    @Test
    void clientsGetDirectMessagesWithoutRoutingWhileServersKeepIt() throws Exception {
        Broker b = new Broker(Config::new);
        try {
            List<CotEvent> toClient = new CopyOnWriteArrayList<>();
            List<CotEvent> toServer = new CopyOnWriteArrayList<>();
            Client sender = client("tcp");
            Client target = recording("tcp", toClient);
            Client fed = recording("federate", toServer);
            b.register(sender);
            b.register(target);
            b.register(fed);
            CotEvent sa = CotEvent.create("TARGET-1", "a-f-G-U-C", 60);
            sa.detail.add("contact").attr("callsign", "Target One").attr("endpoint", "*:-1:stcp");
            b.receive(target, sa);
            b.addRemote(fed, "REMOTE-1", "Remote One");
            CotEvent chat = CotEvent.create("chat-1", "b-t-f", 60);
            Xml marti = chat.detail.add("marti");
            marti.add("dest").attr("callsign", "Target One");
            marti.add("dest").attr("callsign", "Remote One");
            b.receive(sender, chat);
            CotEvent local = waitFor(toClient, "b-t-f");
            CotEvent remote = waitFor(toServer, "b-t-f");
            assertNotNull(local, "the local client got no chat");
            assertNotNull(remote, "the federate got no chat");
            assertNull(local.detail.child("marti"), "a client saw who else the chat was sent to");
            assertNotNull(remote.detail.child("marti"), "the federate lost the chat's destinations");
            assertNotNull(chat.detail.child("marti"), "routing changed the sender's own event");
        } finally {
            b.shutdown();
        }
    }

    @Test
    void aRemoteContactNeverShadowsALocalClient() {
        Broker b = new Broker(Config::new);
        try {
            Client local = client("tcp");
            Client fed = client("federate");
            b.register(local);
            b.register(fed);
            CotEvent sa = CotEvent.create("LOCAL-1", "a-f-G-U-C", 60);
            sa.detail.add("contact").attr("callsign", "Local One").attr("endpoint", "*:-1:stcp");
            b.receive(local, sa);
            b.addRemote(fed, "LOCAL-1", "Local One");
            assertSame(local, b.byUid("LOCAL-1"));
            assertSame(local, b.byCallsign("Local One"));
            b.addRemote(fed, "REMOTE-1", "Remote One");
            assertSame(fed, b.byUid("REMOTE-1"));
            assertSame(fed, b.byCallsign("Remote One"));
        } finally {
            b.shutdown();
        }
    }

    private static Client named(String user) {
        Identity id = new Identity(user, false, Set.of("Blue"), Set.of("Blue"), "tls");
        return new Client("tls", "test", id, SILENT, 100);
    }

    private static CotEvent position(String uid, String callsign) {
        CotEvent sa = CotEvent.create(uid, "a-f-G-U-C", 60);
        sa.detail.add("contact").attr("callsign", callsign).attr("endpoint", "*:-1:stcp");
        return sa;
    }

    @Test
    void anotherUserCannotTakeOverAConnectedDevice() {
        Broker b = new Broker(Config::new);
        try {
            Client owner = named("anna");
            Client thief = named("mallory");
            Client again = named("anna");
            b.register(owner);
            b.register(thief);
            b.register(again);
            b.receive(owner, position("PHONE-1", "Anna"));
            b.receive(thief, position("PHONE-1", "Anna"));
            assertSame(owner, b.byUid("PHONE-1"));
            b.receive(again, position("PHONE-1", "Anna"));
            assertSame(again, b.byUid("PHONE-1"), "the same user reconnects before the old connection ends");
        } finally {
            b.shutdown();
        }
    }

    @Test
    void anotherUserCannotTakeOverACallsign() {
        Broker b = new Broker(Config::new);
        try {
            Client owner = named("anna");
            Client thief = named("mallory");
            b.register(owner);
            b.register(thief);
            b.receive(owner, position("PHONE-1", "Anna"));
            b.receive(thief, position("PHONE-2", "Anna"));
            assertSame(owner, b.byCallsign("Anna"));
            owner.close();
            b.receive(thief, position("PHONE-2", "Anna"));
            assertSame(thief, b.byCallsign("Anna"), "a free callsign goes to whoever reports it next");
        } finally {
            b.shutdown();
        }
    }

    @Test
    void anOldConnectionEndingKeepsTheDeviceThatReconnected() {
        Broker b = new Broker(Config::new);
        try {
            Client old = named("anna");
            Client fresh = named("anna");
            b.register(old);
            b.receive(old, position("PHONE-1", "Anna"));
            b.register(fresh);
            b.receive(fresh, position("PHONE-1", "Anna"));
            old.close();
            assertNotNull(b.latest("PHONE-1"));
            assertSame(fresh, b.byUid("PHONE-1"));
        } finally {
            b.shutdown();
        }
    }

    @Test
    void aFederateCannotRemoveAContactItNeverSent() {
        Broker b = new Broker(Config::new);
        try {
            Client local = named("anna");
            Client fed = client("federate");
            b.register(local);
            b.register(fed);
            b.receive(local, position("PHONE-1", "Anna"));
            b.removeRemote(fed, "PHONE-1", Set.of("Blue"));
            assertNotNull(b.latest("PHONE-1"));
        } finally {
            b.shutdown();
        }
    }

    private static CotEvent control(String type) {
        return CotEvent.create("control", type, 60);
    }

    @Test
    void aDeviceCanLimitItsAreaAndHideItself() throws Exception {
        Broker b = new Broker(Config::new);
        try {
            List<CotEvent> got = new CopyOnWriteArrayList<>();
            Client watcher = recording("tcp", got);
            Client mover = client("tcp");
            b.register(watcher);
            b.register(mover);
            CotEvent area = control("t-x-c-f");
            Xml box = area.detail.add("subscription").add("geospatialFilter").add("boundingBox");
            box.attr("minLatitude", "10").attr("minLongitude", "10").attr("maxLatitude", "20").attr("maxLongitude", "20");
            b.receive(watcher, area);
            CotEvent stats = control("t-x-c-m");
            stats.detail.add("stats").attr("battery", "81");
            b.receive(mover, stats);
            assertEquals("81", mover.battery);
            b.receive(mover, control("t-x-c-i-e"));
            b.receive(mover, position("HIDDEN-1", "Hidden"));
            assertNull(b.latest("HIDDEN-1"), "a hidden device's position was kept");
            b.receive(mover, control("t-x-c-i-d"));
            b.receive(mover, position("OUTSIDE-1", "Outside"));
            CotEvent inside = CotEvent.create("INSIDE-1", "a-f-G", 60);
            inside.lat = 15;
            inside.lon = 15;
            b.receive(mover, inside);
            assertEquals("INSIDE-1", waitFor(got, "a-f-G").uid);
            assertTrue(got.stream().noneMatch(e -> e.uid.equals("OUTSIDE-1")), "a position outside the area was sent");
            box.attr("maxLatitude", "20 degrees").attr("minLatitude", "-90");
            b.receive(watcher, area);
            assertEquals(10, watcher.geoFilter.boxes().getFirst().minLat(), "a filter with a mistyped number replaced the good one");
            box.attr("maxLatitude", "20");
            area.detail.child("subscription").child("geospatialFilter").attr("filterTAKClients", "false");
            b.receive(watcher, area);
            assertTrue(watcher.wants(Message.server(position("FRIEND-1", "Friend"))), "another device was hidden though only markers are limited");
            assertFalse(watcher.wants(Message.server(CotEvent.create("MARKER-1", "a-h-G", 60))));
            b.receive(watcher, control("t-x-c-f"));
            assertNull(watcher.geoFilter, "a filter without an area was kept");
        } finally {
            b.shutdown();
        }
    }

    @Test
    void aFullServerRefusesAndOneBadListenerDoesNotStopTheRest() throws Exception {
        Config c = new Config();
        c.maxClients = 1;
        Broker b = new Broker(() -> c);
        try {
            List<String> seen = new CopyOnWriteArrayList<>();
            b.onConnect(x -> seen.add("connected"));
            b.onLeave(x -> {
                throw new IllegalStateException("broken on purpose");
            });
            b.onLeave(x -> seen.add("left"));
            Client first = client("tcp");
            assertTrue(b.register(first));
            Client second = client("tcp");
            assertFalse(b.register(second));
            assertTrue(second.isClosed(), "a refused client stayed open");
            first.close();
            assertEquals(List.of("connected", "left"), seen);
            assertTrue(b.register(client("tcp")), "a free place was not given out again");
        } finally {
            b.shutdown();
        }
    }

    static final Client.Sink SILENT = new Client.Sink() {
        @Override
        public void write(byte[] data, boolean protobuf) {
            // Test sink drops writes.
        }

        @Override
        public void flush() {
            // Test sink has nothing to flush.
        }

        @Override
        public void close() {
            // Test sink has nothing to close.
        }
    };

    private static CotEvent report(String uid, String callsign) {
        CotEvent e = CotEvent.create(uid, "a-f-G-U-C", 60);
        e.detail.add("contact").attr("callsign", callsign).attr("endpoint", "*:-1:stcp");
        return e;
    }

    private static Client signedIn(String user) {
        return new Client("tls", "test", new Identity(user, false, Set.of("Blue"), Set.of("Blue"), "certificate"), Client.NOWHERE, 100);
    }

    @Test
    void aDeviceNameBelongsToItsUserWhileTheDeviceIsConnected() {
        Broker b = new Broker(Config::new);
        try {
            Client first = signedIn("ann");
            Client stranger = signedIn("bo");
            Client secondDevice = signedIn("ANN");
            Client anonymous = new Client("tcp", "test", Identity.anonymous("Blue"), Client.NOWHERE, 100);
            for (Client c : List.of(first, stranger, secondDevice, anonymous)) {
                b.register(c);
            }
            b.receive(first, report("TABLET", "Ann"));
            b.receive(stranger, report("TABLET", "Ann"));
            assertSame(first, b.byUid("TABLET"), "another user took over a connected device");
            b.receive(secondDevice, report("TABLET", "Ann"));
            assertSame(secondDevice, b.byUid("TABLET"), "the user's new connection did not take over");
            b.receive(anonymous, report("OPEN", "Open"));
            b.receive(stranger, report("OPEN", "Open"));
            assertSame(stranger, b.byUid("OPEN"));
        } finally {
            b.shutdown();
        }
    }

    /** A connection that is closing keeps its device name for a moment, which must not keep the next one from it. */
    @Test
    void aDeviceNameIsFreeOnceItsConnectionCloses() {
        Broker b = new Broker(Config::new);
        try {
            Client stranger = signedIn("bo");
            Client closing = new Client("tls", "test", signedIn("ann").identity(), new Client.Sink() {
                @Override
                public void write(byte[] data, boolean protobuf) {
                    // This device takes no messages.
                }

                @Override
                public void flush() {
                    // Nothing is held back.
                }

                @Override
                public void close() {
                    b.receive(stranger, report("TABLET", "Bo"));
                }
            }, 100);
            b.register(closing);
            b.register(stranger);
            b.receive(closing, report("TABLET", "Ann"));
            closing.close();
            assertSame(stranger, b.byUid("TABLET"));
            assertSame(stranger, b.byCallsign("Bo"));
        } finally {
            b.shutdown();
        }
    }

    @Test
    void whatAnotherConnectionReportedStaysWhenOneLeaves() {
        Broker b = new Broker(Config::new);
        try {
            Client old = signedIn("ann");
            Client now = signedIn("ann");
            b.register(old);
            b.register(now);
            b.receive(old, report("TABLET", "Ann"));
            b.receive(now, report("TABLET", "Ann"));
            old.close();
            assertSame(now, b.byUid("TABLET"));
            assertEquals(1, b.latest().stream().filter(m -> m.event.uid.equals("TABLET")).count(), "the last position of a connected device was dropped");
            now.close();
            assertNull(b.byUid("TABLET"));
        } finally {
            b.shutdown();
        }
    }
}
