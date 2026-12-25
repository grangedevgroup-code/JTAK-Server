package org.jtak.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Who a connection or request belongs to, its active groups and the ones the person turned off as name|IN or name|OUT. */
public record Identity(String name, boolean admin, Set<String> inGroups, Set<String> outGroups, String via,
        Set<String> switchedOff) {
    private static final int WEB_UID_BYTES = 8;

    public Identity {
        switchedOff = Collections.unmodifiableSet(new LinkedHashSet<>(switchedOff));
        inGroups = Collections.unmodifiableSet(new LinkedHashSet<>(inGroups));
        outGroups = Collections.unmodifiableSet(new LinkedHashSet<>(outGroups));
    }

    public Identity(String name, boolean admin, Set<String> inGroups, Set<String> outGroups, String via) {
        this(name, admin, inGroups, outGroups, via, Set.of());
    }

    public static Identity anonymous(String group) {
        return new Identity("anonymous", false, Set.of(group), Set.of(group), "anonymous");
    }

    /** The same person and groups without administrator rights. */
    public Identity withoutAdmin() {
        return admin ? new Identity(name, false, inGroups, outGroups, via, switchedOff) : this;
    }

    /** The uid this person's chat messages carry when they are sent from the web. */
    public String webUid() {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8));
            return "JTAK-WEB-" + HexFormat.of().formatHex(h, 0, WEB_UID_BYTES);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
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

    /** The groups the person turned off in one direction, which is IN or OUT. */
    public List<String> switchedOff(String direction) {
        String end = "|" + direction;
        return switchedOff.stream().filter(k -> k.endsWith(end)).map(k -> k.substring(0, k.length() - end.length())).toList();
    }

    /** Every group the person belongs to in one direction, turned off or not. */
    public Set<String> memberships(String direction) {
        Set<String> all = new LinkedHashSet<>(direction.equals("IN") ? inGroups : outGroups);
        all.addAll(switchedOff(direction));
        return all;
    }

    /** The groups that can see what this person stores, which stay their own when all of them are turned off. */
    public List<String> storageGroups(String fallback) {
        for (Collection<String> groups : List.of(inGroups, switchedOff("IN"), outGroups, switchedOff("OUT"))) {
            if (!groups.isEmpty()) {
                return List.copyOf(groups);
            }
        }
        return List.of(fallback);
    }

    public Set<String> allGroups() {
        Set<String> s = new LinkedHashSet<>(inGroups);
        s.addAll(outGroups);
        return s;
    }
}
