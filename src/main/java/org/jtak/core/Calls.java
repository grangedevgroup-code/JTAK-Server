package org.jtak.core;

import org.jtak.Config;
import org.jtak.auth.Identity;
import org.jtak.net.Turn;
import org.jtak.util.Digests;
import org.jtak.util.Failures;
import org.jtak.util.Json;
import org.jtak.util.Outbox;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** Voice and video calls between dashboard users: WebRTC signaling rooms plus a STUN and TURN relay. */
public final class Calls implements AutoCloseable {
    // The standard STUN and TURN port, and the UDP ports relayed media uses unless settings say otherwise.
    public static final int DEFAULT_TURN_PORT = 3478;
    private static final int[] DEFAULT_RELAY_PORTS = {
        org.jtak.net.Turn.DEFAULT_RELAY_PORT_MIN, org.jtak.net.Turn.DEFAULT_RELAY_PORT_MAX
    };
    private static final java.time.Duration RELAY_CREDENTIAL_LIFE = java.time.Duration.ofHours(12);
    private static final int MAX_SIGNAL_BYTES = 60000;
    private static final Logger LOG = Logger.getLogger(Calls.class.getName());
    private static final SecureRandom RANDOM = new SecureRandom();
    static final int MAX_ROOM = 8;
    // How many calls nobody has joined yet one user may have at a time.
    static final int MAX_UNANSWERED = 10;
    // Room for the connection offers and addresses that everyone in a full call sends at the same moment.
    static final int MAX_WAITING = 256;
    private static final Duration LONGEST_QUIET = Duration.ofSeconds(1);
    private static final Pattern ROOM_ID = Pattern.compile("[A-Za-z0-9_-]{4,64}");

    /** One open signaling socket, with the messages waiting to go out on it. */
    public static final class Conn {
        public final String id;
        final String user;
        final boolean admin;
        final Set<String> groups;
        final Outbox<Outbox.Sized<String>> out = new Outbox<>(MAX_WAITING);
        String room = "";
        private volatile boolean isBehind;

        Conn(String id, String user, boolean admin, Set<String> groups) {
            this.id = id;
            this.user = user;
            this.admin = admin;
            this.groups = groups;
        }

        /** Whether this socket missed a message, after which only a new one shows its calls right. */
        public boolean isBehind() {
            return isBehind;
        }

        /** The next message for this socket, or null when there is none for a while. */
        public String next() throws InterruptedException {
            Outbox.Sized<String> next = out.poll(LONGEST_QUIET);
            return next == null ? null : next.value;
        }
    }

    private static final Duration UNANSWERED_LIFE = Duration.ofMinutes(5);

    static final class Room {
        final String caller;
        final Set<Conn> members = new LinkedHashSet<>();
        final Set<String> invited = new HashSet<>();
        // Who declined before anyone was in the call to be told.
        final Set<String> declined = new LinkedHashSet<>();
        final Instant created;

        Room(String caller, Instant created) {
            this.caller = caller;
            this.created = created;
            invited.add(caller);
        }
    }

    // Tests set this ahead to see what happens when time has passed.
    InstantSource clock = InstantSource.system();
    private final Supplier<Config> config;
    private final Supplier<String> publicHost;
    private final byte[] secret = new byte[32];
    // How often each account was signed out since the server started.
    private final Map<String, Integer> signOuts = new ConcurrentHashMap<>();
    private final Set<Conn> conns = new LinkedHashSet<>();
    private final Map<String, Room> rooms = new HashMap<>();
    private Turn turn;
    private String turnKey = "";

    public Calls(Supplier<Config> config, Supplier<String> publicHost) {
        this.config = config;
        this.publicHost = publicHost;
        RANDOM.nextBytes(secret);
    }

    private Map<String, Object> cfg() {
        return config.get().calls;
    }

    public boolean enabled() {
        return !Json.bool(cfg(), "disabled", false);
    }

    /** The relay's UDP port, where a negative value turns the relay off and an unset value means 3478. */
    int turnPort() {
        return turnPort(cfg());
    }

    /** The relay's UDP port from the call settings, or 0 when the relay is off. */
    public static int turnPort(Map<String, Object> settings) {
        long p = Json.num(settings, "turnPort", 0);
        if (p < 0) {
            return 0;
        }
        if (p == 0) {
            return DEFAULT_TURN_PORT;
        }
        return (int) Math.min(p, org.jtak.net.Ports.MAX_PORT);
    }

    /** The relayed port range from a "low-high" setting, or 49160 to 49200 when it is unset or invalid. */
    public static int[] relayRange(String s) {
        String[] parts = (s == null ? "" : s).trim().split("-", 2);
        try {
            int a = Integer.parseInt(parts[0].trim());
            int b = Integer.parseInt(parts[1].trim());
            if (a >= 1024 && b <= org.jtak.net.Ports.MAX_PORT && b >= a) {
                return new int[] {a, b};
            }
        } catch (RuntimeException e) {
            // A range that does not parse falls back to the default relay ports.
            return DEFAULT_RELAY_PORTS.clone();
        }
        return DEFAULT_RELAY_PORTS.clone();
    }

    /** Starts, restarts or stops the relay to match the settings. */
    public synchronized void apply() {
        Config c = config.get();
        String relayAddress = Json.str(cfg(), "relayAddress", "").trim();
        int[] range = relayRange(Json.str(cfg(), "relayPorts", ""));
        String key =
                enabled()
                        + "|"
                        + turnPort()
                        + "|"
                        + range[0]
                        + "-"
                        + range[1]
                        + "|"
                        + relayAddress
                        + "|"
                        + c.bind
                        + "|"
                        + c.address;
        if (key.equals(turnKey)) {
            return;
        }
        stopTurn();
        turnKey = key;
        if (!enabled() || turnPort() == 0) {
            return;
        }
        InetAddress relayIp = null;
        for (String h : new String[] {relayAddress, c.address, publicHost.get()}) {
            if (h.isBlank()) {
                continue;
            }
            try {
                relayIp = InetAddress.getByName(h.trim());
                break;
            } catch (IOException e) {
                LOG.fine("could not resolve relay address " + h);
            }
        }
        try {
            turn =
                    Turn.listen(
                            c.bind,
                            turnPort(),
                            new Turn.Settings(
                                    "jtak", this::secretOf, relayIp, range[0], range[1], Turn.DEFAULT_MAX_PER_USER, null));
            LOG.info("call relay (STUN/TURN) listening on UDP " + turnPort() + ", relay " + relayIp + " ports " + range[0] + "-" + range[1]);
        } catch (IOException e) {
            LOG.warning("call relay not started: " + Failures.reason(e));
        }
    }

    // The key behind the relay passwords of an account, which changes when the account is signed out.
    private byte[] secretOf(String user) {
        String signOut = Integer.toString(signOuts.getOrDefault(user.toLowerCase(Locale.ROOT), 0));
        return Digests.hmacSha256(secret, signOut.getBytes(StandardCharsets.UTF_8));
    }

    /** Makes the relay passwords an account was given useless and ends its relays. */
    public void signOut(String user) {
        signOuts.merge(user.toLowerCase(Locale.ROOT), 1, Integer::sum);
        Turn relay;
        synchronized (this) {
            relay = turn;
        }
        if (relay != null) {
            relay.dropUser(user);
        }
    }

    private void stopTurn() {
        if (turn != null) {
            turn.close();
            turn = null;
        }
    }

    @Override
    public synchronized void close() {
        stopTurn();
        turnKey = "";
    }

    /** How many relays are in use. */
    synchronized int relays() {
        return turn == null ? 0 : turn.allocations();
    }

    synchronized boolean relayRunning() {
        return turn != null;
    }

    /** The host part of a Host header, without a port or IPv6 brackets. */
    public static String hostOnly(String hostHeader) {
        String h = hostHeader == null ? "" : hostHeader.trim();
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            return end > 0 ? h.substring(1, end) : h;
        }
        int colon = h.indexOf(':');
        return colon >= 0 && colon == h.lastIndexOf(':') ? h.substring(0, colon) : h;
    }

    /** The ICE servers a browser should use, naming the host it reached the dashboard on. */
    public List<Map<String, Object>> iceServers(String requestHost, String user) {
        int port;
        synchronized (this) {
            if (turn == null) {
                return List.of();
            }
            port = turn.port();
        }
        List<String> hosts = new ArrayList<>();
        for (String h : new String[] {hostOnly(requestHost), Json.str(cfg(), "relayAddress", ""), config.get().address}) {
            h = h.trim();
            if (h.isEmpty() || h.equalsIgnoreCase("localhost") || h.startsWith("127.") || h.equals("::1") || hosts.contains(h)) {
                continue;
            }
            hosts.add(h);
        }
        if (hosts.isEmpty()) {
            return List.of();
        }
        List<String> stun = new ArrayList<>();
        List<String> relay = new ArrayList<>();
        for (String h : hosts) {
            String hh = org.jtak.util.Hosts.forUrl(h);
            stun.add("stun:" + hh + ":" + port);
            relay.add("turn:" + hh + ":" + port + "?transport=udp");
        }
        String[] cred = Turn.credentials(secretOf(user), user, RELAY_CREDENTIAL_LIFE);
        return List.of(Json.map("urls", stun), Json.map("urls", relay, "username", cred[0], "credential", cred[1]));
    }

    /** What the dashboard shows about calls. */
    public Map<String, Object> info(String requestHost, String user) {
        return Json.map("enabled", enabled(), "ice", iceServers(requestHost, user), "relay", relayRunning(), "turnPort", turnPort());
    }

    static boolean canCall(Conn a, Conn b) {
        if (a.admin || b.admin || a.user.equals(b.user)) {
            return true;
        }
        for (String g : a.groups) {
            if (b.groups.contains(g)) {
                return true;
            }
        }
        return false;
    }

    private static void send(Conn c, Object v) {
        String text = Json.write(v);
        if (!c.isBehind && !c.out.offer(new Outbox.Sized<>(text, (long) Character.BYTES * text.length()))) {
            c.isBehind = true;
            c.out.close();
            LOG.info("the call connection of " + c.user + " does not keep up, so it is closed to start over");
        }
    }

    /** Adds a signed-in user's socket and greets it with its id and ICE servers. */
    public Conn join(Identity id, String requestHost) {
        byte[] b = new byte[9];
        RANDOM.nextBytes(b);
        Conn c = new Conn(java.util.HexFormat.of().formatHex(b), id.name(), id.admin(), id.allGroups());
        List<Map<String, Object>> ice = iceServers(requestHost, c.user);
        synchronized (this) {
            conns.add(c);
            send(c, Json.map("t", "hello", "id", c.id, "user", c.user, "ice", ice));
            presence();
        }
        return c;
    }

    /** Removes a socket, leaving its room. */
    public synchronized void leave(Conn c) {
        leaveRoom(c);
        conns.remove(c);
        c.out.close();
        presence();
    }

    private void presence() {
        for (Conn c : conns) {
            Set<String> users = new TreeSet<>();
            for (Conn o : conns) {
                if (o != c && !o.user.equals(c.user) && canCall(c, o)) {
                    users.add(o.user);
                }
            }
            send(c, Json.map("t", "presence", "users", new ArrayList<>(users)));
        }
    }

    private void leaveRoom(Conn c) {
        Room room = rooms.get(c.room);
        if (room == null) {
            c.room = "";
            return;
        }
        room.members.remove(c);
        for (Conn o : room.members) {
            send(o, Json.map("t", "left", "room", c.room, "peer", c.id, "user", c.user));
        }
        if (room.members.isEmpty()) {
            end(c.room, room);
        }
        c.room = "";
    }

    // Tells pages that a call which may still ring there is over or was answered.
    private static void stopRinging(String room, List<Conn> pages) {
        pages.forEach(o -> send(o, Json.map("t", "ring-end", "room", room)));
    }

    /** Handles one signaling message from a socket. */
    public synchronized void message(Conn c, String raw) {
        Map<String, Object> m;
        try {
            m = Json.parseObject(raw);
        } catch (RuntimeException e) {
            return;
        }
        String roomId = Json.str(m, "room", "");
        switch (Json.str(m, "t", "")) {
            case "ring" -> ring(c, roomId, m);
            case "join" -> joinRoom(c, roomId);
            case "signal" -> signal(c, m, raw.length());
            case "decline" -> decline(c, roomId);
            case "leave" -> leaveRoom(c);
            default -> {
            }
        }
    }

    private void decline(Conn c, String roomId) {
        Room room = rooms.get(roomId);
        if (room == null || !room.invited.contains(c.user)) {
            return;
        }
        for (Conn o : room.members) {
            sendDeclined(o, roomId, c.user);
        }
        if (!room.members.isEmpty()) {
            return;
        }
        // A caller without a microphone gives up before joining the call.
        if (room.caller.equals(c.user)) {
            end(roomId, room);
        } else {
            room.declined.add(c.user);
        }
    }

    private void sendDeclined(Conn to, String roomId, String user) {
        send(to, Json.map("t", "declined", "room", roomId, "user", user));
    }

    private void end(String roomId, Room room) {
        rooms.remove(roomId);
        stopRinging(roomId, conns.stream().filter(o -> room.invited.contains(o.user)).toList());
    }

    private void ring(Conn c, String roomId, Map<String, Object> m) {
        if (!ROOM_ID.matcher(roomId).matches()) {
            return;
        }
        Instant now = clock.instant();
        Instant oldest = now.minus(UNANSWERED_LIFE);
        rooms.values().removeIf(r -> r.members.isEmpty() && r.created.isBefore(oldest));
        Room room = rooms.get(roomId);
        if (room == null) {
            long unanswered = rooms.values().stream().filter(r -> r.members.isEmpty() && r.caller.equals(c.user)).count();
            if (unanswered >= MAX_UNANSWERED) {
                send(c, Json.map("t", "error", "room", roomId, "error", "You started too many calls that nobody joined. Wait a few minutes."));
                return;
            }
            room = new Room(c.user, now);
            rooms.put(roomId, room);
        } else if (!room.invited.contains(c.user)) {
            return;
        }
        boolean video = Json.bool(m, "video", false);
        for (String u : m.get("to") instanceof List<?> ? Json.strings(m, "to") : List.<String>of()) {
            for (Conn o : conns) {
                if (o.user.equals(u) && canCall(c, o)) {
                    room.invited.add(u);
                    send(o, Json.map("t", "ring", "room", roomId, "from", c.user, "video", video));
                }
            }
        }
    }

    private void joinRoom(Conn c, String roomId) {
        Room room = rooms.get(roomId);
        if (room == null || !room.invited.contains(c.user)) {
            send(c, Json.map("t", "error", "room", roomId, "error", "The call has ended or you were not invited."));
            return;
        }
        if (room.members.contains(c)) {
            return;
        }
        if (room.members.size() >= MAX_ROOM) {
            send(c, Json.map("t", "error", "room", roomId, "error", "The call is full."));
            return;
        }
        if (!c.room.isEmpty()) {
            leaveRoom(c);
        }
        List<Map<String, Object>> peers = new ArrayList<>();
        for (Conn o : room.members) {
            peers.add(Json.map("id", o.id, "user", o.user));
            send(o, Json.map("t", "joined", "room", roomId, "peer", c.id, "user", c.user));
        }
        room.members.add(c);
        c.room = roomId;
        stopRinging(roomId, conns.stream().filter(o -> o != c && o.user.equals(c.user)).toList());
        send(c, Json.map("t", "peers", "room", roomId, "peers", peers));
        room.declined.forEach(user -> sendDeclined(c, roomId, user));
        room.declined.clear();
    }

    private void signal(Conn c, Map<String, Object> m, int size) {
        Room room = rooms.get(c.room);
        if (room == null || size > MAX_SIGNAL_BYTES || !(m.get("data") instanceof Map<?, ?>)) {
            return;
        }
        String to = Json.str(m, "to", "");
        for (Conn o : room.members) {
            if (o.id.equals(to)) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("t", "signal");
                out.put("from", c.id);
                out.put("user", c.user);
                out.put("data", m.get("data"));
                send(o, out);
            }
        }
    }

    /** How many sockets and calls are open, for status pages. */
    public synchronized Map<String, Object> status() {
        return Json.map("online", conns.size(), "calls", rooms.size());
    }
}
