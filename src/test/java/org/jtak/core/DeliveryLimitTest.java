package org.jtak.core;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.jtak.Config;
import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The delivery limit applied to what devices get. */
class DeliveryLimitTest {
    private static final int HOUR_SECONDS = 3600;

    private static CotEvent position(String uid) {
        CotEvent e = CotEvent.create(uid, "a-f-G-U-C", 60);
        e.detail.add("contact").attr("callsign", uid).attr("endpoint", "*:-1:stcp");
        return e;
    }

    private static Client device(Broker broker) {
        Client c = new Client("tcp", "test", Identity.anonymous("Blue"), Client.NOWHERE, 100);
        assertTrue(broker.register(c));
        return c;
    }

    @Test
    void aSecondPositionWithinTheLimitIsNotDelivered(@TempDir Path dir) throws Exception {
        List<Qos.Rule> onePerHour = List.of(new Qos.Rule(0, HOUR_SECONDS));
        Qos limits = new Qos(dir.resolve("qos.json"));
        limits.update(old -> new Qos.Settings(true, onePerHour, false, List.of(), false, 1, List.of()));
        Config config = new Config();
        Broker broker = new Broker(() -> config);
        try {
            broker.qos(limits);
            Client from = device(broker);
            Client to = device(broker);
            for (String uid : List.of("ONE", "ONE", "TWO")) {
                broker.publish(new Message(position(uid), from, from.identity().inGroups()));
            }
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (to.sent.get() < 2 && System.nanoTime() < end) {
                Thread.onSpinWait();
            }
            assertEquals(2, to.sent.get(), "the limit was not used");
            assertEquals(2, broker.routedCount());
            broker.addRemote(from, "", "NOBODY");
            assertEquals(null, broker.byUid(""), "a contact without a name was kept");
        } finally {
            broker.shutdown();
        }
    }
}
