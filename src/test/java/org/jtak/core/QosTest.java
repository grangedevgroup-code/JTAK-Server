package org.jtak.core;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Limits on how much each device may send and receive. */
class QosTest {
    private static final int HOUR_SECONDS = 3600;
    private static final List<Qos.Rule> ONE_PER_HOUR = List.of(new Qos.Rule(0, HOUR_SECONDS));
    private static final List<Qos.Rule> OFF = List.of(new Qos.Rule(0, 0));
    @TempDir
    Path dir;

    private Qos qos(Qos.Settings s) throws Exception {
        Qos q = new Qos(dir.resolve("qos.json"));
        q.update(old -> s);
        return q;
    }

    private static Client client() {
        return new Client("tcp", "test", null, null, 1);
    }

    private static CotEvent position(String uid) {
        CotEvent e = CotEvent.create(uid, "a-f-G-U-C", 60);
        e.detail.add("contact").attr("callsign", uid).attr("endpoint", "*:-1:stcp");
        return e;
    }

    @Test
    void aFloodStopsAtTheLimitButAlertsPass() throws Exception {
        Qos q = qos(new Qos.Settings(false, OFF, false, OFF, true, HOUR_SECONDS, List.of(new Qos.Rule(0, 2))));
        Client c = client();
        assertTrue(q.allowRead(c, position("a"), 1) && q.allowRead(c, position("b"), 1));
        assertFalse(q.allowRead(c, position("c"), 1));
        for (String type : new String[] {"b-a-o-tbl", "t-x-c-t", "b-t-f"}) {
            assertTrue(q.allowRead(c, CotEvent.create("x", type, 60), 1), type);
        }
        assertTrue(q.allowRead(client(), position("d"), 1), "each device has its own count");
        q.forget(c);
        assertTrue(q.allowRead(c, position("e"), 1));
    }

    @Test
    void positionsAreSpacedOutInBothDirections() throws Exception {
        Qos q = qos(new Qos.Settings(true, ONE_PER_HOUR, true, ONE_PER_HOUR, false, 1, OFF));
        Client c = client();
        assertTrue(q.allowRead(c, position("a"), 1));
        assertFalse(q.allowRead(c, position("a"), 1));
        assertTrue(q.allowRead(c, CotEvent.create("m", "b-m-p-s-m", 60), 1), "only positions are spaced out");
        assertTrue(q.allowDelivery(c, position("a"), 1) && q.allowDelivery(c, position("b"), 1));
        assertFalse(q.allowDelivery(c, position("a"), 1));
        assertTrue(q.allowDelivery(c, CotEvent.create("a", "b-t-f", 60), 1));
    }

    @Test
    void aLimitOfZeroMeansNoLimit() throws Exception {
        Qos q = qos(new Qos.Settings(true, OFF, true, OFF, true, 1, OFF));
        Client c = client();
        for (int i = 0; i < 3; i++) {
            assertTrue(q.allowRead(c, position("a"), 1) && q.allowDelivery(c, position("a"), 1));
        }
    }

    @Test
    void theRuleWithTheHighestCountReachedApplies() {
        List<Qos.Rule> rules = List.of(new Qos.Rule(100, 2), new Qos.Rule(10, 1), new Qos.Rule(1000, 3));
        assertNull(Qos.active(rules, 9));
        assertEquals(1, Qos.active(rules, 10).limit());
        assertEquals(2, Qos.active(rules, 999).limit());
        assertEquals(3, Qos.active(rules, 5000).limit());
    }

    @Test
    void settingsSurviveARestart() throws Exception {
        Qos.Settings s = new Qos.Settings(true, ONE_PER_HOUR, false, List.of(new Qos.Rule(5, 6)), true, 7, List.of(new Qos.Rule(8, 9)));
        qos(s);
        assertEquals(s, new Qos(dir.resolve("qos.json")).settings());
    }

    @Test
    void unreadableSettingsFallBackToTheDefaults() throws Exception {
        Qos.Settings defaults = new Qos(dir.resolve("none.json")).settings();
        Path file = dir.resolve("broken.json");
        Files.writeString(file, "{\"deliveryEnabled\": tru");
        assertEquals(defaults, new Qos(file).settings());
        Files.writeString(file, "{\"dosIntervalSeconds\": -5, \"dosRules\": [\"x\"], \"readRules\": {}}");
        Qos.Settings odd = new Qos(file).settings();
        assertEquals(defaults.dosRules(), odd.dosRules());
        assertEquals(1, odd.dosIntervalSeconds());
    }

    @Test
    void rulesFromTheDashboardAreChecked() {
        Object good = Json.parse("[{\"clientThresholdCount\":3,\"reportingRateLimitSeconds\":4}]");
        assertEquals(List.of(new Qos.Rule(3, 4)), Qos.parseRateRules(good));
        for (Object bad : new Object[] {null, List.of(), Map.of(), List.of(Map.of("clientThresholdCount", -1))}) {
            assertThrows(IllegalArgumentException.class, () -> Qos.parseRateRules(bad));
        }
    }
}
