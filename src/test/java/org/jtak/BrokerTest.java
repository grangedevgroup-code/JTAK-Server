package org.jtak;

import org.jtak.auth.Identity;
import org.jtak.core.Broker;
import org.jtak.core.Client;
import org.jtak.cot.CotEvent;
import org.junit.jupiter.api.Test;

import java.util.Set;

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
