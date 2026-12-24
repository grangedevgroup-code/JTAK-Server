package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jtak.fed.HubAccess;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The federation hub page's own calls, its tokens and the group filters of its rules. */
class FedHubPagesTest {
    private static final String POLICY = "/api/fedhub/policy";
    private static final String TOKENS = "/api/fedhub/nodes/partners/tokens";
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        live = new LiveServer(c -> {
        });
    }

    @AfterEach
    void stop() {
        live.close();
    }

    private Map<String, Object> claims(String token) {
        return live.server.federation.tokens().verify(token);
    }

    @Test
    void policiesAndTokensAreManagedFromThePage() throws Exception {
        live.expect(403, BLUE, "GET", POLICY, "");
        live.expect(400, ADMIN, "PUT", POLICY, "not json", "Send the federation hub policy as JSON.");
        live.expect(400, ADMIN, "PUT", POLICY, "{\"nodes\":[{\"id\":\"x\",\"type\":\"other\"}]}", "unknown type");
        String policy = Json.write(Json.map("enabled", true, "nodes", List.of(Json.map("id", "partners", "name", "Partners", "type", "token"),
                Json.map("id", "root", "type", "ca", "caFingerprint", "AA:BB", "allowTokenAuth", true))));
        live.expect(200, ADMIN, "PUT", POLICY, policy, "\"partners\"");
        live.expect(200, ADMIN, "GET", POLICY, "", "\"enabled\":true", "Partners");
        live.expect(200, ADMIN, "GET", "/api/fedhub/connections", "", "[]");
        live.expect(200, ADMIN, "GET", "/api/fedhub/groups", "", "Blue", "Red");
        live.expect(400, ADMIN, "POST", TOKENS, "", "Give the token a name.");
        live.expect(400, ADMIN, "POST", TOKENS, "not json", "expected a JSON object");
        live.expect(404, ADMIN, "POST", "/api/fedhub/nodes/root/tokens", "{\"name\":\"x\"}", "No token group with that id.");
        Map<String, Object> made = Json.parseObject(live.expect(200, ADMIN, "POST", TOKENS, "{\"name\":\"county\",\"expiration\":3600}", "\"token\""));
        var hub = live.server.federation.hub();
        Map<String, Object> claims = claims(Json.str(made, "token", ""));
        assertTrue(HubAccess.tokenAllowed(hub, claims));
        assertTrue(HubAccess.tokenAllowed(hub, Json.map("caFingerprint", "aabb")));
        for (Map<String, Object> other : List.of(Json.map(), Json.map("caFingerprint", "ccdd"), Json.map("grp", "root"), Json.map("grp", "none"), Json.map("grp", "partners", "jti", "other"))) {
            assertFalse(HubAccess.tokenAllowed(hub, other), other.toString());
        }
        live.expect(200, ADMIN, "DELETE", TOKENS + "/" + Json.str(made, "id", ""), "", "true");
        live.expect(404, ADMIN, "DELETE", TOKENS + "/" + Json.str(made, "id", ""), "", "No token with that id");
        assertFalse(HubAccess.tokenAllowed(hub, claims), "a deleted token still works");
        live.expect(200, ADMIN, "PUT", POLICY, "{\"enabled\":false}");
        assertFalse(HubAccess.tokenAllowed(hub, Json.map("caFingerprint", "aabb")));
    }

    @Test
    void rulesFilterByGroupsAndGroupSets() throws Exception {
        var hub = live.server.federation.hub();
        hub.setPolicy(Json.map("groupSets", Json.map("staff", List.of("Blue", "White"))));
        Map<String, Object> rule = Json.map("filter", "both", "allowedGroupSets", List.of("staff"), "disallowedGroups", List.of("Red"));
        assertEquals(List.of(true, false, false), List.of(HubAccess.passes(hub, rule, Set.of("Blue")), HubAccess.passes(hub, rule, Set.of("Blue", "Red")), HubAccess.passes(hub, rule, Set.of("Green"))));
        rule.put("filter", "allowed");
        assertTrue(HubAccess.passes(hub, rule, Set.of("White", "Red")));
        rule.put("filter", "disallowed");
        assertFalse(HubAccess.passes(hub, rule, Set.of("White", "Red")));
        rule.put("filter", "all");
        assertTrue(HubAccess.passes(hub, rule, Set.of("Red")));
    }
}
