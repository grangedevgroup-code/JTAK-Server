package org.jtak.fed;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Lets tests of other packages ask the hub what it would decide. */
public final class HubAccess {
    private HubAccess() {
    }

    public static boolean tokenAllowed(FedHub hub, Map<String, Object> claims) {
        return hub.tokenAllowed(claims);
    }

    public static boolean passes(FedHub hub, Map<String, Object> rule, Set<String> groups) {
        return hub.edgePasses(rule, groups);
    }

    /** Whether a mission from one certificate authority's federate may go to another's. */
    public static boolean allowsMission(FedHub hub, String fromAuthority, String toAuthority) {
        return hub.allowsMission(peer(fromAuthority, "one"), peer(toAuthority, "two"), List.of());
    }

    private static FedHub.Peer peer(String authority, String id) {
        return new FedHub.Peer("Server " + id, id, authority, "");
    }
}
