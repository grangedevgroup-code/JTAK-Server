package org.jtak.core;

import org.jtak.Config;
import org.jtak.Server;
import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.http.WebSocket;
import org.jtak.pki.Pem;
import org.jtak.store.Collection;
import org.jtak.util.Json;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Joins several JTAK nodes into one server that shares its stores and relays CoT between nodes. */
public final class Cluster {
    private static final int MAX_RETRY_DELAY_MS = 30_000;

    private static final int CONNECT_TIMEOUT_SECONDS = 20;
    // Copying a whole store to a joining node may take a while.
    private static final java.time.Duration SYNC_TIMEOUT = java.time.Duration.ofMinutes(30);
    private static final int QUEUE_WAIT_SECONDS = 20;
    private static final int HANDOFF_WAIT_SECONDS = 30;
    private static final Logger LOG = Logger.getLogger(Cluster.class.getName());
    public static final String CODE_PREFIX = "jtak-cluster:";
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
    private static final Duration FILE_CHECK_INTERVAL = Duration.ofMinutes(5);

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
    private final Object applying = new Object();
    private final Map<String, Link> links = new ConcurrentHashMap<>();
    private final Map<String, String> dialState = new ConcurrentHashMap<>();
    private final HttpClient http;
    private volatile boolean closed;
    private final AtomicBoolean fetchingMissing = new AtomicBoolean();

    /** One connected node. */
    static final class Link {
        final String node;
        final String name;
        final String url;
        final BlockingQueue<String> out = new LinkedBlockingQueue<>(QUEUE);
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
            this.client = new Client("cluster", "cluster:" + name, new Identity("cluster:" + name, false, none, none, "cluster"),
                    new Client.Sink() {
                        @Override
                        public void write(byte[] data, boolean protobuf) {
                        }

                        @Override
                        public void flush() {
                        }

                        @Override
                        public void close() {
                        }
                    }, 16);
            this.client.uid = "cluster:" + node;
        }

        boolean send(String msg) {
            if (done.get()) {
                return false;
            }
            if (!out.offer(msg)) {
                LOG.warning("cluster link to " + name + " is too slow; dropping it");
                done.set(true);
                return false;
            }
            return true;
        }

        /** Queues a message, waiting while the queue is full, or returns false when the link ended. */
        boolean sendWaiting(String msg) {
            try {
                while (!done.get()) {
                    if (out.offer(msg, QUEUE_WAIT_SECONDS, TimeUnit.SECONDS)) {
                        return true;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return false;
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
        while (true) {
            long now = System.currentTimeMillis() * NANOS_PER_MILLISECOND;
            long cur = clock.get();
            long next = Math.max(now, cur + 1);
            if (clock.compareAndSet(cur, next)) {
                return next;
            }
        }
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
        long ts = tick();
        versions.put(vkey(id, key), Json.map("t", ts, "d", deleted));
        broadcast(Json.write(Json.map("t", "kv", "c", id, "k", key, "v", deleted ? null : value, "d", deleted, "ts", ts)), null);
    }

    // Drops deletion marks older than any node is expected to stay away.
    private void forgetOldDeletions() {
        long oldest = (System.currentTimeMillis() - DELETION_MEMORY.toMillis()) * NANOS_PER_MILLISECOND;
        for (String k : versions.keys()) {
            Map<String, Object> v = versions.get(k);
            if (v != null && Json.bool(v, "d", false) && Json.num(v, "t", 0) < oldest) {
                versions.delete(k);
            }
        }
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

    private void broadcast(String msg, Link except) {
        for (Link l : links.values()) {
            if (l != except && l.send(msg)) {
                l.tx.incrementAndGet();
            }
        }
    }

    private void forward(Message m, boolean routeOnly) {
        if (links.isEmpty() || !enabled() || m.from != null && m.from.kind.equals("cluster")) {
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
                        m.noHistory);
        broadcast(Json.write(out), null);
    }

    private void presence(Client c, boolean on) {
        if (links.isEmpty() || !enabled() || c.relay || c.kind.equals("cluster") || c.uid.isEmpty()) {
            return;
        }
        broadcast(Json.write(Json.map("t", "here", "uid", c.uid, "name", c.callsign, "on", on)), null);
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
        synchronized (applying) {
            Map<String, Object> cur = versions.get(vkey(id, key));
            if (cur != null && Json.num(cur, "t", 0) >= ts) {
                return;
            }
            Collection c = Collection.find(dir(s), s.name());
            if (c == null) {
                return;
            }
            c.applyRemote(key, value, deleted);
            versions.put(vkey(id, key), Json.map("t", ts, "d", deleted));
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
                LOG.warning("could not copy a file from cluster node " + l.name + ": " + e.getMessage());
            }
        }
    }

    private void copyBlob(String base, Store s, String hash) throws IOException {
        HttpResponse<InputStream> r;
        try {
            r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/cluster/blob/" + s.dir() + "/" + hash))
                    .timeout(SYNC_TIMEOUT).header("Authorization", "Cluster " + Json.str(cfg(), "secret", "")).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
        if (r.statusCode() != 200) {
            r.body().close();
            throw new IOException("HTTP " + r.statusCode());
        }
        Path target = blobPath(dir(s), hash);
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), ".cluster-", ".tmp");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long total = 0;
            try (InputStream in = r.body(); var out = Files.newOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) {
                    total += n;
                    if (total > MAX_BLOB_BYTES) {
                        throw new IOException("the file is larger than the limit");
                    }
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
            if (!HexFormat.of().formatHex(md.digest()).equals(hash)) {
                throw new IOException("the copied file does not match its hash");
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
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

    /** Queues the end marker for a link, waiting for room so a full queue cannot swallow it. */
    private static void endOf(BlockingQueue<Map<String, Object>> incoming) {
        Thread.ofVirtual().name("cluster-end").start(() -> {
            try {
                if (!incoming.offer(Map.of("__end", true), 2, TimeUnit.MINUTES)) {
                    LOG.fine("cluster link ended while its queue stayed full");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** Runs a link from its hello to its end, on either side; returns when the link closes. */
    private void run(
            Wire wire,
            Map<String, Object> peerHello,
            boolean dialer,
            String dialUrl,
            BlockingQueue<Map<String, Object>> incoming)
            throws InterruptedException {
        String node = Json.str(peerHello, "node", "");
        if (!"hello".equals(Json.str(peerHello, "t", "")) || node.isEmpty() || node.equals(server.config().nodeId)) {
            wire.close();
            return;
        }
        String url = dialer && !dialUrl.isEmpty() ? dialUrl : Json.str(peerHello, "url", "");
        Link l = new Link(node, Json.str(peerHello, "name", node), url);
        if (links.putIfAbsent(node, l) != null) {
            LOG.fine("duplicate cluster link to " + l.name + " ignored");
            wire.close();
            return;
        }
        LOG.info("cluster node connected: " + l.name + " " + l.url);
        Thread writer = Thread.ofPlatform().daemon().name("cluster-out-" + l.name).start(() -> {
            try {
                while (!l.done.get()) {
                    String s = l.out.poll(QUEUE_WAIT_SECONDS, TimeUnit.SECONDS);
                    wire.sendText(s == null ? "{\"t\":\"ping\"}" : s);
                }
            } catch (IOException | InterruptedException e) {
                l.done.set(true);
            }
            wire.close();
        });
        try {
            if (!dialer && !url.isEmpty()) {
                addMember(url);
                List<String> others = new ArrayList<>();
                for (String u : allMembers()) {
                    if (!u.equals(url) && !others.contains(u)) {
                        others.add(u);
                    }
                }
                l.send(Json.write(Json.map("t", "members", "urls", others)));
            }
            Thread.ofVirtual().name("cluster-snap-" + l.name).start(() -> snapshot(l));
            Instant nextFileCheck = Instant.now().plus(FILE_CHECK_INTERVAL);
            while (!l.done.get() && !closed) {
                Map<String, Object> m = incoming.poll(1, TimeUnit.SECONDS);
                if (l.synced && Instant.now().isAfter(nextFileCheck)) {
                    nextFileCheck = Instant.now().plus(FILE_CHECK_INTERVAL);
                    Thread.ofVirtual().name("cluster-missing-files").start(this::fetchMissingBlobs);
                }
                if (m == null) {
                    continue;
                }
                if (m.containsKey("__end")) {
                    break;
                }
                l.rx.incrementAndGet();
                receive(l, m);
            }
        } finally {
            l.done.set(true);
            writer.interrupt();
            links.remove(node, l);
            LOG.info("cluster node disconnected: " + l.name);
        }
    }

    private void snapshot(Link l) {
        Map<String, Map<String, Long>> tombs = new LinkedHashMap<>();
        for (String k : versions.keys()) {
            Map<String, Object> v = versions.get(k);
            if (v != null && Json.bool(v, "d", false)) {
                int i = k.indexOf('\u0000');
                tombs.computeIfAbsent(k.substring(0, i), x -> new LinkedHashMap<>())
                        .put(k.substring(i + 1), Json.num(v, "t", 0));
            }
        }
        for (Store s : STORES) {
            Collection c = Collection.find(dir(s), s.name());
            if (c != null) {
                for (String k : c.keys()) {
                    Map<String, Object> v = c.get(k);
                    Map<String, Object> ver = versions.get(vkey(s.id(), k));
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
            if (!c.relay && !c.kind.equals("cluster") && !c.uid.isEmpty()) {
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
            default -> {
            }
        }
    }

    /** True when a device with this uid is connected to another node. */
    public boolean elsewhere(String uid) {
        for (Link l : links.values()) {
            if (l.here.containsKey(uid)) {
                return true;
            }
        }
        return false;
    }

    /** Serves a node that dialed in, on the HTTP connection thread until the link ends. */
    public void accept(WebSocket ws) throws IOException {
        BlockingQueue<Map<String, Object>> incoming = new LinkedBlockingQueue<>(QUEUE);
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
                                        Map<String, Object> m = Json.parseObject(msg.asText());
                                        if (!"ping".equals(Json.str(m, "t", ""))
                                                && !incoming.offer(
                                                        m,
                                                        HANDOFF_WAIT_SECONDS,
                                                        TimeUnit.SECONDS)) {
                                            break;
                                        }
                                    } catch (RuntimeException e) {
                                        LOG.finest("bad cluster message");
                                    }
                                }
                            } catch (IOException | InterruptedException e) {
                                LOG.finest("cluster link read ended");
                            }
                            endOf(incoming);
                        });
        try {
            run(wire, peer, false, "", incoming);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            reader.interrupt();
            ws.close(1000);
        }
    }

    /** Opens and runs one outgoing link, returning when it ends. */
    private void dialOnce(String target) throws IOException, InterruptedException {
        BlockingQueue<Map<String, Object>> incoming = new LinkedBlockingQueue<>(QUEUE);
        CompletableFuture<Map<String, Object>> hello = new CompletableFuture<>();
        java.net.http.WebSocket.Listener listener =
                new java.net.http.WebSocket.Listener() {
                    private final StringBuilder buf = new StringBuilder();

                    @Override
                    public CompletionStage<?> onText(
                            java.net.http.WebSocket w, CharSequence data, boolean last) {
                        buf.append(data);
                        if (buf.length() > MAX_MESSAGE_BYTES) {
                            w.abort();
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
                                        && !incoming.offer(
                                                m, HANDOFF_WAIT_SECONDS, TimeUnit.SECONDS)) {
                                    w.abort();
                                }
                            } catch (RuntimeException e) {
                                LOG.finest("bad cluster message");
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        w.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onClose(
                            java.net.http.WebSocket w, int code, String reason) {
                        endOf(incoming);
                        hello.complete(Map.of());
                        return null;
                    }

                    @Override
                    public void onError(java.net.http.WebSocket w, Throwable error) {
                        endOf(incoming);
                        hello.complete(Map.of());
                    }
                };
        String ws = target.replaceFirst("^https://", "wss://").replaceFirst("^http://", "ws://") + "/api/cluster/ws";
        java.net.http.WebSocket sock;
        try {
            sock = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                    .header("Authorization", "Cluster " + Json.str(cfg(), "secret", "")).buildAsync(URI.create(ws), listener)
                    .get(HANDOFF_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            Throwable c = e.getCause() == null ? e : e.getCause();
            throw new IOException(c.getMessage() == null ? c.getClass().getSimpleName() : c.getMessage());
        }
        sock.sendText(hello(), true).join();
        Map<String, Object> peer;
        try {
            peer = hello.get(HANDOFF_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            sock.abort();
            throw new IOException("the node did not say hello");
        }
        Object lock = new Object();
        Wire wire = new Wire() {
            @Override
            public void sendText(String s) throws IOException {
                synchronized (lock) {
                    try {
                        sock.sendText(s, true).get(60, TimeUnit.SECONDS);
                    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                        throw new IOException("cluster send failed");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted");
                    }
                }
            }

            @Override
            public void close() {
                sock.abort();
            }
        };
        run(wire, peer, true, target, incoming);
    }

    private void dialAll() {
        if (!enabled()) {
            return;
        }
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
        Thread.ofVirtual().name("cluster-dial").start(() -> {
            long delay = 1000;
            try {
                while (!closed && enabled() && Json.strings(cfg(), "dial").contains(target)) {
                    try {
                        dialOnce(target);
                        dialState.put(target, "disconnected");
                        delay = 1000;
                    } catch (IOException e) {
                        dialState.put(target, e.getMessage() == null ? "failed" : e.getMessage());
                    }
                    Thread.sleep(delay);
                    delay = Math.min(delay * 2, MAX_RETRY_DELAY_MS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                dialState.remove(target);
            }
        });
    }

    private synchronized List<String> allMembers() {
        List<String> out = new ArrayList<>(Json.strings(cfg(), "dial"));
        for (String u : Json.strings(cfg(), "members")) {
            if (!out.contains(u)) {
                out.add(u);
            }
        }
        return out;
    }

    private synchronized void addMember(String url) {
        if (url.equals(nodeUrl()) || allMembers().contains(url)) {
            return;
        }
        editCluster(c -> {
            List<String> m = new ArrayList<>(Json.strings(c, "members"));
            m.add(url);
            c.put("members", m);
        });
    }

    private synchronized boolean addDial(String url) {
        if (url.isEmpty() || url.equals(nodeUrl()) || allMembers().contains(url) || !url.matches("https://[A-Za-z0-9.:\\[\\]-]{1,300}")) {
            return false;
        }
        editCluster(c -> {
            List<String> d = new ArrayList<>(Json.strings(c, "dial"));
            d.add(url);
            c.put("dial", d);
        });
        return true;
    }

    private void editCluster(java.util.function.Consumer<Map<String, Object>> change) {
        Config c = new Config();
        c.apply(server.config().toJson());
        Map<String, Object> cl = new LinkedHashMap<>(server.config().cluster);
        change.accept(cl);
        c.cluster = cl;
        try {
            server.updateConfig(c);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "could not save cluster settings", e);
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
        if (Json.num(cc, "v", 0) != 1 || !url.matches("https://[A-Za-z0-9.:\\[\\]-]{1,300}") || Json.str(cc, "secret", "").isEmpty()) {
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
            java.security.Signature sig =
                    java.security.Signature.getInstance(
                            caKey.getAlgorithm().equals("EC")
                                    ? "SHA256withECDSA"
                                    : "SHA256withRSA");
            sig.initSign(caKey);
            sig.update(new byte[] {1, 2, 3});
            byte[] s = sig.sign();
            sig.initVerify(caCert.getPublicKey());
            sig.update(new byte[] {1, 2, 3});
            if (!sig.verify(s)) {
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
        writeSecret(certs.resolve("ca-key.pem"), Json.str(cc, "caKey", "").getBytes(StandardCharsets.US_ASCII));
        Files.writeString(certs.resolve("ca.pem"), Json.str(cc, "ca", ""));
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
    public void leave() {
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
            if (!seen.contains(e.getKey()) && !e.getValue().isEmpty()) {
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
