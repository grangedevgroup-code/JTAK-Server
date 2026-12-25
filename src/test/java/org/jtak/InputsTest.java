package org.jtak;

import java.util.List;
import java.util.Map;
import org.jtak.core.Inputs;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Extra listeners an administrator adds, and the settings that are refused. */
class InputsTest {
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static Map<String, Object> input(String name, String protocol, int port, Object... more) {
        Map<String, Object> def = Json.map("name", name, "protocol", protocol, "port", port, "enabled", true);
        def.putAll(Json.map(more));
        return def;
    }

    private static String problem(Map<String, Object> def) {
        return String.valueOf(live.server.inputs.validate(def, null));
    }

    @Test
    void settingsThatCannotWorkAreExplained() throws Exception {
        int port = ServerTest.freePort();
        Inputs in = live.server.inputs;
        in.save(input("radio", "udp", port), null);
        assertTrue(problem(input("", "tcp", port)).startsWith("a name of up to 100"));
        assertTrue(problem(input("a/b", "tcp", port)).startsWith("a name of up to 100"));
        assertTrue(problem(input("x", "carrier pigeon", port)).startsWith("protocol must be one of"));
        assertEquals("port must be between 1 and 65535", problem(input("x", "tcp", 0)));
        assertTrue(problem(input("x", "tls", live.config.tlsPort)).contains("built-in listener"));
        assertEquals("another input or data feed already uses that name or id", problem(input("RADIO", "tcp", port)));
        assertEquals("port " + port + " is already used by radio", problem(input("x", "udp", port)));
        assertEquals("null", problem(input("x", "tcp", port)), "TCP and UDP may share a port number");
        for (String group : List.of("10.0.0.1", "no such group address", "")) {
            assertEquals("a multicast input needs a multicast group address", problem(input("x", "mcast", port + 1, "group", group)));
        }
        assertEquals("invalid group name a\nb", problem(input("x", "tcp", port, "filterGroups", List.of("a\nb"))));
        assertTrue(in.delete(in.find("radio", false)));
        assertNull(in.find("radio", false));
    }

    @Test
    void everyKindOfListenerOpensAndCloses() throws Exception {
        Inputs in = live.server.inputs;
        for (String protocol : List.of("tcp", "stcp", "tls", "ssl", "udp", "mcast")) {
            Map<String, Object> def = in.save(input("test " + protocol, protocol, ServerTest.freePort(), "group", "239.2.3.99"), null);
            assertTrue(in.running(def), protocol + " did not start");
            def.put("enabled", false);
            assertTrue(!in.running(in.save(def, Inputs.keyOf(def))), protocol + " did not stop");
        }
        assertTrue(in.inputs().size() >= 6);
    }

    @Test
    void aRenamedInputKeepsItsPort() throws Exception {
        Inputs in = live.server.inputs;
        Map<String, Object> before = in.save(input("before", "tcp", ServerTest.freePort()), null);
        Map<String, Object> after = new java.util.LinkedHashMap<>(before);
        after.put("name", "after");
        assertNull(in.validate(after, Inputs.keyOf(before)));
        in.save(after, Inputs.keyOf(before));
        assertNull(in.find("before", false));
        assertTrue(in.running(in.find("after", false)), "the renamed input could not open its own port");
    }

    @Test
    void aFeedIsKnownByItsId() {
        Inputs in = live.server.inputs;
        in.save(Json.map("kind", "feed", "uuid", "feed-1", "name", "Weather", "type", "API"), null);
        assertEquals("Weather", in.feedName("feed-1"));
        assertNull(in.feedName("Weather"), "a name is not an id");
        assertNull(in.feedName(null));
        assertNotNull(in.find("weather", true));
        assertNull(in.find("weather", false));
    }
}
