package org.jtak.fed;

import org.jtak.Server;
import org.jtak.auth.Identity;
import org.jtak.core.Message;
import org.jtak.util.Json;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Works out which groups and rules apply to each federate. */
final class FedPolicies {
    private final Server server;
    private final Federation federation;

    FedPolicies(Server server, Federation federation) {
        this.server = server;
        this.federation = federation;
    }

    /** The rules that apply to a live session now. */
    Federation.Policy current(Map<String, Object> c, Federation.Session s) {
        Federation.Policy old = s.policy;
        for (Federation.Link l : federation.links.values()) {
            if (l.session == s) {
                return linkPolicy(c, l, old.id(), old.caFingerprint());
            }
        }
        return policy(c, old.id(), old.name(), old.caFingerprint(), List.of());
    }

    /** The rules for the federate at the other end of a link, which keeps the name of the link. */
    Federation.Policy linkPolicy(Map<String, Object> c, Federation.Link l, String id, String caFp) {
        return policy(c, id, l.name, caFp, Json.strings(l.cfg, "groups")).named(l.name);
    }

    Federation.Policy policy(Map<String, Object> c, String id, String name, String caFp, List<String> linkGroups) {
        List<String> in = Json.strings(c, "groups");
        List<String> out = Json.strings(c, "groups");
        if (!linkGroups.isEmpty()) {
            in = linkGroups;
            out = linkGroups;
        }
        int maxHops = (int) Json.num(c, "maxHops", 4);
        Map<String, Object> ca = FedConfig.federateCa(c, caFp);
        if (ca != null) {
            if (!Json.strings(ca, "inboundGroups").isEmpty()) {
                in = Json.strings(ca, "inboundGroups");
            }
            if (!Json.strings(ca, "outboundGroups").isEmpty()) {
                out = Json.strings(ca, "outboundGroups");
            }
            if (Json.num(ca, "maxHops", 0) > 0) {
                maxHops = (int) Json.num(ca, "maxHops", 0);
            }
        }
        Map<String, List<String>> groupMap = Map.of();
        Map<String, Integer> hopLimits = Map.of();
        boolean auto = false;
        boolean fallback = false;
        boolean noAlerts = false;
        boolean noArchive = false;
        boolean disabled = false;
        Map<String, Object> f = FedConfig.federate(c, id, name);
        if (f != null) {
            if (!Json.strings(f, "inboundGroups").isEmpty()) {
                in = Json.strings(f, "inboundGroups");
            }
            if (!Json.strings(f, "outboundGroups").isEmpty()) {
                out = Json.strings(f, "outboundGroups");
            }
            Map<String, List<String>> gm = new java.util.LinkedHashMap<>();
            Map<String, Object> raw = Json.obj(f, "groupMap");
            for (String k : raw.keySet()) {
                gm.put(k, Json.strings(raw, k));
            }
            groupMap = gm;
            auto = Json.bool(f, "automaticGroupMapping", false);
            fallback = Json.bool(f, "fallbackWhenNoGroupMappings", false);
            if (Json.num(f, "maxHops", 0) > 0) {
                maxHops = (int) Json.num(f, "maxHops", 0);
            }
            if (Json.bool(f, "useGroupHopLimiting", false)) {
                Map<String, Integer> hl = new java.util.LinkedHashMap<>();
                Map<String, Object> rawHl = Json.obj(f, "groupHopLimits");
                for (String k : rawHl.keySet()) {
                    hl.put(k, (int) Json.num(rawHl, k, 0));
                }
                hopLimits = hl;
            }
            noAlerts = Json.bool(f, "noAlerts", false);
            noArchive = Json.bool(f, "noArchive", false);
            disabled = Json.bool(f, "disabled", false);
            if (!Json.str(f, "name", "").isEmpty() && linkGroups.isEmpty()) {
                name = Json.str(f, "name", "");
            }
        }
        for (String g : in) {
            server.directory.ensureGroup(g);
        }
        for (String g : out) {
            server.directory.ensureGroup(g);
        }
        return new Federation.Policy(id, name, caFp, List.copyOf(in), List.copyOf(out), groupMap, auto, fallback,
                Math.max(1, maxHops), hopLimits, noAlerts, noArchive, disabled);
    }

    static Identity identity(Federation.Policy p) {
        return new Identity("federate:" + p.name(), false, new LinkedHashSet<>(p.in()), new LinkedHashSet<>(p.out()), "federation");
    }

    /** Local groups for an event that arrived with the remote server's group names, or null to drop it. */
    Set<String> inboundGroups(Federation.Policy p, List<String> remote) {
        if (remote.isEmpty()) {
            return new LinkedHashSet<>(p.in());
        }
        Set<String> mapped = new LinkedHashSet<>();
        for (String g : remote) {
            List<String> locals = p.groupMap().get(g);
            if (locals != null) {
                mapped.addAll(locals);
            } else if (p.auto() || p.in().contains(g)) {
                mapped.add(g);
            }
        }
        if (!mapped.isEmpty()) {
            return mapped;
        }
        if (!p.groupMap().isEmpty() && !p.fallback() && !p.auto()) {
            return null;
        }
        return new LinkedHashSet<>(p.in());
    }

    /** Remote group names to send a message with, or null when hop limits stop it. */
    static List<String> outboundGroups(Federation.Policy p, Message m, long hops) {
        List<String> groups = new ArrayList<>();
        for (String g : p.out()) {
            if (m.everyone || m.groups.contains(g)) {
                groups.add(g);
            }
        }
        if (p.hopLimits().isEmpty()) {
            return groups;
        }
        List<String> kept = new ArrayList<>();
        for (String g : groups) {
            Integer lim = p.hopLimits().get(g);
            if (lim == null || lim <= 0 || hops <= lim) {
                kept.add(g);
            }
        }
        return kept.isEmpty() && !groups.isEmpty() ? null : kept;
    }
}
