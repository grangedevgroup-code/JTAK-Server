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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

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
}
