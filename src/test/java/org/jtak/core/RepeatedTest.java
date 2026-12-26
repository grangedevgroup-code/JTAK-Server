package org.jtak.core;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.jtak.Config;
import org.jtak.cot.CotEvent;
import org.jtak.store.Collection;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Who gets the objects an administrator chose to repeat. */
class RepeatedTest {
    private static final Set<String> TEAM = Set.of("Blue");
    private static final int FIVE_MINUTES = 300;

    @TempDir
    Path dir;
    private final Config config = new Config();
    private final Broker broker = new Broker(() -> config);
    private Repeated repeated;

    @BeforeEach
    void open() throws Exception {
        Collection saved = new Collection(dir.resolve("repeated.jsonl"));
        saved.put("DAMAGED", Json.map("uid", "DAMAGED", "xml", "<event", "everyone", true));
        saved.close();
        repeated = new Repeated(dir, broker);
    }

    @AfterEach
    void close() throws Exception {
        broker.shutdown();
        repeated.close();
    }

    private void repeat(String uid, Set<String> groups, boolean everyone, String recipient) {
        CotEvent e = CotEvent.create(uid, "b-m-p-s-m", 1);
        if (!recipient.isEmpty()) {
            e.detail.add("marti").add("dest").attr("callsign", recipient);
        }
        Message m = new Message(e, null, groups);
        m.everyone = everyone;
        assertEquals((long) FIVE_MINUTES, repeated.add(m, "chief").get("lifetimeSec"), "an object would vanish before it is sent again");
    }

    // The objects of this test that a device got, without the positions that devices send each other.
    private static List<String> objects(DeliveryTest.Received device) {
        return device.ids.stream().filter(id -> id.startsWith("FOR-")).sorted().toList();
    }

    @Test
    void repeatedObjectsReachOnlyTheirAudience() throws Exception {
        repeat("FOR-ALL", Set.of(), true, "");
        repeat("FOR-TEAM", TEAM, false, "");
        repeat("FOR-NOBODY", Set.of(), false, "");
        repeat("FOR-REMY", TEAM, false, "REMY");
        DeliveryTest.Received remy = new DeliveryTest.Received();
        DeliveryTest.Received blair = new DeliveryTest.Received();
        Client toRemy = DeliveryTest.device(broker, "REMY", remy);
        Client toBlair = DeliveryTest.device(broker, "BLAIR", blair);
        DeliveryTest.await(() -> remy.ids.containsAll(List.of("FOR-ALL", "FOR-TEAM", "FOR-REMY")) && blair.ids.containsAll(List.of("FOR-ALL", "FOR-TEAM")), "a repeated object was not sent on connecting");
        remy.ids.clear();
        blair.ids.clear();
        repeated.repeatAll();
        Message last = new Message(CotEvent.create("LAST", "a-n-G", 60), null, TEAM);
        assertTrue(toRemy.send(last) && toBlair.send(last));
        DeliveryTest.await(() -> remy.ids.contains("LAST") && blair.ids.contains("LAST"), "nothing more was sent");
        assertEquals(List.of("FOR-ALL", "FOR-REMY", "FOR-TEAM"), objects(remy));
        assertEquals(List.of("FOR-ALL", "FOR-TEAM"), objects(blair), "a device got an object that is not for it");
        assertTrue(repeated.remove("FOR-NOBODY"));
        assertFalse(repeated.remove("FOR-NOBODY"));
        assertTrue(toBlair.send(new Message(CotEvent.create("END", "a-n-G", 60), null, TEAM)));
        DeliveryTest.await(() -> blair.ids.contains("END"), "nothing more was sent");
        assertEquals("END", blair.ids.get(blair.ids.indexOf("LAST") + 1), "a device was told about an object it could not see");
    }
}
