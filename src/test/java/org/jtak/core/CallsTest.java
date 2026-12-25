package org.jtak.core;

import org.jtak.Config;
import org.jtak.TestPorts;
import org.jtak.auth.Identity;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Call signaling between dashboard users: who can see and ring whom, joining, and passing WebRTC messages. */
class CallsTest {
    private static Identity user(String name, boolean admin, String... groups) {
        return new Identity(name, admin, Set.of(groups), Set.of(groups), "password");
    }

    private static Calls hub() {
        Config c = new Config();
        c.calls = new java.util.LinkedHashMap<>(Map.of("turnPort", -1));
        return new Calls(() -> c, () -> "192.0.2.10");
    }

    /** Drops every queued message and returns the last one of the given type, or null. */
    private static Map<String, Object> last(Calls.Conn c, String type) {
        Map<String, Object> found = null;
        String s;
        while ((s = c.out.poll()) != null) {
            Map<String, Object> m = Json.parseObject(s);
            if (type.equals(m.get("t"))) {
                found = m;
            }
        }
        return found;
    }

    @Test
    void presenceFollowsGroups() {
        Calls h = hub();
        Calls.Conn a = h.join(user("alice", false, "Red"), "jtak.example:8443");
        Calls.Conn b = h.join(user("bob", false, "Red"), "jtak.example:8443");
        Calls.Conn c = h.join(user("carol", false, "Blue"), "jtak.example:8443");
        Calls.Conn root = h.join(user("root", true, "Green"), "jtak.example:8443");
        assertEquals(List.of("bob", "root"), last(a, "presence").get("users"));
        assertEquals(List.of("alice", "bob", "carol"), last(root, "presence").get("users"));
        assertEquals(List.of("root"), last(c, "presence").get("users"));
        h.leave(b);
        assertEquals(List.of("root"), last(a, "presence").get("users"));
    }

    @Test
    void ringJoinSignalAndLeave() {
        Calls h = hub();
        Calls.Conn a = h.join(user("alice", false, "Red"), "h");
        Calls.Conn b = h.join(user("bob", false, "Red"), "h");
        Calls.Conn c = h.join(user("carol", false, "Blue"), "h");
        last(a, "x");
        last(b, "x");
        last(c, "x");

        h.message(a, "{\"t\":\"ring\",\"room\":\"room1234\",\"to\":[\"bob\",\"carol\"],\"video\":true}");
        Map<String, Object> ring = last(b, "ring");
        assertEquals("alice", ring.get("from"));
        assertEquals(true, ring.get("video"));
        assertNull(last(c, "ring"), "a user outside the caller's groups was rung");

        h.message(c, "{\"t\":\"join\",\"room\":\"room1234\"}");
        assertTrue(last(c, "error") != null, "an uninvited user joined the call");

        h.message(a, "{\"t\":\"join\",\"room\":\"room1234\"}");
        assertEquals(List.of(), last(a, "peers").get("peers"));
        h.message(b, "{\"t\":\"join\",\"room\":\"room1234\"}");
        assertEquals(List.of(Map.of("id", a.id, "user", "alice")), last(b, "peers").get("peers"));
        assertEquals(b.id, last(a, "joined").get("peer"));

        h.message(b, "{\"t\":\"signal\",\"to\":\"" + a.id + "\",\"data\":{\"description\":{\"type\":\"offer\",\"sdp\":\"v=0\"}}}");
        Map<String, Object> sig = last(a, "signal");
        assertEquals(b.id, sig.get("from"));
        assertEquals("offer", Json.obj(Json.obj(sig, "data"), "description").get("type"));

        h.message(c, "{\"t\":\"signal\",\"to\":\"" + a.id + "\",\"data\":{\"candidate\":{}}}");
        assertNull(last(a, "signal"), "someone outside the call could signal into it");

        h.message(b, "{\"t\":\"leave\"}");
        assertEquals(b.id, last(a, "left").get("peer"));
        assertEquals(1, h.status().get("calls"));
        h.leave(a);
        assertEquals(0, h.status().get("calls"));
    }

    @Test
    void callsAreCappedAndRoomIdsChecked() {
        Calls h = hub();
        Calls.Conn host = h.join(user("root", true, "G"), "h");
        StringBuilder to = new StringBuilder();
        Calls.Conn[] others = new Calls.Conn[Calls.MAX_ROOM];
        for (int i = 0; i < others.length; i++) {
            others[i] = h.join(user("u" + i, false, "G"), "h");
            to.append(i == 0 ? "" : ",").append("\"u").append(i).append('"');
        }
        h.message(host, "{\"t\":\"ring\",\"room\":\"../bad\",\"to\":[" + to + "]}");
        assertNull(last(others[0], "ring"), "a malformed room id was accepted");
        h.message(host, "{\"t\":\"ring\",\"room\":\"bigcall1\",\"to\":[" + to + "]}");
        h.message(host, "{\"t\":\"join\",\"room\":\"bigcall1\"}");
        for (int i = 0; i < others.length - 1; i++) {
            h.message(others[i], "{\"t\":\"join\",\"room\":\"bigcall1\"}");
        }
        Calls.Conn late = others[others.length - 1];
        last(late, "x");
        h.message(late, "{\"t\":\"join\",\"room\":\"bigcall1\"}");
        assertEquals("The call is full.", last(late, "error").get("error"));
    }

    @Test
    void parsesRelayRangeAndHost() {
        assertArrayEquals(new int[] {50000, 50010}, Calls.relayRange(" 50000 - 50010 "));
        assertArrayEquals(new int[] {49160, 49200}, Calls.relayRange("80-90"));
        assertArrayEquals(new int[] {49160, 49200}, Calls.relayRange("junk"));
        assertEquals("jtak.example", Calls.hostOnly("jtak.example:8443"));
        assertEquals("2001:db8::1", Calls.hostOnly("[2001:db8::1]:8443"));
        assertEquals("2001:db8::1", Calls.hostOnly("2001:db8::1"));
        assertTrue(hub().iceServers("jtak.example", "alice").isEmpty(), "ICE servers were offered with the relay off");
    }

    @Test
    void onlyInvitedPeopleDeclineOrRingInACall() {
        Calls h = hub();
        Calls.Conn a = h.join(user("alice", false, "Red"), "h");
        Calls.Conn b = h.join(user("bob", false, "Red"), "h");
        Calls.Conn c = h.join(user("carol", false, "Red"), "h");
        h.message(a, "{\"t\":\"ring\",\"room\":\"x\",\"to\":[\"bob\"]}");
        assertNull(last(b, "ring"), "a call with a bad name rang");
        h.message(a, "{\"t\":\"ring\",\"room\":\"room1234\",\"to\":[\"bob\"]}");
        h.message(a, "{\"t\":\"join\",\"room\":\"room1234\"}");
        last(b, "x");
        h.message(c, "{\"t\":\"ring\",\"room\":\"room1234\",\"to\":[\"bob\"]}");
        assertNull(last(b, "ring"), "someone outside the call rang others into it");
        h.message(c, "{\"t\":\"decline\",\"room\":\"room1234\"}");
        assertNull(last(a, "declined"), "someone outside the call declined it");
        h.message(b, "not json");
        h.message(b, "{\"t\":\"dance\",\"room\":\"room1234\"}");
        h.message(b, "{\"t\":\"decline\",\"room\":\"room1234\"}");
        assertEquals("bob", last(a, "declined").get("user"));
        h.message(a, "{\"t\":\"ring\",\"room\":\"room5678\",\"to\":[\"bob\"]}");
        h.message(b, "{\"t\":\"join\",\"room\":\"room1234\"}");
        last(b, "x");
        h.message(a, "{\"t\":\"join\",\"room\":\"room5678\"}");
        assertEquals("room1234", last(b, "left").get("room"), "joining a second call did not leave the first");
    }

    @Test
    void aBrowserIsOfferedEveryAddressOfTheRelay() throws Exception {
        Config c = new Config();
        c.address = "2001:db8::5";
        c.calls = new java.util.LinkedHashMap<>(Map.of("turnPort", TestPorts.free(), "relayAddress", "tak.example"));
        Calls h = new Calls(() -> c, () -> "127.0.0.1");
        try {
            h.apply();
            int port = h.turnPort();
            List<Map<String, Object>> ice = h.iceServers("tak.example:8443", "alice");
            assertEquals(List.of("stun:tak.example:" + port, "stun:[2001:db8::5]:" + port), ice.getFirst().get("urls"));
            assertEquals(2, ice.size());
            assertTrue(ice.getLast().get("username").toString().endsWith("alice"));
            c.address = "";
            c.calls.remove("relayAddress");
            assertEquals(List.of(), h.iceServers("localhost:8443", "alice"));
        } finally {
            h.close();
        }
    }
}
