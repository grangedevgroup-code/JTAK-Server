package org.jtak.fed;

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
}
