package org.jtak.fed;

import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.util.Json;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** Federation hub mode: which federates and links may pass traffic to each other, as name rules or a node graph. */
public final class FedHub {
    private static final Set<String> EVERYONE = Set.of("__ANON__");
    // Missions and files are not map events, so only rules without event types or with "*" let them pass.
    private static final String NO_EVENT_TYPE = "";
    private static final Logger LOG = Logger.getLogger(FedHub.class.getName());
    private static final SecureRandom RANDOM = new SecureRandom();
    static final Set<String> NODE_TYPES = Set.of("ca", "token", "outgoing", "federate");
    static final Set<String> FILTERS = Set.of("", "all", "allowall", "allowed", "disallowed", "both", "allowedanddisallowed");

    private final Federation fed;
    private volatile Map<String, Object> policy;

    FedHub(Federation fed) {
        this.fed = fed;
        this.policy = normalized(Json.obj(fed.config.snapshot(), "hub"));
    }

    /** The policy with every list present, as the dashboard edits it. */
    static Map<String, Object> normalized(Map<String, Object> in) {
        Map<String, Object> p = new LinkedHashMap<>(in);
        p.put("enabled", Json.bool(in, "enabled", false));
        p.put("brokerOnly", Json.bool(in, "brokerOnly", false));
        p.put("denyUnlisted", Json.bool(in, "denyUnlisted", false));
        for (String k : new String[] {"rules", "nodes", "edges"}) {
            p.put(k, in.get(k) instanceof List<?> ? in.get(k) : new ArrayList<>());
        }
        p.put("groupSets", in.get("groupSets") instanceof Map<?, ?> ? in.get("groupSets") : new LinkedHashMap<>());
        return p;
    }

    public Map<String, Object> policy() {
        return Json.parseObject(Json.write(policy));
    }

    boolean enabled() {
        return Json.bool(policy, "enabled", false);
    }

    private boolean graph() {
        return enabled() && !Json.objects(policy, "nodes").isEmpty();
    }

    /** Who a connection is, as the policy's nodes and rules see it. */
    record Peer(String name, String id, String caFingerprint, String tokenGroup) {
        static Peer of(Map<String, Object> m) {
            return new Peer(Json.str(m, "name", ""), Json.str(m, "id", ""), Json.str(m, "caFingerprint", ""), Json.str(m, "tokenGroup", ""));
        }

        Map<String, Object> toMap() {
            return Json.map("name", name, "id", id, "caFingerprint", caFingerprint, "tokenGroup", tokenGroup);
        }

        boolean isSameServer(Peer other) {
            return id.isEmpty() || other.id.isEmpty() ? !name.isEmpty() && name.equals(other.name) : id.equals(other.id);
        }
    }

    /** True when a link name matches a rule pattern, which may use wildcards or the certificate's common name. */
    static boolean nameMatches(String pattern, String name) {
        String p = pattern == null ? "" : pattern.strip().toLowerCase(Locale.ROOT);
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (p.isEmpty() || p.equals("*")) {
            return true;
        }
        int paren = n.indexOf(" (");
        String cn = paren >= 0 ? n.substring(0, paren) : n;
        Pattern g = glob(p);
        return g.matcher(n).matches() || g.matcher(cn).matches() || p.equals(cn)
                || (n.startsWith("link-") && n.substring(5).equals(p));
    }

    private static Pattern glob(String p) {
        StringBuilder b = new StringBuilder();
        for (char ch : p.toCharArray()) {
            if (ch == '*') {
                b.append("[^/]*");
            } else if (ch == '?') {
                b.append("[^/]");
            } else {
                b.append(Pattern.quote(String.valueOf(ch)));
            }
        }
        return Pattern.compile(b.toString());
    }

    static boolean typeMatches(String type, List<String> patterns) {
        for (String raw : patterns) {
            String p = raw.strip();
            if (p.isEmpty()) {
                continue;
            }
            if (p.endsWith("*") ? type.startsWith(p.substring(0, p.length() - 1)) : type.equals(p)) {
                return true;
            }
        }
        return false;
    }

    static boolean nodeMatches(Map<String, Object> n, Peer p) {
        switch (Json.str(n, "type", "")) {
            case "ca" -> {
                String fp = FedConfig.norm(Json.str(n, "caFingerprint", ""));
                return !p.caFingerprint.isEmpty() && fp.equals(p.caFingerprint);
            }
            case "token" -> {
                return !p.tokenGroup.isEmpty() && p.tokenGroup.equals(Json.str(n, "id", ""));
            }
            case "outgoing", "federate" -> {
                String f = Json.str(n, "federate", "");
                if (f.isEmpty()) {
                    return false;
                }
                if (!p.id.isEmpty() && FedConfig.norm(f).equals(p.id)) {
                    return true;
                }
                return nameMatches(f, p.name);
            }
            default -> {
                return false;
            }
        }
    }

    List<String> nodesFor(Peer p) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> n : Json.objects(policy, "nodes")) {
            if (nodeMatches(n, p)) {
                out.add(Json.str(n, "id", ""));
            }
        }
        return out;
    }

    private Map<String, Object> node(String id) {
        for (Map<String, Object> n : Json.objects(policy, "nodes")) {
            if (Json.str(n, "id", "").equals(id)) {
                return n;
            }
        }
        return null;
    }

    private List<String> expand(Map<String, Object> e, String groups, String sets) {
        List<String> out = new ArrayList<>(Json.strings(e, groups));
        Map<String, Object> defs = Json.obj(policy, "groupSets");
        for (String s : Json.strings(e, sets)) {
            out.addAll(Json.strings(defs, s));
        }
        return out;
    }

    private static boolean intersects(Set<String> a, List<String> b) {
        for (String x : b) {
            if (a.contains(x)) {
                return true;
            }
        }
        return false;
    }

    boolean edgePasses(Map<String, Object> e, Set<String> groups) {
        List<String> allowed = expand(e, "allowedGroups", "allowedGroupSets");
        List<String> disallowed = expand(e, "disallowedGroups", "disallowedGroupSets");
        return switch (Json.str(e, "filter", "").strip().toLowerCase(Locale.ROOT)) {
            case "allowed" -> intersects(groups, allowed);
            case "disallowed" -> !intersects(groups, disallowed);
            case "both", "allowedanddisallowed" -> intersects(groups, allowed) && !intersects(groups, disallowed);
            default -> true;
        };
    }

    private boolean graphAllows(Peer src, Peer dst, Set<String> groups, String eventType) {
        List<String> from = nodesFor(src);
        List<String> to = nodesFor(dst);
        if (from.isEmpty() || to.isEmpty()) {
            return false;
        }
        for (String id : from) {
            Map<String, Object> n = node(id);
            if (n != null && Json.bool(n, "interconnected", false) && to.contains(id)) {
                return true;
            }
        }
        for (Map<String, Object> e : Json.objects(policy, "edges")) {
            if (!from.contains(Json.str(e, "from", "")) || !to.contains(Json.str(e, "to", ""))) {
                continue;
            }
            List<String> types = Json.strings(e, "types");
            if (!types.isEmpty() && !typeMatches(eventType, types)) {
                continue;
            }
            if (edgePasses(e, groups)) {
                return true;
            }
        }
        return false;
    }

    static boolean isLink(Client c) {
        return c != null && (c.kind.equals("federate") || c.kind.equals("link"));
    }

    /** True when the hub policy lets a message from a federate or link go to a target. */
    public boolean allows(Message m, Client target) {
        if (!enabled() || !isLink(m.from)) {
            return true;
        }
        if (!isLink(target)) {
            return !relayOnly();
        }
        return passes(fed.peerOf(m.from), fed.peerOf(target), m.everyone ? EVERYONE : m.groups, m.event.type);
    }

    /** True when federated traffic only passes through and is not kept for this server's own devices. */
    boolean relayOnly() {
        return enabled() && Json.bool(policy, "brokerOnly", false);
    }

    /** True when the hub policy lets a mission or file that came from one federate go to another. */
    boolean allowsMission(Peer src, Peer dst, List<String> groups) {
        return !enabled() || src.isSameServer(dst) || passes(src, dst, groups.isEmpty() ? EVERYONE : Set.copyOf(groups), NO_EVENT_TYPE);
    }

    private boolean passes(Peer src, Peer dst, Set<String> groups, String eventType) {
        if (graph() && graphAllows(src, dst, groups, eventType)) {
            return true;
        }
        for (Map<String, Object> r : Json.objects(policy, "rules")) {
            if (!nameMatches(Json.str(r, "from", ""), src.name) || !nameMatches(Json.str(r, "to", ""), dst.name)) {
                continue;
            }
            List<String> types = Json.strings(r, "types");
            if (!types.isEmpty() && !typeMatches(eventType, types)) {
                continue;
            }
            return true;
        }
        return false;
    }

    /** True when the hub refuses an inbound federate because no node in the policy names it. */
    boolean denies(Peer p) {
        if (!graph() || !Json.bool(policy, "denyUnlisted", false) || !nodesFor(p).isEmpty()) {
            return false;
        }
        LOG.warning("federation hub refused federate " + p.name + ", which is not in the policy");
        fed.server.audit.record("federation.refused", Json.map("federate", p.name, "reason", "not in the hub policy"));
        return true;
    }

    /** True when a token signed for a hub token group is still listed, or its CA node allows tokens. */
    boolean tokenAllowed(Map<String, Object> claims) {
        if (!enabled()) {
            return false;
        }
        String group = Json.str(claims, "grp", "");
        if (!group.isEmpty()) {
            Map<String, Object> n = node(group);
            if (n == null || !Json.str(n, "type", "").equals("token")) {
                return false;
            }
            String jti = Json.str(claims, "jti", "");
            for (Map<String, Object> t : Json.objects(n, "tokens")) {
                long exp = Json.num(t, "expires", 0);
                if (Json.str(t, "id", "").equals(jti) && (exp == 0 || Instant.now().getEpochSecond() < exp)) {
                    return true;
                }
            }
            return false;
        }
        String ca = FedConfig.norm(Json.str(claims, "caFingerprint", ""));
        if (ca.isEmpty()) {
            return false;
        }
        for (Map<String, Object> n : Json.objects(policy, "nodes")) {
            if (Json.str(n, "type", "").equals("ca") && Json.bool(n, "allowTokenAuth", false)
                    && FedConfig.norm(Json.str(n, "caFingerprint", "")).equals(ca)) {
                return true;
            }
        }
        return false;
    }

    private static String newId(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return java.util.HexFormat.of().formatHex(b);
    }

    /** Checks a policy and gives nodes without an id a new one, throwing with a reason when it is invalid. */
    static Map<String, Object> validate(Map<String, Object> raw) {
        Map<String, Object> p = normalized(raw);
        Set<String> ids = new HashSet<>();
        List<Object> nodes = new ArrayList<>();
        for (Map<String, Object> n0 : Json.objects(p, "nodes")) {
            Map<String, Object> n = new LinkedHashMap<>(n0);
            String id = Json.str(n, "id", "").strip();
            if (id.isEmpty()) {
                id = newId(8);
            }
            n.put("id", id);
            String label = Json.str(n, "name", "").isEmpty() ? id : Json.str(n, "name", "");
            if (!ids.add(id)) {
                throw new IllegalArgumentException("Federation hub node id " + id + " is used twice.");
            }
            String type = Json.str(n, "type", "");
            if (!NODE_TYPES.contains(type)) {
                throw new IllegalArgumentException("Federation hub node " + label + " has unknown type \"" + type + "\". Use ca, token, outgoing or federate.");
            }
            if (type.equals("ca") && FedConfig.norm(Json.str(n, "caFingerprint", "")).isEmpty()) {
                throw new IllegalArgumentException("Federation hub CA node " + label + " needs a CA fingerprint.");
            }
            if ((type.equals("outgoing") || type.equals("federate")) && Json.str(n, "federate", "").isBlank()) {
                throw new IllegalArgumentException("Federation hub node " + label + " needs a federate name or certificate fingerprint.");
            }
            nodes.add(n);
        }
        p.put("nodes", nodes);
        Map<String, Object> sets = Json.obj(p, "groupSets");
        for (Map<String, Object> e : Json.objects(p, "edges")) {
            String from = Json.str(e, "from", "");
            String to = Json.str(e, "to", "");
            if (!ids.contains(from) || !ids.contains(to)) {
                throw new IllegalArgumentException("Federation hub rule " + from + " to " + to + " names a node that does not exist.");
            }
            if (!FILTERS.contains(Json.str(e, "filter", "").strip().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Federation hub rule " + from + " to " + to + " has unknown filter \""
                        + Json.str(e, "filter", "") + "\". Use all, allowed, disallowed or both.");
            }
            List<String> used = new ArrayList<>(Json.strings(e, "allowedGroupSets"));
            used.addAll(Json.strings(e, "disallowedGroupSets"));
            for (String gs : used) {
                if (!sets.containsKey(gs)) {
                    throw new IllegalArgumentException("Federation hub rule " + from + " to " + to + " uses unknown group set \"" + gs + "\".");
                }
            }
        }
        return p;
    }

    /** Saves a new policy, keeps tokens the update leaves out, and drops federates it no longer admits. */
    public Map<String, Object> setPolicy(Map<String, Object> in) throws IOException {
        Map<String, Object> next;
        synchronized (this) {
            Map<String, Object> raw = new LinkedHashMap<>(in);
            List<Object> nodes = new ArrayList<>();
            for (Map<String, Object> n0 : Json.objects(normalized(raw), "nodes")) {
                Map<String, Object> n = new LinkedHashMap<>(n0);
                if (!(n.get("tokens") instanceof List<?>)) {
                    Map<String, Object> old = node(Json.str(n, "id", ""));
                    if (old != null && old.get("tokens") instanceof List<?> t) {
                        n.put("tokens", t);
                    }
                }
                nodes.add(n);
            }
            raw.put("nodes", nodes);
            next = validate(raw);
            save(next);
        }
        fed.enforceHubAdmission();
        return policy();
    }

    private void save(Map<String, Object> next) throws IOException {
        Map<String, Object> copy = Json.parseObject(Json.write(next));
        fed.config.update(c -> c.put("hub", copy));
        policy = copy;
    }

    /** Issues a token for a token node, returning the signed token or null when there is no such node. */
    public synchronized Map<String, Object> createToken(
            String nodeId, String name, long expiresInSeconds) throws IOException {
        Map<String, Object> next = policy();
        for (Map<String, Object> n : Json.objects(next, "nodes")) {
            if (!Json.str(n, "id", "").equals(nodeId) || !Json.str(n, "type", "").equals("token")) {
                continue;
            }
            Map<String, Object> tok = new LinkedHashMap<>();
            tok.put("id", newId(16));
            tok.put("name", name);
            tok.put("created", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
            long exp = expiresInSeconds > 0 ? Instant.now().getEpochSecond() + expiresInSeconds : 0;
            if (exp > 0) {
                tok.put("expires", exp);
            }
            List<Object> tokens = new ArrayList<>(Json.objects(n, "tokens"));
            tokens.add(tok);
            n.put("tokens", tokens);
            replaceNode(next, n);
            save(next);
            String label = Json.str(n, "name", "").isEmpty() ? nodeId : Json.str(n, "name", "");
            String token = fed.tokens().signGroup(label + ": " + name, nodeId, Json.str(tok, "id", ""), exp);
            LOG.info("federation hub token " + name + " issued for " + label);
            return Json.map("token", token, "id", tok.get("id"), "name", name, "expires", exp);
        }
        return null;
    }

    private static void replaceNode(Map<String, Object> p, Map<String, Object> n) {
        List<Object> out = new ArrayList<>();
        for (Map<String, Object> x : Json.objects(p, "nodes")) {
            out.add(Json.str(x, "id", "").equals(Json.str(n, "id", "")) ? n : x);
        }
        p.put("nodes", out);
    }

    /** Revokes a hub token and disconnects federates using it, returning false when there was no such token. */
    public boolean deleteToken(String nodeId, String tokenId) throws IOException {
        synchronized (this) {
            Map<String, Object> next = policy();
            boolean found = false;
            for (Map<String, Object> n : Json.objects(next, "nodes")) {
                if (!Json.str(n, "id", "").equals(nodeId) || !Json.str(n, "type", "").equals("token")) {
                    continue;
                }
                List<Object> keep = new ArrayList<>();
                for (Map<String, Object> t : Json.objects(n, "tokens")) {
                    if (Json.str(t, "id", "").equals(tokenId)) {
                        found = true;
                    } else {
                        keep.add(t);
                    }
                }
                n.put("tokens", keep);
                replaceNode(next, n);
            }
            if (!found) {
                return false;
            }
            save(next);
        }
        fed.dropToken(nodeId, tokenId);
        return true;
    }

    /** Live federate and link connections with the policy nodes each one matches. */
    public List<Map<String, Object>> connections() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Client c : fed.server.broker.clients()) {
            if (!isLink(c)) {
                continue;
            }
            Peer p = fed.peerOf(c);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", p.name);
            m.put("kind", c.kind.equals("federate") ? "federation" : "link");
            m.put("remote", c.remote);
            m.put("nodes", nodesFor(p));
            String dir = fed.directionOf(c);
            if (dir != null) {
                m.put("certificateFingerprint", p.id);
                m.put("caFingerprint", p.caFingerprint);
                m.put("direction", dir.equalsIgnoreCase("OUTBOUND") ? "outbound" : "inbound");
            }
            out.add(m);
        }
        out.sort((a, b) -> String.valueOf(a.get("name")).compareTo(String.valueOf(b.get("name"))));
        return out;
    }

    /** Local group names plus the groups federates said they share, for building rules. */
    public List<String> groups() {
        Set<String> out = new TreeSet<>(fed.server.directory.groupNames());
        out.addAll(fed.remoteGroupNames());
        return new ArrayList<>(out);
    }
}
