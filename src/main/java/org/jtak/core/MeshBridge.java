package org.jtak.core;

import org.jtak.Config;
import org.jtak.auth.Directory;
import org.jtak.auth.SignIn;
import org.jtak.cot.CotEvent;
import org.jtak.cot.GeoChat;
import org.jtak.mesh.Meshtastic;
import org.jtak.mqtt.Broker;
import org.jtak.mqtt.MqttClient;
import org.jtak.mqtt.Packets;
import org.jtak.util.Failures;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.jtak.util.Outbox;
import org.jtak.util.Xml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Bridges positions and chat between Meshtastic radios and TAK through an MQTT broker. */
public final class MeshBridge {
    private static final int MAX_RETRY_DELAY_MS = 60_000;
    private static final int RECONNECT_PAUSE_MS = 60_000;
    // Altitudes below this are treated as bad readings rather than real heights.
    private static final double MIN_ALTITUDE_METERS = -1000;

    private static final int DEFAULT_MQTT_PORT = Config.DEFAULT_MQTT_PORT;
    private static final int OUTBOX_MESSAGES = 512;
    private static final Duration LONGEST_WAIT = Duration.ofSeconds(1);
    private static final int FORGET_NODES_AFTER_HOURS = 48;
    private static final int NODE_STALE_SECONDS = 900;
    private static final int FIRST_ANNOUNCE_DELAY_SECONDS = 20;
    // How often at most one device's position is sent to the mesh.
    private static final int DEFAULT_INTERVAL_SECONDS = 60;
    private static final int MIN_INTERVAL_SECONDS = 5;
    private static final String FEED = "meshtastic";
    // What the uid of a radio starts with until its ATAK plugin tells the uid of the device.
    private static final String NODE_UID = "MESHTASTIC-";
    // Radio messages stay short, so chat sent to the mesh is cut to this many bytes and names to this many characters.
    private static final int MAX_MESH_TEXT_BYTES = 200;
    private static final int MAX_LONG_NAME_BYTES = 36;
    private static final int MAX_TAK_CHAT_CHARS = 2000;
    private static final int MAX_UID_CHARS = 128;

    private static final Logger LOG = Logger.getLogger(MeshBridge.class.getName());
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Supplier<Config> config;
    private final org.jtak.net.ConnectionGuard guard;
    private final org.jtak.core.Broker tak;
    private final Directory directory;
    private volatile Run run;

    /** A radio seen on the mesh. */
    static final class Node {
        final long num;
        String longName = "";
        String shortName = "";
        double lat;
        double lon;
        double alt;
        boolean hasAlt;
        boolean hasPos;
        int battery;
        double speed;
        double course;
        boolean hasTrack;
        String takUid = "";
        String callsign = "";
        String team = "";
        String role = "";
        Instant lastSeen = Instant.now();
        Instant lastPub = Instant.EPOCH;

        Node(long num) {
            this.num = num;
        }
    }

    record Key(String name, byte[] key) {
    }

    /** One running bridge with its settings. */
    final class Run {
        final Map<String, Object> cfg;
        final long nodeNum;
        final String root;
        final Map<String, byte[]> keys = new LinkedHashMap<>();
        final Map<Integer, List<Key>> byHash = new LinkedHashMap<>();
        final Key down;
        final Map<Long, Node> nodes = new ConcurrentHashMap<>();
        final Map<Long, Instant> seen = new ConcurrentHashMap<>();
        final Map<String, Instant> lastSent = new ConcurrentHashMap<>();
        final AtomicLong in = new AtomicLong();
        final AtomicLong out = new AtomicLong();
        final AtomicLong bad = new AtomicLong();
        final Outbox<Message> outbox = new Outbox<>(OUTBOX_MESSAGES);
        final Consumer<Message> tap = this::offer;
        Broker broker;
        int brokerPort;
        String brokerError = "";
        volatile MqttClient up;
        volatile String upState = "";
        volatile String upError = "";
        volatile boolean stop;

        Run(Map<String, Object> cfg) {
            this.cfg = cfg;
            long n = Json.num(cfg, "nodeNum", 0);
            if (n <= 0) {
                n = (config.get().nodeId.hashCode() & 0x7fffffffL) | 0x10000000L;
            }
            this.nodeNum = n & 0xffffffffL;
            this.root = Json.str(cfg, "root", "msh/US").replaceAll("/+$", "");
            List<Map<String, Object>> channels = Json.objects(cfg, "channels");
            if (channels.isEmpty()) {
                channels = List.of(Json.map("name", "LongFast", "key", "AQ=="));
            }
            for (Map<String, Object> ch : channels) {
                String name = Json.str(ch, "name", "").strip();
                if (name.isEmpty()) {
                    throw new IllegalArgumentException("every Meshtastic channel needs a name");
                }
                byte[] k = Meshtastic.parseKey(Json.str(ch, "key", ""));
                keys.put(name, k);
                byHash.computeIfAbsent(Meshtastic.channelHash(name, k), x -> new ArrayList<>()).add(new Key(name, k));
            }
            String dn = Json.str(cfg, "downlinkChannel", "");
            if (dn.isEmpty() || !keys.containsKey(dn)) {
                dn = keys.keySet().iterator().next();
            }
            this.down = new Key(dn, keys.get(dn));
        }

        String opt(String k) {
            return Json.str(cfg, k, "");
        }

        Set<String> groups() {
            return opt("group").isEmpty() ? Set.of() : Set.of(opt("group"));
        }

        void offer(Message m) {
            if (m.feed.equals(FEED) || m.event.uid.startsWith(NODE_UID)) {
                return;
            }
            CotEvent e = m.event;
            boolean sa = org.jtak.core.Broker.isSa(e);
            boolean chat = e.type.equals("b-t-f") && Telegram.toEveryone(e) && !fromMesh(e);
            if (!sa && !chat || !e.destinations().isEmpty()) {
                return;
            }
            if (!opt("group").isEmpty() && !m.everyone && !m.groups.contains(opt("group"))) {
                return;
            }
            outbox.offer(m);
        }
    }

    public MeshBridge(org.jtak.core.Broker tak, Directory directory, Supplier<Config> config,
                      org.jtak.net.ConnectionGuard guard) {
        this.tak = tak;
        this.guard = guard;
        this.directory = directory;
        this.config = config;
    }

    static boolean fromMesh(CotEvent e) {
        Xml c = e.detail.child("__chat");
        Xml g = c == null ? null : c.child("chatgrp");
        return g != null && g.attr("uid0").startsWith(NODE_UID);
    }

    private Map<String, Object> cfg() {
        return config.get().meshtastic;
    }

    /** Starts, restarts or stops the bridge to match the settings. */
    public synchronized void apply() {
        Map<String, Object> cfg = cfg();
        Run cur = run;
        if (cur != null && cur.cfg.equals(cfg)) {
            return;
        }
        if (cur != null) {
            stop(cur);
            run = null;
        }
        if (!Json.bool(cfg, "enabled", false)) {
            return;
        }
        Run r;
        try {
            r = new Run(new LinkedHashMap<>(cfg));
        } catch (IllegalArgumentException e) {
            LOG.warning("Meshtastic bridge not started: " + e.getMessage());
            return;
        }
        if (!r.opt("group").isEmpty() && Directory.validGroup(r.opt("group"))) {
            directory.ensureGroup(r.opt("group"));
        }
        int port = (int) Json.num(cfg, "brokerPort", DEFAULT_MQTT_PORT);
        if (port > 0) {
            Broker b = new Broker();
            b.guard = guard;
            b.auth = (id, user, pass, remote) -> signIn(r, user, pass);
            b.onPublish = m -> inbound(r, m);
            try {
                r.brokerPort = b.listen(config.get().bind, port);
                r.broker = b;
                LOG.info("Meshtastic MQTT broker listening on " + r.brokerPort);
            } catch (IOException e) {
                r.brokerError = "port " + port + " is not available: " + Failures.reason(e);
                LOG.warning("Meshtastic MQTT broker not started: " + r.brokerError);
            }
        }
        if (!r.opt("upstream").isEmpty()) {
            Thread.ofVirtual().name("mesh-upstream").start(Interruptible.loop(() -> upstream(r)));
        }
        if (Json.bool(cfg, "downlink", false)) {
            tak.addListener(r.tap);
            Thread.ofVirtual().name("mesh-down").start(Interruptible.loop(() -> downlink(r)));
        }
        Thread.ofVirtual().name("mesh-maint").start(Interruptible.loop(() -> maintain(r)));
        run = r;
    }

    private SignIn signIn(Run r, String user, String pass) {
        if (Json.bool(r.cfg, "brokerAnonymous", false)) {
            return SignIn.NOBODY;
        }
        SignIn who = new SignIn(user, directory.unchanged(user));
        return directory.authenticate(user, pass) == null ? null : who;
    }

    /** Drops the MQTT clients of an account that signed in with an earlier password. */
    public void dropOutdated(String name) {
        Run r = run;
        if (r != null && r.broker != null) {
            r.broker.dropOutdated(name);
        }
    }

    /** Drops the MQTT clients of an account that was removed or disabled. */
    public void refreshUser(String name) {
        Run r = run;
        if (r != null && r.broker != null && directory.signedIn(name, "mqtt") == null) {
            r.broker.disconnect(name);
        }
    }

    private void stop(Run r) {
        r.stop = true;
        tak.removeListener(r.tap);
        r.outbox.close();
        if (r.broker != null) {
            r.broker.close();
        }
        MqttClient c = r.up;
        if (c != null) {
            c.close();
        }
    }

    public synchronized void close() {
        Run r = run;
        if (r != null) {
            stop(r);
            run = null;
        }
    }

    private void upstream(Run r) throws InterruptedException {
        long delay = 1000;
        while (!r.stop) {
            r.upState = "connecting";
            MqttClient c = null;
            try {
                c = MqttClient.connect(r.opt("upstream"), "jtak-" + Meshtastic.nodeId(r.nodeNum).substring(1), "", "");
                c.subscribe(r.root + "/2/#");
                r.up = c;
                r.upState = "connected";
                r.upError = "";
                delay = 1000;
                LOG.info("Meshtastic upstream broker connected");
                while (!r.stop && !c.isClosed()) {
                    Packets.Message m = c.messages.poll(1, TimeUnit.SECONDS);
                    if (m != null) {
                        inbound(r, m);
                    }
                }
                r.upState = "waiting";
                r.upError = "connection lost";
            } catch (IOException e) {
                r.upState = "waiting";
                r.upError = Failures.reason(e);
                LOG.fine("Meshtastic upstream broker unavailable: " + Failures.reason(e));
            } finally {
                r.up = null;
                if (c != null) {
                    c.close();
                }
            }
            Thread.sleep(delay);
            delay = Math.min(delay * 2, MAX_RETRY_DELAY_MS);
        }
    }

    private void maintain(Run r) throws InterruptedException {
        while (!r.stop) {
            Thread.sleep(RECONNECT_PAUSE_MS);
            Instant now = Instant.now();
            r.seen.values().removeIf(t -> t.isBefore(now.minus(Duration.ofMinutes(10))));
            r.nodes.values().removeIf(n -> n.lastSeen.isBefore(now.minus(Duration.ofHours(FORGET_NODES_AFTER_HOURS))));
            r.lastSent.values().removeIf(t -> t.isBefore(now.minus(Duration.ofHours(1))));
        }
    }

    // Takes in one message, and keeps the connection it came over when the message cannot be handled.
    void inbound(Run r, Packets.Message m) {
        try {
            read(r, m);
        } catch (RuntimeException e) {
            r.bad.incrementAndGet();
            LOG.log(Level.WARNING, "could not handle a Meshtastic message on " + m.topic(), e);
        }
    }

    private void read(Run r, Packets.Message m) {
        String t = m.topic();
        if (t.contains("/2/e/") || t.contains("/2/c/")) {
            try {
                Meshtastic.Envelope env = Meshtastic.Envelope.parse(m.payload());
                handle(r, env.packet, env.channelId);
            } catch (IllegalArgumentException e) {
                r.bad.incrementAndGet();
            }
        } else if (t.contains("/2/json/")) {
            handleJson(r, m.payload());
        }
    }

    static boolean knownPort(int p) {
        return List.of(
                        1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 32, 33, 34, 64, 65, 66, 67, 68, 69, 70, 71,
                        72, 73, 74, 256, 257)
                .contains(p);
    }

    private Meshtastic.Data decrypt(Run r, Meshtastic.Packet p, String channelId) {
        byte[] k = r.keys.get(channelId);
        if (k != null) {
            Meshtastic.Data d = tryKey(k, p);
            if (d != null) {
                return d;
            }
        }
        for (Key mk : r.byHash.getOrDefault((int) p.channel, List.of())) {
            if (!mk.name().equals(channelId)) {
                Meshtastic.Data d = tryKey(mk.key(), p);
                if (d != null) {
                    return d;
                }
            }
        }
        return null;
    }

    private static Meshtastic.Data tryKey(byte[] key, Meshtastic.Packet p) {
        try {
            Meshtastic.Data d = Meshtastic.Data.parse(Meshtastic.crypt(key, p.id, p.from, p.encrypted));
            return knownPort(d.portnum) ? d : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static boolean printable(String s) {
        return !s.isEmpty()
                && s.codePoints()
                        .noneMatch(c -> Character.isISOControl(c) || !Character.isDefined(c));
    }

    static boolean validUid(String s) {
        return s.length() <= MAX_UID_CHARS
                && s.chars()
                        .noneMatch(c ->
                                c == '<'
                                        || c == '>'
                                        || c == '"'
                                        || c == '&'
                                        || Character.isWhitespace(c));
    }

    void handle(Run r, Meshtastic.Packet p, String channelId) {
        if (p.from == 0 || p.from == r.nodeNum) {
            return;
        }
        if (p.id != 0 && r.seen.put(p.from << 32 | p.id, Instant.now()) != null) {
            return;
        }
        Meshtastic.Data data = p.decoded;
        if (data == null && p.encrypted != null && p.encrypted.length > 0) {
            data = decrypt(r, p, channelId);
            if (data == null) {
                r.bad.incrementAndGet();
                return;
            }
        }
        if (data == null) {
            return;
        }
        r.in.incrementAndGet();
        Node n = r.nodes.computeIfAbsent(p.from, Node::new);
        CotEvent ev = null;
        CotEvent chatEv = null;
        synchronized (n) {
            n.lastSeen = Instant.now();
            NodeUpdate update;
            try {
                update = update(n, p, data);
            } catch (IllegalArgumentException e) {
                r.bad.incrementAndGet();
                return;
            }
            if (update.publish() && n.lastPub.plusSeconds(2).isBefore(Instant.now())) {
                n.lastPub = Instant.now();
                ev = nodeEvent(n);
            }
            if (update.chat() != null) {
                chatEv = update.chat().event(n);
            }
        }
        if (ev != null) {
            publish(r, ev, false);
        }
        if (chatEv != null) {
            publish(r, chatEv, true);
        }
    }

    /** What a packet calls for, which is sending the node's position again, passing on a chat message, or neither. */
    private record NodeUpdate(boolean publish, Chat chat) {
        static final NodeUpdate NONE = new NodeUpdate(false, null);
    }

    /** A chat message from the mesh, for everyone or for the device with the given UID. */
    private record Chat(String text, String toUid, String toCallsign) {
        static Chat toEveryone(String text) {
            return new Chat(text, GeoChat.ALL, GeoChat.ALL);
        }

        CotEvent event(Node sender) {
            CotEvent e = GeoChat.message(callsign(sender), uid(sender), toCallsign, toUid, shortened(text));
            if (!toUid.equals(GeoChat.ALL)) {
                e.detail.child("marti").child("dest").attr("uid", toUid);
            }
            return e;
        }
    }

    /** The chat in a packet from the ATAK plugin, or null when there is none to pass on. */
    private static Chat chatOf(Meshtastic.Packet p, Meshtastic.TakPacket t) {
        if (!t.hasChat || t.compressed || !printable(t.message)) {
            return null;
        }
        if (!t.to.isEmpty() && !t.to.equals(GeoChat.ALL)) {
            if (!printable(t.to) || !validUid(t.to)) {
                return null;
            }
            return new Chat(t.message, t.to, printable(t.toCallsign) ? t.toCallsign : t.to);
        }
        return p.to == Meshtastic.BROADCAST ? Chat.toEveryone(t.message) : null;
    }

    private static NodeUpdate update(Node n, Meshtastic.Packet p, Meshtastic.Data data) {
        return switch (data.portnum) {
            case Meshtastic.PORT_NODEINFO -> new NodeUpdate(updateNames(n, data), null);
            case Meshtastic.PORT_POSITION -> new NodeUpdate(updatePosition(n, data), null);
            case Meshtastic.PORT_TELEMETRY -> {
                int battery = Meshtastic.battery(data.payload);
                if (battery >= 0) {
                    n.battery = Math.min(battery, 100);
                }
                yield NodeUpdate.NONE;
            }
            case Meshtastic.PORT_TEXT -> {
                String text = new String(data.payload, StandardCharsets.UTF_8).strip();
                boolean isChat = p.to == Meshtastic.BROADCAST && !text.isEmpty() && !text.contains("\ufffd");
                yield new NodeUpdate(false, isChat ? Chat.toEveryone(text) : null);
            }
            case Meshtastic.PORT_ATAK -> {
                Meshtastic.TakPacket t = Meshtastic.TakPacket.parse(data.payload);
                boolean moved = updateFromTak(n, t);
                yield new NodeUpdate(moved, chatOf(p, t));
            }
            default -> NodeUpdate.NONE;
        };
    }

    private static boolean updateNames(Node n, Meshtastic.Data data) {
        Meshtastic.User u = Meshtastic.User.parse(data.payload);
        if (printable(u.longName)) {
            n.longName = u.longName;
        }
        if (printable(u.shortName)) {
            n.shortName = u.shortName;
        }
        return n.hasPos;
    }

    private static boolean updatePosition(Node n, Meshtastic.Data data) {
        Meshtastic.Position pos = Meshtastic.Position.parse(data.payload);
        if (pos.hasPosition && org.jtak.util.Geo.isOnGlobe(pos.lat(), pos.lon())) {
            n.lat = pos.lat();
            n.lon = pos.lon();
            n.hasPos = true;
            n.alt = pos.altitude;
            n.hasAlt = pos.hasAltitude;
            if (pos.hasTrack) {
                n.course = pos.course();
                n.hasTrack = true;
            }
            if (pos.hasSpeed) {
                n.speed = pos.groundSpeed;
                n.hasTrack = true;
            }
            return true;
        }
        return false;
    }

    private static boolean updateFromTak(Node n, Meshtastic.TakPacket t) {
        if (!t.compressed) {
            if (printable(t.callsign)) {
                n.callsign = t.callsign;
            }
            if (printable(t.deviceCallsign) && validUid(t.deviceCallsign)) {
                n.takUid = t.deviceCallsign;
            }
        }
        if (t.team > 0) {
            n.team = Meshtastic.teamName(t.team);
        }
        if (t.role > 0) {
            n.role = Meshtastic.roleName(t.role);
        }
        if (t.battery > 0) {
            n.battery = Math.min(t.battery, 100);
        }
        if (t.hasPli
                && !(t.latI == 0 && t.lonI == 0)
                && org.jtak.util.Geo.isOnGlobe(
                        t.latI / Meshtastic.DEGREE_SCALE,
                        t.lonI / Meshtastic.DEGREE_SCALE)) {
            n.lat = t.latI / Meshtastic.DEGREE_SCALE;
            n.lon = t.lonI / Meshtastic.DEGREE_SCALE;
            n.hasPos = true;
            n.alt = t.altitude;
            n.hasAlt = true;
            n.speed = t.speed;
            n.course = t.course;
            n.hasTrack = true;
            return true;
        }
        return false;
    }

    private static String shortened(String chat) {
        return chat.length() > MAX_TAK_CHAT_CHARS ? chat.substring(0, MAX_TAK_CHAT_CHARS) : chat;
    }

    static String uid(Node n) {
        return n.takUid.isEmpty() ? NODE_UID + Meshtastic.nodeId(n.num) : n.takUid;
    }

    static String callsign(Node n) {
        for (String s : new String[] {n.callsign, n.longName, n.shortName}) {
            if (!s.isEmpty()) {
                return s;
            }
        }
        return Meshtastic.nodeId(n.num);
    }

    static CotEvent nodeEvent(Node n) {
        CotEvent e = CotEvent.create(uid(n), "a-f-G-U-C", NODE_STALE_SECONDS);
        e.how = "m-g";
        e.lat = n.lat;
        e.lon = n.lon;
        if (n.hasAlt) {
            e.hae = n.alt;
        }
        e.detail.add("contact").attr("callsign", callsign(n));
        e.detail.add("__group").attr("name", n.team.isEmpty() ? "Cyan" : n.team).attr("role", n.role.isEmpty() ? "Team Member" : n.role);
        e.detail.add("takv").attr("platform", "Meshtastic").attr("device", "Meshtastic").attr("os", "").attr("version", "");
        if (n.battery > 0) {
            e.detail.add("status").attr("battery", Integer.toString(n.battery));
        }
        if (n.hasTrack) {
            e.detail.add("track").attr("speed", Double.toString(n.speed)).attr("course", Double.toString(n.course));
        }
        e.detail.add("remarks").text = "Meshtastic node " + Meshtastic.nodeId(n.num) + (n.shortName.isEmpty() ? "" : " (" + n.shortName + ")");
        return e;
    }

    private void publish(Run r, CotEvent e, boolean chat) {
        Set<String> groups = new LinkedHashSet<>(r.groups());
        Message m = new Message(e, null, groups);
        m.everyone = groups.isEmpty();
        m.noCache = chat;
        m.feed = FEED;
        tak.publish(m);
    }

    private void handleJson(Run r, byte[] raw) {
        Map<String, Object> j;
        try {
            j = Json.parseObject(new String(raw, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            return;
        }
        long from = Json.num(j, "from", 0) & 0xffffffffL;
        if (from == 0) {
            return;
        }
        Map<String, Object> pl = Json.obj(j, "payload");
        Meshtastic.Data d = new Meshtastic.Data();
        switch (Json.str(j, "type", "")) {
            case "text" -> {
                d.portnum = Meshtastic.PORT_TEXT;
                d.payload = Json.str(pl, "text", "").getBytes(StandardCharsets.UTF_8);
            }
            case "position" -> {
                Meshtastic.Position pos = new Meshtastic.Position();
                pos.latI = (int) Json.num(pl, "latitude_i", 0);
                pos.lonI = (int) Json.num(pl, "longitude_i", 0);
                pos.altitude = (int) Json.num(pl, "altitude", 0);
                pos.groundSpeed = Json.num(pl, "ground_speed", 0);
                pos.groundTrack = Json.num(pl, "ground_track", 0);
                d.portnum = Meshtastic.PORT_POSITION;
                d.payload = pos.marshal();
            }
            case "nodeinfo" -> {
                Meshtastic.User u = new Meshtastic.User();
                u.id = Json.str(pl, "id", "");
                u.longName = Json.str(pl, "longname", "");
                u.shortName = Json.str(pl, "shortname", "");
                u.hwModel = Json.num(pl, "hardware", 0);
                d.portnum = Meshtastic.PORT_NODEINFO;
                d.payload = u.marshal();
            }
            default -> {
                return;
            }
        }
        Meshtastic.Packet p = new Meshtastic.Packet();
        p.from = from;
        p.to = Json.num(j, "to", 0) & 0xffffffffL;
        p.id = Json.num(j, "id", 0) & 0xffffffffL;
        p.decoded = d;
        handle(r, p, "");
    }

    /** Sends one decoded payload to the mesh on the downlink channel, through the local broker and the upstream one. */
    void send(Run r, Meshtastic.Data d) {
        long id = (RANDOM.nextInt() & 0xffffffffL) | 1;
        Meshtastic.Packet p = new Meshtastic.Packet();
        p.from = r.nodeNum;
        p.to = Meshtastic.BROADCAST;
        p.id = id;
        p.hopLimit = 3;
        p.hopStart = 3;
        p.channel = Meshtastic.channelHash(r.down.name(), r.down.key());
        if (r.down.key().length == 0) {
            p.decoded = d;
        } else {
            p.encrypted = Meshtastic.crypt(r.down.key(), id, r.nodeNum, d.marshal());
        }
        String gw = Meshtastic.nodeId(r.nodeNum);
        Meshtastic.Envelope env = new Meshtastic.Envelope();
        env.packet = p;
        env.channelId = r.down.name();
        env.gatewayId = gw;
        String topic = r.root + "/2/e/" + r.down.name() + "/" + gw;
        byte[] payload = env.marshal();
        if (r.broker != null) {
            r.broker.publish(topic, payload);
        }
        MqttClient up = r.up;
        if (up != null) {
            try {
                up.publish(topic, payload);
            } catch (IOException e) {
                r.upError = Failures.reason(e);
            }
        }
        r.out.incrementAndGet();
    }

    /** The start of the text that fits in the given number of UTF-8 bytes, without a broken character at the end. */
    static String fit(String text, int maxBytes) {
        java.nio.CharBuffer in = java.nio.CharBuffer.wrap(text);
        StandardCharsets.UTF_8.newEncoder().encode(in, java.nio.ByteBuffer.allocate(maxBytes), true);
        return text.substring(0, in.position());
    }

    private void announce(Run r) {
        String name = config.get().name;
        Meshtastic.User u = new Meshtastic.User();
        u.id = Meshtastic.nodeId(r.nodeNum);
        u.longName = fit(name, MAX_LONG_NAME_BYTES);
        u.shortName = "TAK";
        Meshtastic.Data d = new Meshtastic.Data();
        d.portnum = Meshtastic.PORT_NODEINFO;
        d.payload = u.marshal();
        send(r, d);
    }

    private void downlink(Run r) throws InterruptedException {
        Instant nextInfo = Instant.now().plusSeconds(FIRST_ANNOUNCE_DELAY_SECONDS);
        while (!r.stop) {
            Message m = r.outbox.poll(LONGEST_WAIT);
            if (Instant.now().isAfter(nextInfo)) {
                announce(r);
                nextInfo = Instant.now().plus(Duration.ofHours(3));
            }
            Meshtastic.Data d = m == null ? null : outgoing(r, m.event);
            if (d != null) {
                send(r, d);
            }
        }
    }

    /** What the mesh is sent for a chat message or a position, or null when there is nothing to send. */
    static Meshtastic.Data outgoing(Run r, CotEvent e) {
        return e.type.equals("b-t-f") ? chatForMesh(e) : positionForMesh(r, e);
    }

    private static Meshtastic.Data chatForMesh(CotEvent e) {
        Xml remarks = e.detail.child("remarks");
        String text = remarks == null ? "" : remarks.text.strip();
        if (text.isEmpty()) {
            return null;
        }
        String sender = e.detail.child("__chat").attr("senderCallsign");
        String from = sender.isEmpty() ? e.callsign() : sender;
        Meshtastic.Data d = new Meshtastic.Data();
        d.portnum = Meshtastic.PORT_TEXT;
        d.payload = fit((from.isEmpty() ? "TAK" : from) + ": " + text, MAX_MESH_TEXT_BYTES).getBytes(StandardCharsets.UTF_8);
        return d;
    }

    private static Meshtastic.Data positionForMesh(Run r, CotEvent e) {
        if (e.lat == 0 && e.lon == 0 || !org.jtak.util.Geo.isOnGlobe(e.lat, e.lon)) {
            return null;
        }
        Instant now = Instant.now();
        long interval = Math.max(MIN_INTERVAL_SECONDS, Json.num(r.cfg, "intervalSec", DEFAULT_INTERVAL_SECONDS));
        Instant last = r.lastSent.get(e.uid);
        if (last != null && last.plusSeconds(interval).isAfter(now)) {
            return null;
        }
        r.lastSent.put(e.uid, now);
        Meshtastic.TakPacket t = new Meshtastic.TakPacket();
        t.callsign = e.callsign();
        t.deviceCallsign = e.uid;
        t.team = Meshtastic.teamNumber(e.groupName());
        t.role = Meshtastic.roleNumber(e.groupRole());
        t.battery = Math.clamp((long) detailNumber(e, "status", "battery"), 0, 100);
        t.hasPli = true;
        t.latI = (int) Math.round(e.lat * Meshtastic.DEGREE_SCALE);
        t.lonI = (int) Math.round(e.lon * Meshtastic.DEGREE_SCALE);
        if (e.hae < CotEvent.UNKNOWN && e.hae > MIN_ALTITUDE_METERS) {
            t.altitude = (int) e.hae;
        }
        t.speed = (long) Math.max(0, detailNumber(e, "track", "speed"));
        double course = detailNumber(e, "track", "course");
        t.course = course > 0 && course < 360 ? (long) course : 0;
        Meshtastic.Data d = new Meshtastic.Data();
        d.portnum = Meshtastic.PORT_ATAK;
        d.payload = t.marshal();
        return d;
    }

    // The number in a detail's attribute, or 0 when it is missing or no number.
    private static double detailNumber(CotEvent e, String detail, String attribute) {
        Xml found = e.detail.child(detail);
        return found == null ? 0 : num(found.attr(attribute));
    }

    static double num(String s) {
        try {
            double d = Double.parseDouble(s.strip());
            return Double.isFinite(d) ? d : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public Map<String, Object> status() {
        Run r = run;
        if (r == null) {
            return Json.map("enabled", Json.bool(cfg(), "enabled", false), "nodes", List.of());
        }
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (Node n : r.nodes.values()) {
            nodes.add(Json.map("id", Meshtastic.nodeId(n.num), "name", n.longName, "short", n.shortName, "callsign", n.callsign,
                    "lat", n.lat, "lon", n.lon, "battery", n.battery, "lastSeen", n.lastSeen.toString()));
        }
        nodes.sort(Comparator.comparing((Map<String, Object> n) -> Json.str(n, "lastSeen", "")).reversed()
                .thenComparing(n -> Json.str(n, "id", "")));
        return Json.map("enabled", true, "gatewayId", Meshtastic.nodeId(r.nodeNum), "brokerPort", r.brokerPort,
                "brokerClients", r.broker == null ? 0 : r.broker.clients(), "brokerError", r.brokerError,
                "upstream", r.opt("upstream").replaceFirst("^(\\w+://)?+.*@", "$1"), "upstreamState", r.upState, "upstreamError", r.upError,
                "packetsIn", r.in.get(), "packetsOut", r.out.get(), "undecryptable", r.bad.get(), "nodes", nodes);
    }
}
