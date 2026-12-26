package org.jtak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import org.jtak.Config;
import org.jtak.auth.Identity;
import org.junit.jupiter.api.Test;

/** Clients that close while the server is still taking them in. */
class ClientCloseTest {
    private static final int ROUNDS = 5000;

    private static Client client() {
        return new Client("tcp", "test", Identity.anonymous("Blue"), Client.NOWHERE, 1);
    }

    @Test
    void whatRunsAtTheEndRunsExactlyOnce() throws Exception {
        for (int i = 0; i < ROUNDS; i++) {
            Client c = client();
            AtomicInteger runs = new AtomicInteger();
            Thread closer = Thread.ofVirtual().start(c::close);
            c.onClose(runs::incrementAndGet);
            closer.join();
            c.close();
            assertEquals(1, runs.get(), "round " + i);
        }
    }

    @Test
    void aClientThatIsAlreadyGoneDoesNotStayListed() {
        Config config = new Config();
        Broker broker = new Broker(() -> config);
        try {
            Client c = client();
            c.close();
            assertFalse(broker.register(c));
            assertEquals(0, broker.clients().size(), "a closed client keeps its place on the server");
        } finally {
            broker.shutdown();
        }
    }

    @Test
    void aSwitchOfFormatThatIsInterruptedEndsTheClient() throws Exception {
        Client full = new Client("tak", "test", Identity.anonymous("Blue"), Client.NOWHERE, 1);
        full.send(Message.server(org.jtak.cot.CotEvent.create("A", "a-f-G", 60)));
        Thread switching = Thread.ofVirtual().start(full::switchToProtobuf);
        switching.interrupt();
        assertTrue(switching.join(java.time.Duration.ofSeconds(10)), "the switch went on");
        assertTrue(full.isClosed(), "the client stayed open in an unknown format");
    }
}
