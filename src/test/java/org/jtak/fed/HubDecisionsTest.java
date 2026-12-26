package org.jtak.fed;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jtak.Server;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the hub lets pass between links, one rule and one node at a time. */
class HubDecisionsTest {
    private static final String FIRE = "ab12";
    private static final String POLICE = "cd34";
    private static final int QUEUE = 10;

    private Server server;
    private FedHub hub;
    private Client fire;
    private Client police;

    @BeforeEach
    void start() throws Exception {
        server = FederatePeerTest.quiet("Hub");
        hub = server.federation.hub();
        fire = link("fire", "10.0.0.8:1");
        police = link("", "police");
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private Client link(String callsign, String remote) {
        Client c = new Client("link", remote, Identity.anonymous("__ANON__"), FederatePeerTest.recorder(new ArrayList<>()), QUEUE);
        c.callsign = callsign;
        assertTrue(server.broker.register(c));
        return c;
    }

    private boolean passes(String type, boolean everyone, String... groups) {
        Message m = new Message(CotEvent.create("ANY", type, 60), fire, Set.of(groups));
        m.everyone = everyone;
        return hub.allows(m, police);
    }

    private static Map<String, Object> node(String id, String federate, Object... more) {
        Map<String, Object> n = Json.map("id", id, "type", "outgoing", "federate", federate);
        n.putAll(Json.map(more));
        return n;
    }

    private void graph(List<Object> nodes, Object... edges) throws IOException {
        hub.setPolicy(Json.map("enabled", true, "nodes", nodes, "edges", List.of(edges)));
    }

    @Test
    void rulesLookAtBothNamesAndTheType() throws Exception {
        for (Map<String, Object> rule : List.of(Json.map("from", "fire", "to", "medic"), Json.map("from", "medic", "to", "police"), Json.map("types", List.of("b-*")))) {
            hub.setPolicy(Json.map("enabled", true, "rules", List.of(rule)));
            assertFalse(passes("a-f-G", false, "Blue"), rule.toString());
        }
        hub.setPolicy(Json.map("enabled", true, "rules", List.of(Json.map("from", "fire", "to", "police", "types", List.of("a-*")))));
        assertTrue(passes("a-f-G", false, "Blue"));
        assertTrue(hub.allows(new Message(CotEvent.create("ANY", "a-f-G", 60), null, Set.of()), police), "a message of this server was held back");
    }

    @Test
    void aGroupOfPartnersMayTalkToEachOther() throws Exception {
        List<Object> both = List.of(node("all", "*", "interconnected", true));
        graph(both);
        assertTrue(passes("a-f-G", false, "Blue"));
        graph(List.of(node("all", "*"), node("one", "fire", "interconnected", true), node("two", "police", "interconnected", true)));
        assertFalse(passes("a-f-G", false, "Blue"));
        graph(List.of(node("one", "fire", "interconnected", true)));
        assertFalse(passes("a-f-G", false, "Blue"), "a partner that no node names was let through");
        graph(List.of(node("two", "police", "interconnected", true)));
        assertFalse(passes("a-f-G", false, "Blue"), "a partner that no node names was let through");
    }

    @Test
    void anEdgeFiltersTypesAndGroups() throws Exception {
        List<Object> nodes = List.of(node("one", "fire"), node("two", "police"));
        graph(nodes, Json.map("from", "one", "to", "two", "types", List.of("a-*"), "filter", "disallowed", "disallowedGroups", List.of("Secret")));
        assertTrue(passes("a-f-G", false, "Blue"));
        assertFalse(passes("a-f-G", false, "Blue", "Secret") || passes("b-m-p", false, "Blue"));
        graph(nodes, Json.map("from", "two", "to", "one"), Json.map("from", "one", "to", "one"));
        assertFalse(passes("a-f-G", false, "Blue"), "an edge worked backwards");
        graph(nodes, Json.map("from", "one", "to", "two", "filter", "allowed", "allowedGroups", List.of("__ANON__")));
        assertTrue(passes("a-f-G", true, "Blue"), "a message for everyone was held back");
        assertFalse(passes("a-f-G", false, "Blue"));
    }

    @Test
    void aTokenCountsUntilItExpires() throws Exception {
        long now = Instant.now().getEpochSecond();
        List<Object> tokens = List.of(Json.map("id", "old", "expires", now - 1), Json.map("id", "new", "expires", now + 60), Json.map("id", "always"));
        hub.setPolicy(Json.map("enabled", true, "nodes", List.of(Json.map("id", "allies", "type", "token", "tokens", tokens),
                Json.map("id", "ca", "type", "ca", "caFingerprint", FIRE, "allowTokenAuth", true), Json.map("id", "no", "type", "ca", "caFingerprint", POLICE))));
        for (String id : List.of("new", "always")) {
            assertTrue(hub.tokenAllowed(Json.map("grp", "allies", "jti", id)), id);
        }
        for (String id : List.of("old", "never")) {
            assertFalse(hub.tokenAllowed(Json.map("grp", "allies", "jti", id)), id);
        }
        assertTrue(hub.tokenAllowed(Json.map("caFingerprint", FIRE)));
        assertFalse(hub.tokenAllowed(Json.map("caFingerprint", POLICE)) || hub.tokenAllowed(Json.map("caFingerprint", "ef56")));
    }

    @Test
    void linksAreListedWithTheirNodes() throws Exception {
        graph(List.of(node("one", "fire")));
        List<Map<String, Object>> links = hub.connections();
        assertEquals(List.of("fire", "police"), links.stream().map(m -> m.get("name")).toList());
        assertEquals(List.of("link", List.of("one"), false), List.of(links.getFirst().get("kind"), links.getFirst().get("nodes"), links.getFirst().containsKey("direction")));
        assertTrue(server.federation.missionAllowed(fire, "Any"));
    }
}
