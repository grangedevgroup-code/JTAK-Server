package org.jtak.core;

import org.jtak.Config;
import org.jtak.Server;
import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.http.WebSocket;
import org.jtak.fed.FedProto;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.store.Collection;
import org.jtak.util.Digests;
import org.jtak.util.Failures;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.jtak.util.Outbox;
import org.jtak.util.LimitedStream;
import org.jtak.util.WebCalls;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** Joins several JTAK nodes into one server that shares its stores and relays CoT between nodes. */
public final class Cluster {
    private static final int MAX_RETRY_DELAY_MS = 30_000;

    private static final int CONNECT_TIMEOUT_SECONDS = 20;
    // A file copy from another node ends when no data comes for this long.
    private static final java.time.Duration MAX_QUIET_COPY = java.time.Duration.ofMinutes(1);
    private static final Duration QUEUE_WAIT = Duration.ofSeconds(20);
    private static final Duration LONGEST_QUIET = Duration.ofSeconds(1);
    private static final int BYTES_PER_CHARACTER = 2;
    private static final Logger LOG = Logger.getLogger(Cluster.class.getName());
    public static final String CODE_PREFIX = "jtak-cluster:";
    // The address of a node is a host and port of sensible length, without a path or a password.
    private static final Pattern NODE_URL = Pattern.compile("https://[A-Za-z0-9.:\\[\\]-]{1,300}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_MESSAGE_BYTES = 64 << 20;
    private static final int QUEUE = 8192;
    private static final long MAX_BLOB_BYTES = 2L << 30;

    /** A replicated store: its folder under the data folder, its file name, and whether its records point at blobs. */
    record Store(String dir, String name, boolean blobs) {
        String id() {
            return dir + "/" + name;
        }
    }

    private static final long NANOS_PER_MILLISECOND = 1_000_000L;
    private static final Duration DELETION_MEMORY = Duration.ofDays(90);
    /** How often a node that dialed in is pinged, so that one that went silent may sign on again within a minute. */
    public static final Duration NODE_PING_INTERVAL = Duration.ofSeconds(15);

    /** How long a link waits for an answer and for a message to be taken, how often lost files are looked for, how long a quiet link says nothing, and how long a node may stay silent. */
    record Waits(Duration answer, Duration send, Duration fileCheck, Duration quiet, Duration silence) {
        static final Waits USUAL = new Waits(Duration.ofSeconds(30), Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofSeconds(20), Duration.ofMinutes(1));
    }

    static final List<Store> STORES = List.of(
            new Store("db", "users.jsonl", false), new Store("db", "groups.jsonl", false),
            new Store("db", "inactive-groups.jsonl", false), new Store("db", "certificates.jsonl", false),
            new Store("db", "tokens.jsonl", false), new Store("db", "accounts.jsonl", false),
            new Store("db", "oauth-tokens.jsonl", false), new Store("db", "pending-chat.jsonl", false),
            new Store("db", "citrap.jsonl", false), new Store("db", "map-layers.jsonl", false),
            new Store("db", "missions.jsonl", false), new Store("db", "mission-cot.jsonl", false),
            new Store("db", "profile-items.jsonl", false), new Store("db", "device-profiles.jsonl", false),
            new Store("db", "repeated.jsonl", false), new Store("db", "injectors.jsonl", false),
            new Store("db", "properties.jsonl", false), new Store("db", "video-connections.jsonl", false),
            new Store("files", "files.jsonl", true), new Store("profile-files", "files.jsonl", true));

    private final Server server;
    private final Collection versions;
    private final AtomicLong clock = new AtomicLong();
    private final Map<String, Link> links = new ConcurrentHashMap<>();
    private final Map<String, String> dialState = new ConcurrentHashMap<>();
    private final HttpClient http;
    volatile Waits waits = Waits.USUAL;
    private volatile boolean closed;
    private final AtomicBoolean fetchingMissing = new AtomicBoolean();

    private static <V> Outbox.Sized<V> sized(V message, int characters) {
        return new Outbox.Sized<>(message, (long) characters * BYTES_PER_CHARACTER);
    }

    /** One connected node. */
    static final class Link {
        final String node;
        final String name;
        final String url;
        final Outbox<Outbox.Sized<String>> out = new Outbox<>(QUEUE);
        final Map<String, String> here = new ConcurrentHashMap<>();
        final AtomicLong rx = new AtomicLong();
        final AtomicLong tx = new AtomicLong();
        final AtomicBoolean done = new AtomicBoolean();
        final Instant since = Instant.now();
        volatile boolean synced;
        final Client client;

        Link(String node, String name, String url) {
            this.node = node;
            this.name = name;
            this.url = url;
            Set<String> none = Set.of();
            this.client = new Client("cluster", "cluster:" + name, new Identity("cluster:" + name, false, none, none, "cluster"), Client.NOWHERE, 1);
            this.client.uid = "cluster:" + node;
        }

        boolean send(String msg) {
            if (done.get()) {
                return false;
            }
            if (!out.offer(sized(msg, msg.length()))) {
                LOG.warning("cluster link to " + name + " is too slow; dropping it");
                done.set(true);
                return false;
            }
            tx.incrementAndGet();
            return true;
        }

        /** Queues a message, waiting while the queue is full, or returns false when the link ended. */
        boolean sendWaiting(String msg) {
            while (!done.get() && !Thread.currentThread().isInterrupted()) {
                if (Interruptible.succeeded(() -> out.offer(sized(msg, msg.length()), QUEUE_WAIT))) {
                    return true;
                }
            }
            return false;
        }
    }

    /** The messages read from another node that still have to be handled, in order. */
    static final class Incoming {
        private final Outbox<Outbox.Sized<Map<String, Object>>> waiting = new Outbox<>(QUEUE);
        private volatile boolean ended;

        /** Adds a message that was read from a text of this length, or returns false when there was no room for this long. */
        boolean add(Map<String, Object> message, int characters, Duration wait) throws InterruptedException {
            return waiting.offer(sized(message, characters), wait);
        }

        /** Says that nothing more will be added, and wakes up whoever waits for a message. */
        void end() {
            ended = true;
            waiting.offer(sized(Map.of(), 0));
        }

        /** The next message, or an empty one when none came for a second. */
        Map<String, Object> next() throws InterruptedException {
            Outbox.Sized<Map<String, Object>> message = waiting.poll(LONGEST_QUIET);
            return message == null ? Map.of() : message.value;
        }

        boolean isOver() {
            return ended && waiting.size() == 0;
        }

        /** Lets go of what nobody will handle any more. */
        void close() {
            waiting.close();
        }
    }

    /** How a link writes and closes, for either side of the WebSocket. */
    interface Wire {
        void sendText(String s) throws IOException;

        void close();
    }

    public Cluster(Server server) throws IOException {
        this.server = server;
        this.versions = server.store("cluster-versions.jsonl");
        this.http =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                        .sslContext(server.sslContext())
                        .build();
    }

    private Map<String, Object> cfg() {
        return server.config().cluster;
    }

    public boolean enabled() {
        return Json.bool(cfg(), "enabled", false) && !Json.str(cfg(), "secret", "").isEmpty();
    }

    /** The address other nodes reach this node at. */
    public String nodeUrl() {
        Config c = server.config();
        String host = server.publicHost();
        return "https://" + org.jtak.util.Hosts.forUrl(host) + ":" + c.httpsPort;
    }

    private Path dir(Store s) {
        return server.dataDir.resolve(s.dir());
    }

    private Store store(String id) {
        for (Store s : STORES) {
            if (s.id().equals(id)) {
                return s;
            }
        }
        return null;
    }

    private long tick() {
        return clock.updateAndGet(last -> Math.max(System.currentTimeMillis() * NANOS_PER_MILLISECOND, last + 1));
    }

    private void observe(long ts) {
        clock.accumulateAndGet(ts, Math::max);
    }

    static String vkey(String store, String key) {
        return store + "\u0000" + key;
    }

    /** Starts replication and dialing when the cluster is on. */
    public void start() {
        for (Path d : List.of(server.dataDir.resolve("db"), server.dataDir.resolve("files"), server.dataDir.resolve("profile-files"))) {
            String dirName = d.getFileName().toString();
            Collection.hook(d, (name, key, value, deleted) -> localChange(dirName + "/" + name, key, value, deleted));
        }
        server.broker.addListener(m -> forward(m, false));
        server.broker.onRouteOnly(m -> forward(m, true));
        server.broker.onIdentified(c -> presence(c, true));
        server.broker.onLeave(c -> presence(c, false));
        if (enabled()) {
            forgetOldDeletions();
            stamp();
            dialAll();
        }
    }

    private void localChange(String id, String key, Map<String, Object> value, boolean deleted) {
        if (!enabled() || store(id) == null) {
            return;
        }
        // A version of zero lets the record of any other node win.
        long ts = !deleted && Json.bool(value, Directory.RECORD_WAS_LOST, false) ? 0 : tick();
        versions.put(vkey(id, key), Json.map("t", ts, "d", deleted));
        broadcast(Json.write(Json.map("t", "kv", "c", id, "k", key, "v", deleted ? null : value, "d", deleted, "ts", ts)));
    }

    // Drops deletion marks older than any node is expected to stay away.
    private void forgetOldDeletions() {
        long oldest = (System.currentTimeMillis() - DELETION_MEMORY.toMillis()) * NANOS_PER_MILLISECOND;
        versions.entries().forEach((key, version) -> {
            if (Json.bool(version, "d", false) && Json.num(version, "t", 0) < oldest) {
                versions.delete(key);
            }
        });
    }

    /** Gives every existing record a version the first time the cluster is turned on. */
    private void stamp() {
        if (versions.size() > 0) {
            return;
        }
        stampAll(tick());
    }

    /** Gives every record this version, where zero lets any other node's copy win. */
    private void stampAll(long ts) {
        for (Store s : STORES) {
            Collection c = Collection.find(dir(s), s.name());
            if (c == null) {
                continue;
            }
            for (String k : c.keys()) {
                versions.put(vkey(s.id(), k), Json.map("t", ts, "d", false));
            }
        }
    }

    private void broadcast(String msg) {
        for (Link l : links.values()) {
            l.send(msg);
        }
    }

    private void forward(Message m, boolean routeOnly) {
        if (links.isEmpty() || m.from != null && m.from.kind.equals("cluster")) {
            return;
        }
        Map<String, Object> out =
                Json.map(
                        "t",
                        "cot",
                        "x",
                        new String(m.xml(), StandardCharsets.UTF_8),
                        "g",
                        new ArrayList<>(m.groups),
                        "e",
                        m.everyone,
                        "r",
                        routeOnly,
                        "nc",
                        m.noCache,
                        "nh",
                        m.noHistory,
                        "h",
                        m.hops,
                        "p",
                        m.passed.stream().map(p -> Json.map("id", p.serverId(), "name", p.serverName())).toList());
        broadcast(Json.write(out));
    }

    private void presence(Client c, boolean on) {
        if (links.isEmpty() || !isDevice(c)) {
            return;
        }
        broadcast(Json.write(Json.map("t", "here", "uid", c.uid, "name", c.callsign, "on", on)));
    }

    // Whether a connection is a device that said who it is, and not another server.
    private static boolean isDevice(Client c) {
        return !c.relay && !c.uid.isEmpty();
    }

    /** Whether a change from another node wins, which both nodes decide by the content when the versions are the same. */
    private static boolean isNewer(long version, Map<String, Object> value, Map<String, Object> current, Map<String, Object> before) {
        long own = current == null ? -1 : Json.num(current, "t", 0);
        if (version != own) {
            return version > own;
        }
        return textOf(value).compareTo(textOf(before)) > 0;
    }

    private static String textOf(Map<String, Object> value) {
        return value == null ? "" : Json.write(value);
    }

    /** Applies a change from another node when it is newer than what this node has. */
    void apply(Map<String, Object> m) {
        String id = Json.str(m, "c", "");
        String key = Json.str(m, "k", "");
        Store s = store(id);
        if (s == null || key.isEmpty()) {
            return;
        }
        long ts = Json.num(m, "ts", 0);
        boolean deleted = Json.bool(m, "d", false);
        observe(ts);
        Map<String, Object> value = deleted ? null : Json.obj(m, "v");
        Map<String, Object> before;
        Collection c = Collection.find(dir(s), s.name());
        if (c == null) {
            return;
        }
        // A local change holds the same lock while it writes the record and its version.
        synchronized (c) {
            before = c.get(key);
            if (!isNewer(ts, value, versions.get(vkey(id, key)), before)) {
                return;
            }
            c.applyRemote(key, value, deleted);
            versions.put(vkey(id, key), Json.map("t", ts, "d", deleted));
        }
        if (s.dir().equals("db")) {
            server.directory.changedElsewhere(s.name(), key, before);
        }
        if (s.blobs() && !deleted) {
            String hash = Json.str(value, "hash", "");
            if (org.jtak.store.Files.validHash(hash) && !Files.exists(blobPath(dir(s), hash))) {
                Thread.ofVirtual().name("cluster-blob").start(() -> fetchBlob(s, hash));
            }
        }
    }

    static Path blobPath(Path storeDir, String hash) {
        return storeDir.resolve("blobs").resolve(hash.substring(0, 2)).resolve(hash);
    }

    // Copies every file a record names that is not on this node, such as one an earlier transfer lost.
    private void fetchMissingBlobs() {
        if (!fetchingMissing.compareAndSet(false, true)) {
            return;
        }
        try {
            for (Store s : STORES) {
                Collection c = s.blobs() ? Collection.find(dir(s), s.name()) : null;
                if (c == null) {
                    continue;
                }
                for (Map<String, Object> v : c.values()) {
                    String hash = Json.str(v, "hash", "");
                    if (org.jtak.store.Files.validHash(hash) && !Files.exists(blobPath(dir(s), hash))) {
                        fetchBlob(s, hash);
                    }
                }
            }
        } finally {
            fetchingMissing.set(false);
        }
    }

    private void fetchBlob(Store s, String hash) {
        for (Link l : links.values()) {
            if (l.url.isEmpty()) {
                continue;
            }
            try {
                copyBlob(l.url, s, hash);
                return;
            } catch (IOException e) {
                LOG.warning("could not copy a file from cluster node " + l.name + ": " + Failures.reason(e));
            }
        }
    }

    private void copyBlob(String base, Store s, String hash) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/api/cluster/blob/" + s.dir() + "/" + hash))
                .timeout(MAX_QUIET_COPY).header("Authorization", "Cluster " + Json.str(cfg(), "secret", "")).GET().build();
        try (WebCalls.Download copy = WebCalls.open(http, request, MAX_QUIET_COPY)) {
            if (copy.statusCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + copy.statusCode());
            }
            storeBlob(copy.body(), s, hash);
        }
    }

    private void storeBlob(InputStream in, Store s, String hash) throws IOException {
        Path target = blobPath(dir(s), hash);
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), ".cluster-", ".tmp");
        try {
            MessageDigest md = Digests.sha256();
            try (var out = Files.newOutputStream(tmp)) {
                new DigestInputStream(new LimitedStream(in, MAX_BLOB_BYTES), md).transferTo(out);
            }
            if (!HexFormat.of().formatHex(md.digest()).equals(hash)) {
                throw new IOException("the copied file does not match its hash");
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** The blob a replicated record points at, for another node with the cluster secret, or null. */
    public Path blob(String storeDir, String hash) {
        for (Store s : STORES) {
            if (s.blobs() && s.dir().equals(storeDir) && org.jtak.store.Files.validHash(hash)) {
                Path p = blobPath(dir(s), hash);
                return Files.isRegularFile(p) ? p : null;
            }
        }
        return null;
    }

    /** True when a request carries this cluster's secret. */
    public boolean authorized(String header) {
        String secret = Json.str(cfg(), "secret", "");
        if (!enabled() || header == null || !header.regionMatches(true, 0, "Cluster ", 0, 8)) {
            return false;
        }
        return MessageDigest.isEqual(
                header.substring(8).strip().getBytes(StandardCharsets.UTF_8),
                secret.getBytes(StandardCharsets.UTF_8));
    }

    private String hello() {
        Config c = server.config();
        return Json.write(Json.map("t", "hello", "node", c.nodeId, "name", c.name, "url", nodeUrl()));
    }

    /** Runs a link from its hello to its end, on either side; returns when the link closes. */
    private void run(Wire wire, Map<String, Object> peerHello, String dialed, Incoming incoming) throws InterruptedException {
        String node = Json.str(peerHello, "node", "");
        if (!"hello".equals(Json.str(peerHello, "t", "")) || node.isEmpty() || node.equals(server.config().nodeId)) {
            wire.close();
            return;
        }
        String url = dialed.isEmpty() ? Json.str(peerHello, "url", "") : dialed;
        Link l = new Link(node, Json.str(peerHello, "name", node), url);
        if (links.putIfAbsent(node, l) != null) {
            LOG.fine("duplicate cluster link to " + l.name + " ignored");
            wire.close();
            return;
        }
        LOG.info("cluster node connected: " + l.name + " " + l.url);
        Thread writer = Thread.ofPlatform().daemon().name("cluster-out-" + l.name).start(() -> sendQueued(l, wire, waits.quiet));
        try {
            if (dialed.isEmpty() && !url.isEmpty()) {
                addMember(url);
                List<String> others = allMembers().stream().filter(member -> !member.equals(url)).toList();
                l.send(Json.write(Json.map("t", "members", "urls", others)));
            }
            Thread.ofVirtual().name("cluster-snap-" + l.name).start(() -> snapshot(l));
            Instant nextFileCheck = Instant.now().plus(waits.fileCheck);
            while (!l.done.get() && !closed && !incoming.isOver()) {
                Map<String, Object> m = incoming.next();
                if (l.synced && Instant.now().isAfter(nextFileCheck)) {
                    nextFileCheck = Instant.now().plus(waits.fileCheck);
                    Thread.ofVirtual().name("cluster-missing-files").start(this::fetchMissingBlobs);
                }
                if (m.isEmpty()) {
                    continue;
                }
                l.rx.incrementAndGet();
                receive(l, m);
            }
        } finally {
            l.done.set(true);
            writer.interrupt();
            l.out.close();
            l.client.close();
            links.remove(node, l);
            LOG.info("cluster node disconnected: " + l.name);
        }
    }

    /** Sends what is queued for a link, and a ping whenever it was quiet for a while, until the link ends or cannot be written to. */
    static void sendQueued(Link l, Wire wire, Duration quiet) {
        try {
            while (!l.done.get()) {
                Outbox.Sized<String> next = l.out.poll(quiet);
                wire.sendText(next == null ? "{\"t\":\"ping\"}" : next.value);
            }
        } catch (IOException | InterruptedException e) {
            l.done.set(true);
        }
        wire.close();
    }

    /** Sends every record and deletion of this node to a node that just connected. */
    void snapshot(Link l) {
        Map<String, Map<String, Long>> tombs = new LinkedHashMap<>();
        versions.entries().forEach((key, version) -> {
            if (Json.bool(version, "d", false)) {
                int separator = key.indexOf('\u0000');
                tombs.computeIfAbsent(key.substring(0, separator), store -> new LinkedHashMap<>())
                        .put(key.substring(separator + 1), Json.num(version, "t", 0));
            }
        });
        for (Store s : STORES) {
            Collection c = Collection.find(dir(s), s.name());
            if (c != null) {
                for (String k : c.keys()) {
                    Map<String, Object> v;
                    Map<String, Object> ver;
                    synchronized (c) {
                        v = c.get(k);
                        ver = versions.get(vkey(s.id(), k));
                    }
                    if (v != null && !l.sendWaiting(Json.write(Json.map("t", "kv", "c", s.id(), "k", k, "v", v, "d", false,
                            "ts", ver == null ? 0 : Json.num(ver, "t", 0))))) {
                        return;
                    }
                }
            }
            for (Map.Entry<String, Long> e : tombs.getOrDefault(s.id(), Map.of()).entrySet()) {
                if (!l.sendWaiting(Json.write(Json.map("t", "kv", "c", s.id(), "k", e.getKey(), "d", true, "ts", e.getValue())))) {
                    return;
                }
            }
        }
        for (Client c : server.broker.clients()) {
            if (isDevice(c)) {
                l.sendWaiting(Json.write(Json.map("t", "here", "uid", c.uid, "name", c.callsign, "on", true)));
            }
        }
        l.sendWaiting("{\"t\":\"synced\"}");
    }

    private void receive(Link l, Map<String, Object> m) {
        switch (Json.str(m, "t", "")) {
            case "kv" -> apply(m);
            case "synced" -> {
                l.synced = true;
                Thread.ofVirtual().name("cluster-missing-files").start(this::fetchMissingBlobs);
                LOG.info("cluster node in sync: " + l.name);
            }
            case "members" -> {
                boolean added = false;
                for (String u : Json.strings(m, "urls")) {
                    added |= addDial(u);
                }
                if (added) {
                    dialAll();
                }
            }
            case "cot" -> {
                CotEvent e;
                try {
                    e = CotEvent.parse(Json.str(m, "x", ""));
                } catch (RuntimeException ex) {
                    return;
                }
                Message msg = new Message(e, l.client, new LinkedHashSet<>(Json.strings(m, "g")));
                msg.everyone = Json.bool(m, "e", false);
                msg.noCache = Json.bool(m, "nc", false);
                msg.noHistory = Json.bool(m, "nh", false);
                msg.hops = Json.num(m, "h", 0);
                msg.passed = Json.objects(m, "p").stream().map(p -> new FedProto.Provenance(Json.str(p, "id", ""), Json.str(p, "name", ""))).toList();
                if (Json.bool(m, "r", false)) {
                    server.broker.route(msg);
                } else {
                    server.broker.publish(msg);
                }
            }
            case "here" -> {
                if (Json.bool(m, "on", false)) {
                    l.here.put(Json.str(m, "uid", ""), Json.str(m, "name", ""));
                } else {
                    l.here.remove(Json.str(m, "uid", ""));
                }
            }
            case "deliver" -> deliver(m);
            default -> {
            }
        }
    }

    // Hands an event another node addressed to devices of this node to them.
    private void deliver(Map<String, Object> m) {
        CotEvent e;
        try {
            e = CotEvent.parse(Json.str(m, "x", ""));
        } catch (RuntimeException ex) {
            LOG.log(Level.FINE, "cluster event for a device is not valid", ex);
            return;
        }
        Message message = Message.server(e);
        Json.strings(m, "to").stream().map(server.broker::byUid).filter(Objects::nonNull).forEach(c -> c.send(message));
    }

    /** Sends an event to those of these devices that are connected to other nodes. */
    public void sendTo(java.util.Collection<String> uids, CotEvent e) {
        for (Link l : links.values()) {
            List<String> there = uids.stream().filter(l.here::containsKey).toList();
            if (!there.isEmpty()) {
                l.send(Json.write(Json.map("t", "deliver", "x", e.toXmlString(), "to", there)));
            }
        }
    }

    /** The callsign of a device that is connected to another node, or null when no other node has it. */
    public String callsignElsewhere(String uid) {
        return links.values().stream().map(l -> l.here.get(uid)).filter(Objects::nonNull).findFirst().orElse(null);
    }

    /** The uid of a device with this callsign that is connected to another node, or null when no other node has it. */
    public String uidElsewhere(String callsign) {
        return links.values().stream().flatMap(l -> l.here.entrySet().stream()).filter(e -> e.getValue().equals(callsign))
                .map(Map.Entry::getKey).findFirst().orElse(null);
    }

    /** True when another node delivers a message to this recipient or keeps it until the recipient is back. */
    public boolean takesCareOf(Message m, CotEvent.Dest to) {
        boolean cameFromNode = m.from != null && m.from.kind.equals("cluster");
        return cameFromNode || links.values().stream()
                .anyMatch(l -> to.uid.isEmpty() ? l.here.containsValue(to.callsign) : l.here.containsKey(to.uid));
    }

    /** Serves a node that dialed in, on the HTTP connection thread until the link ends. */
    public void accept(WebSocket ws) throws IOException {
        Incoming incoming = new Incoming();
        ws.sendText(hello());
        WebSocket.Message first = ws.read();
        if (first == null) {
            return;
        }
        Map<String, Object> peer;
        try {
            peer = Json.parseObject(first.asText());
        } catch (RuntimeException e) {
            ws.close(org.jtak.http.WebSocket.CLOSE_PROTOCOL_ERROR);
            return;
        }
        Wire wire = new Wire() {
            @Override
            public void sendText(String s) throws IOException {
                ws.sendText(s);
            }

            @Override
            public void close() {
                ws.close(1000);
            }
        };
        Thread reader =
                Thread.ofPlatform()
                        .daemon()
                        .name("cluster-in")
                        .start(() -> {
                            try {
                                for (WebSocket.Message msg; (msg = ws.read()) != null; ) {
                                    try {
                                        String text = msg.asText();
                                        Map<String, Object> m = Json.parseObject(text);
                                        if (!"ping".equals(Json.str(m, "t", ""))
                                                && !incoming.add(m, text.length(), waits.answer)) {
                                            break;
                                        }
                                    } catch (RuntimeException e) {
                                        LOG.finest("bad cluster message");
                                    }
                                }
                            } catch (IOException | InterruptedException e) {
                                LOG.finest("cluster link read ended");
                            }
                            incoming.end();
                        });
        try {
            Interruptible.finished(() -> run(wire, peer, "", incoming));
        } finally {
            reader.interrupt();
            incoming.close();
            ws.close(1000);
        }
    }

    /** Opens and runs one outgoing link, returning when it ends. */
    private void dialOnce(String target) throws IOException, InterruptedException {
        Incoming incoming = new Incoming();
        CompletableFuture<Map<String, Object>> hello = new CompletableFuture<>();
        AtomicLong lastHeard = new AtomicLong(System.nanoTime());
        java.net.http.WebSocket.Listener listener =
                new java.net.http.WebSocket.Listener() {
                    private final StringBuilder buf = new StringBuilder();

                    @Override
                    public CompletionStage<?> onText(
                            java.net.http.WebSocket w, CharSequence data, boolean last) {
                        lastHeard.set(System.nanoTime());
                        buf.append(data);
                        if (buf.length() > MAX_MESSAGE_BYTES) {
                            end(w);
                            return null;
                        }
                        if (last) {
                            String s = buf.toString();
                            buf.setLength(0);
                            try {
                                Map<String, Object> m = Json.parseObject(s);
                                if (!hello.isDone()) {
                                    hello.complete(m);
                                } else if (!"ping".equals(Json.str(m, "t", ""))
                                        && !Interruptible.succeeded(() -> incoming.add(m, s.length(), waits.answer))) {
                                    end(w);
                                    return null;
                                }
                            } catch (RuntimeException e) {
                                LOG.finest("bad cluster message");
                            }
                        }
                        w.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onPing(java.net.http.WebSocket w, ByteBuffer message) {
                        lastHeard.set(System.nanoTime());
                        w.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onClose(
                            java.net.http.WebSocket w, int code, String reason) {
                        end(w);
                        return null;
                    }

                    @Override
                    public void onError(java.net.http.WebSocket w, Throwable error) {
                        end(w);
                    }

                    // An aborted socket reports nothing more, so the link and the wait for its hello end here.
                    private void end(java.net.http.WebSocket w) {
                        w.abort();
                        incoming.end();
                        hello.complete(Map.of());
                    }
                };
        String ws = target.replaceFirst("^https://", "wss://").replaceFirst("^http://", "ws://") + "/api/cluster/ws";
        java.net.http.WebSocket sock;
        try {
            sock = Interruptible.answer(http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                    .header("Authorization", "Cluster " + Json.str(cfg(), "secret", "")).buildAsync(URI.create(ws), listener), waits.answer.toMillis(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new IOException("the node did not answer");
        }
        try {
            sock.sendText(hello(), true).join();
            Map<String, Object> peer;
            try {
                peer = Interruptible.answer(hello, waits.answer.toMillis(), TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                throw new IOException("the node did not say hello");
            }
            Object lock = new Object();
            Wire wire = new Wire() {
                @Override
                public void sendText(String s) throws IOException {
                    synchronized (lock) {
                        try {
                            Interruptible.answer(sock.sendText(s, true), waits.send.toMillis(), TimeUnit.MILLISECONDS);
                        } catch (java.util.concurrent.TimeoutException e) {
                            throw new IOException("the node stopped reading");
                        }
                    }
                }

                @Override
                public void close() {
                    sock.abort();
                }
            };
            String name = Json.str(peer, "name", Json.str(peer, "node", ""));
            Thread watcher = Thread.ofVirtual().name("cluster-silence").start(Interruptible.loop(() -> endWhenSilent(name, lastHeard, incoming)));
            try {
                run(wire, peer, target, incoming);
            } finally {
                watcher.interrupt();
            }
        } finally {
            incoming.close();
            sock.abort();
        }
    }

    // A network drops a connection without a word when a node gets a new address or a router forgets it.
    private void endWhenSilent(String name, AtomicLong lastHeard, Incoming incoming) throws InterruptedException {
        for (long left = waits.silence.toNanos(); left > 0; left = waits.silence.toNanos() - (System.nanoTime() - lastHeard.get())) {
            TimeUnit.NANOSECONDS.sleep(left);
        }
        LOG.warning("cluster node " + name + " has said nothing for " + waits.silence.toSeconds() + " s, so its link is ended and made again");
        incoming.end();
    }

    private void dialAll() {
        for (String u : Json.strings(cfg(), "dial")) {
            dial(u);
        }
    }

    private void dial(String target) {
        if (!target.startsWith("https://")) {
            LOG.warning("cluster member " + target + " skipped: members must use https so the cluster secret stays encrypted");
            return;
        }
        if (dialState.putIfAbsent(target, "connecting") != null) {
            return;
        }
        Thread.ofVirtual().name("cluster-dial").start(Interruptible.loop(() -> {
            long delay = 1000;
            try {
                while (!closed && Json.strings(cfg(), "dial").contains(target)) {
                    try {
                        dialOnce(target);
                        dialState.put(target, "disconnected");
                        delay = 1000;
                    } catch (IOException | RuntimeException e) {
                        dialState.put(target, Failures.reason(e));
                    }
                    Thread.sleep(delay);
                    delay = Math.min(delay * 2, MAX_RETRY_DELAY_MS);
                }
            } finally {
                dialState.remove(target);
            }
        }));
    }

    private synchronized Set<String> allMembers() {
        Set<String> urls = new LinkedHashSet<>(Json.strings(cfg(), "dial"));
        urls.addAll(Json.strings(cfg(), "members"));
        return urls;
    }

    private synchronized void addMember(String url) {
        if (!isNewNode(url)) {
            return;
        }
        saveAddress("members", url);
    }

    private synchronized boolean addDial(String url) {
        if (!isNewNode(url)) {
            return false;
        }
        saveAddress("dial", url);
        return true;
    }

    private boolean isNewNode(String url) {
        return NODE_URL.matcher(url).matches() && !url.equals(nodeUrl()) && !allMembers().contains(url);
    }

    private void editCluster(java.util.function.Consumer<Map<String, Object>> change) throws IOException {
        server.changeConfig(c -> change.accept(c.cluster));
    }

    // Adds an address to one of the saved address lists.
    private void saveAddress(String list, String url) {
        try {
            editCluster(c -> {
                List<String> urls = new ArrayList<>(Json.strings(c, list));
                urls.add(url);
                c.put(list, urls);
            });
        } catch (IOException e) {
            LOG.log(Level.WARNING, "could not save the address of cluster node " + url, e);
        }
    }

    static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** A join code for another server, which carries the CA key and cluster secret and must be sent privately. */
    public String invite() throws IOException {
        if (server.config().httpsPort <= 0) {
            throw new IllegalArgumentException("the HTTPS port is off, so no other node can connect");
        }
        if (Json.str(cfg(), "secret", "").isEmpty() || !Json.bool(cfg(), "enabled", false)) {
            byte[] s = new byte[32];
            RANDOM.nextBytes(s);
            String secret = Json.str(cfg(), "secret", "").isEmpty() ? b64(s) : Json.str(cfg(), "secret", "");
            editCluster(c -> {
                c.put("secret", secret);
                c.put("enabled", true);
            });
            stamp();
        }
        Path certs = server.dataDir.resolve("certs");
        Map<String, Object> body = Json.map("v", 1, "url", nodeUrl(), "name", server.config().name,
                "secret", Json.str(cfg(), "secret", ""),
                "ca", Files.readString(certs.resolve("ca.pem")), "caKey", Files.readString(certs.resolve("ca-key.pem")),
                "missionKey", b64(Files.readAllBytes(certs.resolve("mission-token.key"))),
                "oauthKey", b64(Files.readAllBytes(certs.resolve("oauth-token.key"))));
        return CODE_PREFIX + b64(Json.write(body).getBytes(StandardCharsets.UTF_8));
    }

    /** Takes this node into the cluster of a code: its CA, keys and secret; the node must restart to use them. */
    public void join(String code) throws IOException {
        String compact = code == null ? "" : code.replaceAll("\\s+", "");
        if (!compact.startsWith(CODE_PREFIX)) {
            throw new IllegalArgumentException("this is not a cluster code (it should start with " + CODE_PREFIX + ")");
        }
        Map<String, Object> cc;
        try {
            cc =
                    Json.parseObject(
                            new String(
                                    Base64.getUrlDecoder()
                                            .decode(compact.substring(CODE_PREFIX.length())),
                                    StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("the cluster code is damaged; copy it again in full");
        }
        String url = Json.str(cc, "url", "");
        if (Json.num(cc, "v", 0) != 1 || !NODE_URL.matcher(url).matches() || Json.str(cc, "secret", "").isEmpty()) {
            throw new IllegalArgumentException("the cluster code is damaged; copy it again in full");
        }
        if (url.equals(nodeUrl())) {
            throw new IllegalArgumentException("this code was made on this server; use it on the server that should join");
        }
        byte[] missionKey;
        byte[] oauthKey;
        try {
            var caCert = Pem.readCertificates(Json.str(cc, "ca", "")).getFirst();
            var caKey = Pem.readPrivateKey(Json.str(cc, "caKey", ""));
            if (!CertAuthority.belongTogether(caCert, caKey)) {
                throw new IllegalArgumentException("the cluster code's CA key does not match its certificate");
            }
            missionKey = Base64.getUrlDecoder().decode(Json.str(cc, "missionKey", ""));
            oauthKey = Base64.getUrlDecoder().decode(Json.str(cc, "oauthKey", ""));
        } catch (java.security.GeneralSecurityException | RuntimeException e) {
            throw new IllegalArgumentException("the cluster code's certificate authority is not valid");
        }
        if (missionKey.length < 16 || oauthKey.length < 16) {
            throw new IllegalArgumentException("the cluster code has no signing keys");
        }
        Path certs = server.dataDir.resolve("certs");
        CertAuthority.replaceFiles(certs, Json.str(cc, "ca", ""), Json.str(cc, "caKey", ""));
        writeSecret(certs.resolve("mission-token.key"), missionKey);
        writeSecret(certs.resolve("oauth-token.key"), oauthKey);
        Files.deleteIfExists(certs.resolve("server.pem"));
        Files.deleteIfExists(certs.resolve("server-key.pem"));
        for (String k : versions.keys()) {
            versions.delete(k);
        }
        stampAll(0);
        editCluster(c -> {
            c.clear();
            c.put("enabled", true);
            c.put("secret", Json.str(cc, "secret", ""));
            c.put("dial", List.of(url));
            c.put("members", List.of());
        });
        LOG.info("joined the cluster through " + url + "; restart to use the cluster's certificate authority");
    }

    private static void writeSecret(Path p, byte[] data) throws IOException {
        org.jtak.util.PrivateFiles.write(p, data);
    }

    /** Stops replication and closes every link; the stores stay as they are. */
    public void leave() throws IOException {
        editCluster(Map::clear);
        for (Link l : links.values()) {
            l.done.set(true);
        }
        links.clear();
    }

    public Map<String, Object> status() {
        List<Map<String, Object>> nodes = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Link l : links.values()) {
            nodes.add(Json.map("name", l.name, "node", l.node, "url", l.url, "state", "connected", "since", l.since.toString(),
                    "synced", l.synced, "received", l.rx.get(), "sent", l.tx.get(), "devices", l.here.size()));
            seen.add(l.url);
        }
        for (Map.Entry<String, String> e : dialState.entrySet()) {
            if (!seen.contains(e.getKey())) {
                nodes.add(Json.map("name", e.getKey(), "url", e.getKey(), "state", "connecting", "error", e.getValue()));
            }
        }
        nodes.sort((a, b) -> Json.str(a, "name", "").compareTo(Json.str(b, "name", "")));
        return Json.map("enabled", enabled(), "node", server.config().nodeId, "url", nodeUrl(), "nodes", nodes);
    }

    public void close() {
        closed = true;
        for (Path d : List.of(server.dataDir.resolve("db"), server.dataDir.resolve("files"), server.dataDir.resolve("profile-files"))) {
            Collection.hook(d, null);
        }
        for (Link l : links.values()) {
            l.done.set(true);
        }
    }
}
