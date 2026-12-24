package org.jtak.fed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

/** How hub rules match names, event types and nodes, and which policies are refused. */
class HubRulesTest {
    private static final FedHub.Peer PARTNER = new FedHub.Peer("Fire (10.0.0.9)", "ab12", "cd34", "tokens");

    @Test
    void namesMatchWithWildcardsAndCommonNames() {
        for (String pattern : new String[] {null, "", "*", "fire", "FIRE", "f?re", "fire (10.*", "fi*"}) {
            assertTrue(FedHub.nameMatches(pattern, PARTNER.name()), pattern);
        }
        assertTrue(FedHub.nameMatches("fire", "link-fire"));
        assertFalse(FedHub.nameMatches("police", PARTNER.name()) || FedHub.nameMatches("fir", PARTNER.name()) || FedHub.nameMatches("fire", null));
    }

    @Test
    void eventTypesMatchWholeOrByTheirStart() {
        assertTrue(FedHub.typeMatches("a-f-G", List.of("", "b-*", "a-*")) && FedHub.typeMatches("a-f-G", List.of("a-f-G")));
        assertFalse(FedHub.typeMatches("a-f-G", List.of("a-f", " ")) || FedHub.typeMatches("", List.of("a-*")));
        assertTrue(FedHub.typeMatches("", List.of("*")));
    }

    @Test
    void nodesMatchTheConnectionTheyDescribe() {
        for (Map<String, Object> node : List.of(Json.map("type", "ca", "caFingerprint", "CD:34"), Json.map("type", "token", "id", "tokens"),
                Json.map("type", "federate", "federate", "AB:12"), Json.map("type", "outgoing", "federate", "fire"))) {
            assertTrue(FedHub.nodeMatches(node, PARTNER), node.toString());
            assertFalse(FedHub.nodeMatches(node, new FedHub.Peer("Police", "", "", "")), node.toString());
        }
        assertFalse(FedHub.nodeMatches(Json.map("type", "federate"), PARTNER) || FedHub.nodeMatches(Json.map("type", "other"), PARTNER));
    }

    @Test
    void theSameServerIsKnownByItsCertificateOrItsName() {
        assertEquals(PARTNER, FedHub.Peer.of(PARTNER.toMap()));
        assertTrue(PARTNER.isSameServer(new FedHub.Peer("Renamed", "ab12", "", "")));
        assertTrue(PARTNER.isSameServer(new FedHub.Peer(PARTNER.name(), "", "", "")));
        assertFalse(PARTNER.isSameServer(new FedHub.Peer(PARTNER.name(), "ff00", "", "")));
        FedHub.Peer unknown = FedHub.Peer.of(Map.of());
        assertFalse(unknown.isSameServer(unknown));
    }

    private static String refusal(Object nodes, Object edges) {
        return assertThrows(IllegalArgumentException.class, () -> FedHub.validate(Json.map("nodes", nodes, "edges", edges))).getMessage();
    }

    @Test
    void unusablePoliciesAreExplained() {
        Map<String, Object> node = Json.map("id", "a", "type", "token");
        assertEquals("Federation hub node id a is used twice.", refusal(List.of(node, node), List.of()));
        assertEquals("Federation hub CA node Fire needs a CA fingerprint.", refusal(List.of(Json.map("id", "a", "name", "Fire", "type", "ca")), List.of()));
        assertEquals("Federation hub node a needs a federate name or certificate fingerprint.", refusal(List.of(Json.map("id", "a", "type", "outgoing")), List.of()));
        assertTrue(refusal(List.of(node), List.of(Json.map("from", "a", "to", "a", "filter", "some"))).contains("unknown filter \"some\""));
        assertTrue(refusal(List.of(node), List.of(Json.map("from", "a", "to", "a", "disallowedGroupSets", List.of("staff")))).contains("unknown group set \"staff\""));
        assertFalse(Json.str(Json.objects(FedHub.validate(Json.map("nodes", List.of(Json.map("type", "token")))), "nodes").getFirst(), "id", "").isEmpty());
    }
}
