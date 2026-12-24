package org.jtak.auth;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** Who a connection or request belongs to and which groups it reads from and writes to. */
public record Identity(String name, boolean admin, Set<String> inGroups, Set<String> outGroups, String via) {
    public Identity {
        inGroups = Collections.unmodifiableSet(new LinkedHashSet<>(inGroups));
        outGroups = Collections.unmodifiableSet(new LinkedHashSet<>(outGroups));
    }

    public static Identity anonymous(String group) {
        return new Identity("anonymous", false, Set.of(group), Set.of(group), "anonymous");
    }

    /** The same person and groups without administrator rights. */
    public Identity withoutAdmin() {
        return admin ? new Identity(name, false, inGroups, outGroups, via) : this;
    }

    public boolean anonymous() {
        return via.equals("anonymous");
    }

    /** True when a message written by this identity may be read by the other. */
    public boolean canReach(Identity reader) {
        for (String g : inGroups) {
            if (reader.outGroups.contains(g)) {
                return true;
            }
        }
        return false;
    }

    public Set<String> allGroups() {
        Set<String> s = new LinkedHashSet<>(inGroups);
        s.addAll(outGroups);
        return s;
    }
}
