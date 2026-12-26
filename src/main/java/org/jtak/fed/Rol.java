package org.jtak.fed;

import org.jtak.util.Json;
import org.jtak.core.Client;
import org.jtak.core.Message;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Routes federation v2 ROL programs, which carry missions, files and data packages between servers. */
public final class Rol {
    private static final Logger LOG = Logger.getLogger(Rol.class.getName());

    /** What applies and produces ROL programs on this server. */
    public interface App {
        /** Applies one program from a federate and returns whether it changed anything. */
        boolean apply(Incoming in);

        /** Sends every federated mission to a federate that just connected. */
        void snapshot(Target t);

        /** Turns a local file share into a package announcement, or returns null to send the event as it is. */
        Program announce(Message m);
    }

    /** One parsed program from a federate, with the sender as the hub policy knows it. */
    public record Incoming(String from, String op, String resource, Map<String, Object> params,
            List<FigProto.Blob> payload, List<String> groups, String origin, Map<String, Object> sender, Client client,
            List<FedProto.Provenance> passed, long hops) {
    }

    /** A program to send, with the local groups that may see it and the federate it came from, or null for this server's own. */
    public record Program(String text, List<FigProto.Blob> payload, List<String> groups, Map<String, Object> source) {
        public Program(String op, String resource, Map<String, Object> params, List<String> groups) {
            this(text(op, resource, params), List.of(), groups, null);
        }

        static String text(String op, String resource, Map<String, Object> params) {
            return op + " " + resource + "\n" + Json.write(params) + ";";
        }

        public Program withPayload(List<FigProto.Blob> p) {
            return new Program(text, p, groups, source);
        }

        public Program from(Map<String, Object> federate) {
            return new Program(text, payload, groups, federate);
        }
    }

    /** One federate a snapshot goes to. */
    public final class Target {
        final Federation.Session ses;

        Target(Federation.Session ses) {
            this.ses = ses;
        }

        /** Sends a program if the federate may see it, and returns false once the federate is gone. */
        public boolean push(Program p) {
            if (ses.client.isClosed()) {
                return false;
            }
            send(ses, p, null);
            return true;
        }

        /** The node id of the federate, when it said one. */
        public String node() {
            return ses.node;
        }
    }

    private final Federation fed;
    volatile App app;

    Rol(Federation fed) {
        this.fed = fed;
    }

    public void app(App a) {
        this.app = a;
    }

    /** Whether missions travel over federation right now. */
    public boolean missionsOn() {
        Map<String, Object> c = fed.config.snapshot();
        return Json.bool(c, "enabled", false) && Json.bool(c, "allowMissionFederation", true);
    }

    /** Whether federates may delete things here. */
    public boolean deleteAllowed() {
        return Json.bool(fed.config.snapshot(), "allowFederatedDelete", false);
    }

    /** Whether data feeds travel over federation. */
    public boolean feedsOn() {
        return Json.bool(fed.config.snapshot(), "allowDataFeedFederation", true);
    }

    /** Sends a program to every connected v2 federate allowed to see it. */
    public void broadcast(Program p) {
        for (Federation.Session s : fed.sessionsList()) {
            if (s.version.equals("v2")) {
                send(s, p, null);
            }
        }
    }

    // Whether this is the server at the other end, as far as that server said who it is.
    private static boolean isAt(Federation.Session s, FedProto.Provenance server) {
        return !s.node.isEmpty() && s.node.equals(server.serverId());
    }

    /** Sends a program to one federate, carrying on the provenance and hops of a forwarded one. */
    private void send(Federation.Session s, Program p, FigProto.Rol forwarded) {
        Federation.Policy pol = s.policy;
        List<String> groups = new ArrayList<>();
        for (String g : pol.out()) {
            if (p.groups().isEmpty() || p.groups().contains(g)) {
                groups.add(g);
            }
        }
        if (!p.groups().isEmpty() && groups.isEmpty()) {
            return;
        }
        if (p.source() != null && !fed.hub().allowsMission(FedHub.Peer.of(p.source()), fed.peerOf(s.client), p.groups())) {
            return;
        }
        String text = permitted(pol, p.text());
        if (text.isEmpty()) {
            return;
        }
        String own = fed.server.config().nodeId;
        List<FedProto.Provenance> prov = new ArrayList<>();
        long maxHops = pol.maxHops();
        long hops = 1;
        if (forwarded != null) {
            for (FedProto.Provenance pv : forwarded.provenance()) {
                if (isAt(s, pv)) {
                    return;
                }
            }
            prov.addAll(forwarded.provenance());
            if (forwarded.maxHops() > 0) {
                maxHops = forwarded.maxHops();
            }
            hops = forwarded.currentHops() + 1;
        }
        if (hops > maxHops) {
            return;
        }
        prov.add(new FedProto.Provenance(own, fed.server.config().name));
        byte[] out = FigProto.encodeRol(new FigProto.Rol(text, p.payload(), groups, prov, maxHops, hops));
        try {
            s.out.rol(out);
        } catch (IOException e) {
            LOG.log(Level.FINE, "sending a ROL program to federate " + pol.name() + " failed", e);
        }
    }

    /** The program with only the missions this federate may exchange, or an empty text when nothing is left of it. */
    private String permitted(Federation.Policy pol, String program) {
        Parsed pr = parse(program);
        if (pr.resource.equals("data_feed") && !feedsOn()) {
            return "";
        }
        if (!pr.resource.equals("mission") && !pr.resource.equals("data_feed")) {
            return program;
        }
        for (String key : List.of("missionName", "name", "parentMissionName")) {
            String mission = pr.resource.equals("data_feed") && key.equals("name") ? "" : Json.str(pr.params, key, "");
            if (!mission.isEmpty() && !missionAllowed(pol, mission)) {
                return "";
            }
        }
        List<String> logged = Json.strings(Json.obj(pr.params, "logEntry"), "missionNames");
        List<String> allowed = logged.stream().filter(mission -> missionAllowed(pol, mission)).toList();
        if (allowed.size() == logged.size()) {
            return program;
        }
        return allowed.isEmpty() ? "" : Program.text(pr.op, pr.resource, withLogMissions(pr.params, allowed));
    }

    private static Map<String, Object> withLogMissions(Map<String, Object> params, List<String> missions) {
        Map<String, Object> entry = new LinkedHashMap<>(Json.obj(params, "logEntry"));
        entry.put("missionNames", missions);
        Map<String, Object> out = new LinkedHashMap<>(params);
        out.put("logEntry", entry);
        return out;
    }

    boolean missionAllowed(Federation.Policy pol, String mission) {
        Map<String, Object> f = FedConfig.federate(fed.config.snapshot(), pol.id(), pol.name());
        if (f == null) {
            return true;
        }
        Map<String, Object> ms = Json.obj(f, "missions");
        for (String k : ms.keySet()) {
            if (k.equalsIgnoreCase(mission)) {
                return Boolean.TRUE.equals(ms.get(k));
            }
        }
        return Json.bool(f, "missionsDefault", true);
    }

    /** An operation, the resource it acts on and its JSON parameters. */
    record Parsed(String op, String resource, Map<String, Object> params) {
    }

    static Parsed parse(String program) {
        String p = program.strip();
        if (p.endsWith(";")) {
            p = p.substring(0, p.length() - 1).strip();
        }
        String head = p;
        Map<String, Object> params = Map.of();
        int i = -1;
        for (int k = 0; k < p.length(); k++) {
            char ch = p.charAt(k);
            if (ch == '{' || ch == '\n') {
                i = k;
                break;
            }
        }
        if (i >= 0) {
            head = p.substring(0, i);
            String body = p.substring(i).strip();
            try {
                params = Json.parseObject(body);
            } catch (RuntimeException e) {
                params = null;
            }
        }
        String[] f = head.strip().split("\\s+");
        String op = f[0].toLowerCase(Locale.ROOT);
        String res = f.length > 1 ? f[1].toLowerCase(Locale.ROOT) : "";
        return new Parsed(op, res, params);
    }

    /** Handles one encoded ROL message from a federate. */
    void receive(Federation.Session ses, byte[] raw) {
        App a = app;
        if (a == null) {
            return;
        }
        FigProto.Rol r;
        try {
            r = FigProto.decodeRol(raw);
        } catch (RuntimeException e) {
            LOG.fine("bad ROL message from " + ses.policy.name() + ": " + e.getMessage());
            return;
        }
        String own = fed.server.config().nodeId;
        for (FedProto.Provenance pv : r.provenance()) {
            if (own.equals(pv.serverId())) {
                return;
            }
        }
        if (!missionsOn()) {
            return;
        }
        if (parse(r.program()).params == null) {
            LOG.fine("ROL program from " + ses.policy.name() + " has bad parameters");
            return;
        }
        String program = permitted(ses.policy, r.program());
        if (program.isEmpty()) {
            return;
        }
        Parsed p = parse(program);
        Set<String> local = fed.policies.inboundGroups(ses.policy, r.groups());
        if (local == null) {
            LOG.fine("dropped a ROL program from " + ses.policy.name() + " because its groups are not mapped");
            return;
        }
        List<String> groups = new ArrayList<>(local);
        Map<String, Object> sender = fed.peerOf(ses.client).toMap();
        if (fed.hub().relayOnly()) {
            forward(ses, new Program(program, r.payload(), groups, sender), r);
            return;
        }
        String origin = r.provenance().isEmpty() ? ses.node : r.provenance().getFirst().serverId();
        boolean applied;
        try {
            applied =
                    a.apply(
                            new Incoming(
                                    ses.policy.name(),
                                    p.op,
                                    p.resource,
                                    p.params,
                                    r.payload(),
                                    groups,
                                    origin,
                                    sender,
                                    ses.client,
                                    r.provenance(),
                                    r.currentHops()));
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "applying a ROL program from " + ses.policy.name() + " failed", e);
            return;
        }
        if (applied) {
            forward(ses, new Program(program, r.payload(), groups, sender), r);
        }
    }

    // Passes a federate's program on to the other v2 federates.
    private void forward(Federation.Session from, Program p, FigProto.Rol received) {
        for (Federation.Session s : fed.sessionsList()) {
            if (s != from && s.version.equals("v2")) {
                send(s, p, received);
            }
        }
    }

    /** Sends the federated missions to a federate whose ROL stream just opened. */
    void snapshot(Federation.Session ses) {
        App a = app;
        if (a == null || !missionsOn()) {
            return;
        }
        Thread.ofVirtual().name("federation-rol-snapshot").start(() -> {
            try {
                a.snapshot(new Target(ses));
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "sending missions to federate " + ses.policy.name() + " failed", e);
            }
        });
    }

    /** Sends a file share to a v2 federate as a package announcement, or returns false to send it as an event. */
    boolean announce(Federation.Session ses, Message m) {
        App a = app;
        if (a == null) {
            return false;
        }
        long hops = m.hops + 1;
        List<String> groups = FedPolicies.outboundGroups(ses.policy, m, hops);
        boolean wasThere = m.passed.stream().anyMatch(pv -> isAt(ses, pv));
        if (groups == null || hops > ses.policy.maxHops() || wasThere) {
            return true;
        }
        Program p = a.announce(m);
        if (p == null) {
            return false;
        }
        byte[] out = FigProto.encodeRol(new FigProto.Rol(p.text(), p.payload(), groups, fed.passedAndHere(m), ses.policy.maxHops(), hops));
        try {
            ses.out.rol(out);
        } catch (IOException e) {
            LOG.log(Level.FINE, "sending a data package to federate " + ses.policy.name() + " failed", e);
        }
        return true;
    }
}
