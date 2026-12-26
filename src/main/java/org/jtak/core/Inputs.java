package org.jtak.core;

import org.jtak.Config;
import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.net.StreamServer;
import org.jtak.net.UdpServer;
import org.jtak.store.Collection;
import org.jtak.util.Closing;
import org.jtak.util.Failures;
import org.jtak.util.Json;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Extra streaming inputs and data feeds that an administrator adds while the server runs. */
public final class Inputs {
    private static final Logger LOG = Logger.getLogger(Inputs.class.getName());
    public static final List<String> PROTOCOLS = List.of("tcp", "stcp", "tls", "ssl", "udp", "mcast");
    static final int SYNC_LIMIT = 20000;
    private static final Duration SYNC_RETENTION = Duration.ofHours(1);
    // As many different event types as one feed lists.
    static final int MAX_TYPES = 1000;

    private final Collection store;
    private final Broker broker;
    private final Directory directory;
    private final Supplier<Config> config;
    private final Supplier<SSLContext> ssl;
    private final String version;
    private final org.jtak.net.ConnectionGuard guard;
    private final Map<String, Running> running = new HashMap<>();
    private final Map<String, Stats> stats = new HashMap<>();
    private volatile boolean started;

    public Inputs(Path dbDir, Broker broker, Directory directory, Supplier<Config> config, Supplier<SSLContext> ssl,
                  String version, org.jtak.net.ConnectionGuard guard) throws IOException {
        this.store = new Collection(dbDir.resolve("inputs.jsonl"));
        this.guard = guard;
        this.broker = broker;
        this.directory = directory;
        this.config = config;
        this.ssl = ssl;
        this.version = version;
    }

    /** An open listener and the definition it was started from. */
    private record Running(String signature, AutoCloseable listener) {
    }

    /** Traffic counters and the sync cache for one input or feed. */
    public static final class Stats {
        public final AtomicLong messages = new AtomicLong();
        public final AtomicLong bytes = new AtomicLong();
        public final AtomicInteger clients = new AtomicInteger();
        private Instant first;
        private Instant last;
        private boolean hasArea;
        private double minLat;
        private double maxLat;
        private double minLon;
        private double maxLon;
        private final Set<String> types = new TreeSet<>();
        private final LinkedHashMap<String, Message> latest = new LinkedHashMap<>();
        private final Map<String, Instant> seen = new HashMap<>();
        private volatile String error = "";
        InstantSource clock = InstantSource.system();

        synchronized void record(Message m, int size, boolean sync) {
            CotEvent e = m.event;
            Instant now = clock.instant();
            if (first == null) {
                first = now;
            }
            messages.incrementAndGet();
            bytes.addAndGet(size);
            last = now;
            if (e.lat != 0 || e.lon != 0) {
                minLat = hasArea ? Math.min(minLat, e.lat) : e.lat;
                maxLat = hasArea ? Math.max(maxLat, e.lat) : e.lat;
                minLon = hasArea ? Math.min(minLon, e.lon) : e.lon;
                maxLon = hasArea ? Math.max(maxLon, e.lon) : e.lon;
                hasArea = true;
            }
            if (types.size() < MAX_TYPES) {
                types.add(e.type);
            }
            if (!sync) {
                return;
            }
            if (!latest.containsKey(e.uid) && latest.size() >= SYNC_LIMIT) {
                prune(now);
                if (latest.size() >= SYNC_LIMIT) {
                    return;
                }
            }
            latest.put(e.uid, m);
            seen.put(e.uid, now);
        }

        private void prune(Instant now) {
            Instant cutoff = now.minus(SYNC_RETENTION);
            latest.entrySet()
                    .removeIf(en ->
                            seen.get(en.getKey()).isBefore(cutoff)
                                    || en.getValue().event.isStale(now));
            seen.keySet().retainAll(latest.keySet());
        }

        /** The cached latest message per uid, newer than the sync retention. */
        public synchronized List<Message> cached() {
            prune(clock.instant());
            List<Message> out = new ArrayList<>(latest.values());
            out.sort((a, b) -> a.event.uid.compareTo(b.event.uid));
            return out;
        }

        public synchronized Map<String, Object> json(String uuid) {
            Map<String, Object> out = Json.map("dataFeedUid", uuid, "dataFeedMsgCount", messages.get(),
                    "dataFeedBytes", bytes.get(), "dataFeedCotTypes", new ArrayList<>(types),
                    "numClients", clients.get());
            if (last != null) {
                out.put("dataFeedMsgMillis", last.toEpochMilli());
                out.put("dataFeedFirstMsgMillis", first.toEpochMilli());
                out.put("bbox", Json.map("minLat", minLat, "maxLat", maxLat, "minLon", minLon, "maxLon", maxLon));
                double secs = Duration.between(first, last).toMillis() / 1000.0;
                if (secs > 0) {
                    out.put("dataFeedMsgAvgRatePerSec", messages.get() / secs);
                    out.put("dataFeedMsgAvgBytesPerSec", bytes.get() / secs);
                }
            }
            return out;
        }

        public Instant last() {
            return last;
        }

        public String error() {
            return error;
        }
    }

    /** What a listener needs to treat connections as belonging to one input. */
    public final class Run {
        public final Map<String, Object> def;
        public final Stats stats;

        Run(Map<String, Object> def, Stats stats) {
            this.def = def;
            this.stats = stats;
        }

        public boolean feed() {
            return isFeed(def);
        }

        public String name() {
            return Json.str(def, "name", "");
        }

        /** The identity unauthenticated connections to this input get. */
        public Identity anonymousIdentity() {
            List<String> groups = Json.strings(def, "filterGroups");
            if (groups.isEmpty()) {
                return Identity.anonymous(config.get().anonymousGroup);
            }
            return new Identity("anonymous", false, new LinkedHashSet<>(groups), new LinkedHashSet<>(groups), "anonymous");
        }

        /** Takes one event from a data feed connection and publishes it. */
        public void ingest(CotEvent e, int size) {
            if (Broker.consumed(e.type) || e.type.equals("t-x-c-t")) {
                return;
            }
            List<String> groups = Json.strings(def, "filterGroups");
            Message m = new Message(e, null, new LinkedHashSet<>(groups.isEmpty()
                    ? List.of(config.get().anonymousGroup) : groups));
            m.author = anonymousIdentity();
            m.everyone = groups.isEmpty();
            m.feed = Json.str(def, "uuid", "");
            m.noHistory = !Json.bool(def, "archive", true);
            stats.record(m, size, Json.bool(def, "sync", true));
            broker.publish(m);
        }

        /** Counts one message from an ordinary input connection. */
        public void counted(int size) {
            stats.messages.incrementAndGet();
            stats.bytes.addAndGet(size);
        }
    }

    public static boolean isFeed(Map<String, Object> def) {
        return "feed".equals(Json.str(def, "kind", ""));
    }

    private static String key(Map<String, Object> def) {
        return isFeed(def) ? "feed:" + Json.str(def, "uuid", "") : "input:" + Json.str(def, "name", "");
    }

    public synchronized List<Map<String, Object>> all() {
        return store.values();
    }

    public synchronized List<Map<String, Object>> inputs() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> d : store.values()) {
            if (!isFeed(d)) {
                out.add(d);
            }
        }
        return out;
    }

    public synchronized List<Map<String, Object>> feeds() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> d : store.values()) {
            if (isFeed(d)) {
                out.add(d);
            }
        }
        return out;
    }

    /** Finds an input by name, or a feed by uuid or name. */
    public synchronized Map<String, Object> find(String nameOrUuid, boolean feed) {
        for (Map<String, Object> d : store.values()) {
            if (isFeed(d) != feed) {
                continue;
            }
            if (Json.str(d, "name", "").equalsIgnoreCase(nameOrUuid) || nameOrUuid.equals(Json.str(d, "uuid", ""))) {
                return d;
            }
        }
        return null;
    }

    public synchronized Stats stats(Map<String, Object> def) {
        return stats.computeIfAbsent(key(def), k -> new Stats());
    }

    public synchronized boolean running(Map<String, Object> def) {
        return running.containsKey(key(def));
    }

    /** Whether an input or feed has a network listener, which plugin, API, federation and predicate feeds do not. */
    static boolean listens(Map<String, Object> def) {
        String type = Json.str(def, "type", "Streaming");
        return !isFeed(def) || type.equalsIgnoreCase("Streaming");
    }

    /** Checks a definition and returns a problem, or null when it can be saved. */
    public synchronized String validate(Map<String, Object> def, String replacingKey) {
        String name = Json.str(def, "name", "").strip();
        if (name.isEmpty() || name.length() > 100 || !name.matches("[A-Za-z0-9 ._()-]+")) {
            return "a name of up to 100 letters, digits, spaces, dots, dashes or brackets is required";
        }
        List<Map<String, Object>> others = store.values().stream().filter(other -> !key(other).equals(replacingKey)).toList();
        for (Map<String, Object> other : others) {
            boolean sameKind = isFeed(other) == isFeed(def);
            if (key(other).equals(key(def)) || sameKind && Json.str(other, "name", "").equalsIgnoreCase(name)) {
                return "another input or data feed already uses that name or id";
            }
        }
        for (String g : Json.strings(def, "filterGroups")) {
            if (!Directory.validGroup(g)) {
                return "invalid group name " + g;
            }
        }
        return listens(def) ? listenerProblem(def, others) : null;
    }

    private String listenerProblem(Map<String, Object> def, List<Map<String, Object>> others) {
        String proto = Json.str(def, "protocol", "");
        if (!PROTOCOLS.contains(proto)) {
            return "protocol must be one of " + String.join(", ", PROTOCOLS);
        }
        long port = Json.num(def, "port", 0);
        if (port < 1 || port > org.jtak.net.Ports.MAX_PORT) {
            return "port must be between 1 and 65535";
        }
        Config c = config.get();
        boolean udp = proto.equals("udp") || proto.equals("mcast");
        int multicastPort = c.multicastEnabled ? c.multicastPort : -1;
        List<Integer> core = udp ? List.of(c.udpPort, multicastPort)
                : List.of(c.tcpPort, c.tlsPort, c.httpPort, c.httpsPort, c.enrollPort);
        if (core.contains((int) port)) {
            return "port " + port + " is already used by a built-in listener";
        }
        for (Map<String, Object> other : others) {
            String op = Json.str(other, "protocol", "");
            boolean otherUdp = op.equals("udp") || op.equals("mcast");
            boolean bothMulticast = proto.equals("mcast") && op.equals("mcast");
            if (Json.num(other, "port", 0) == port && otherUdp == udp && !bothMulticast) {
                return "port " + port + " is already used by " + Json.str(other, "name", "another input");
            }
        }
        if (proto.equals("mcast")) {
            try {
                if (!InetAddress.getByName(Json.str(def, "group", "")).isMulticastAddress()) {
                    return "a multicast input needs a multicast group address";
                }
            } catch (UnknownHostException e) {
                return "a multicast input needs a multicast group address";
            }
        }
        return null;
    }

    /** Saves a definition, replacing the one stored under a previous key, and restarts listeners. */
    public synchronized Map<String, Object> save(Map<String, Object> def, String replacingKey) {
        for (String g : Json.strings(def, "filterGroups")) {
            directory.ensureGroup(g);
        }
        store.put(key(def), def);
        if (replacingKey != null && !replacingKey.equals(key(def))) {
            store.delete(replacingKey);
        }
        sync();
        return store.get(key(def));
    }

    public synchronized boolean delete(Map<String, Object> def) {
        boolean gone = store.delete(key(def));
        stats.remove(key(def));
        sync();
        return gone;
    }

    public static String keyOf(Map<String, Object> def) {
        return key(def);
    }

    /** Opens every enabled input that is not running and closes those removed or changed. */
    public synchronized void start() {
        started = true;
        sync();
    }

    private void sync() {
        if (!started) {
            return;
        }
        Map<String, Map<String, Object>> want = new LinkedHashMap<>();
        for (Map<String, Object> d : store.values()) {
            if (Json.bool(d, "enabled", true) && listens(d)) {
                want.put(key(d), d);
            }
        }
        for (var it = running.entrySet().iterator(); it.hasNext(); ) {
            var en = it.next();
            Map<String, Object> d = want.get(en.getKey());
            if (d == null || !Json.write(d).equals(en.getValue().signature())) {
                Closing.quietly(en.getValue().listener());
                it.remove();
            }
        }
        for (var en : want.entrySet()) {
            if (running.containsKey(en.getKey())) {
                continue;
            }
            Map<String, Object> d = en.getValue();
            Stats st = stats.computeIfAbsent(en.getKey(), k -> new Stats());
            try {
                running.put(en.getKey(), new Running(Json.write(d), open(d, new Run(d, st))));
                st.error = "";
                LOG.info("input " + Json.str(d, "name", "") + " listening on " + Json.str(d, "protocol", "") + " port "
                        + Json.num(d, "port", 0));
            } catch (IOException | RuntimeException e) {
                st.error = Failures.reason(e);
                LOG.log(Level.WARNING, "input " + Json.str(d, "name", "") + " could not start", e);
            }
        }
    }

    private AutoCloseable open(Map<String, Object> d, Run run) throws IOException {
        Config c = config.get();
        int port = (int) Json.num(d, "port", 0);
        String protocol = Json.str(d, "protocol", "").toLowerCase(Locale.ROOT);
        if (c.hardened && !protocol.equals("tls") && !protocol.equals("ssl")) {
            throw new IOException("the hardened profile allows only TLS inputs, so " + protocol + " input "
                    + run.name() + " stays closed");
        }
        return switch (protocol) {
            case "tcp", "stcp" -> started(StreamServer.input(c.bind, port, null, broker, directory, config, version, run,
                    guard));
            case "tls", "ssl" -> {
                SSLContext ctx = ssl.get();
                if (ctx == null) {
                    throw new IOException("the server certificate is not ready");
                }
                yield started(StreamServer.input(c.bind, port, ctx, broker, directory, config, version, run, guard));
            }
            case "udp" -> started(UdpServer.input(c.bind, port, null, null, broker, config, run));
            case "mcast" -> started(UdpServer.input(c.bind, port, Json.str(d, "group", ""), Json.str(d, "iface", ""),
                    broker, config, run));
            default -> throw new IOException("unsupported protocol");
        };
    }

    private static StreamServer started(StreamServer s) {
        s.start();
        return s;
    }

    private static UdpServer started(UdpServer s) {
        s.start();
        return s;
    }

    /** The name of a feed with this uuid, or null. */
    public String feedName(String uuid) {
        if (uuid == null) {
            return null;
        }
        Map<String, Object> d = find(uuid, true);
        return d == null || !uuid.equals(Json.str(d, "uuid", "")) ? null : Json.str(d, "name", "");
    }

    public synchronized void close() throws IOException {
        started = false;
        for (Running r : running.values()) {
            Closing.quietly(r.listener());
        }
        running.clear();
        store.close();
    }
}
