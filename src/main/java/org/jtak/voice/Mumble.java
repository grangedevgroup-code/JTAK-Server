package org.jtak.voice;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.jtak.voice.MumbleProtocol.*;

/** A Mumble voice server whose channels are TAK groups and whose accounts are the TAK server's. */
public final class Mumble implements AutoCloseable {
    private static final int TLS_HANDSHAKE_TIMEOUT_MS = 15_000;
    private static final int IDLE_READ_TIMEOUT_MS = 45_000;

    static final Logger LOG = Logger.getLogger(Mumble.class.getName());

    public static final int DEFAULT_MAX_USERS = 200;
    private static final int WRITE_WAIT_SECONDS = 30;
    private static final int MAX_NAME_CHARS = 128;
    // Clients pick voice targets 1 to 30, and target 31 sends their voice back to them as a test.
    private static final int LAST_VOICE_TARGET = 30;

    /** A channel, where a non-empty group limits who may enter. */
    public record Channel(String name, String description, String group, int position) {
    }

    record Chan(int id, int parent, String name, String description, String group, int position) {
    }

    /** Who signed in, as the server's accounts see them. */
    public record Identity(String name, Set<String> groups, boolean admin) {
    }

    /** Checks a sign-in and returns the identity, or null to refuse it. */
    public interface Auth {
        Identity check(String user, String password, String remote);
    }

    /** A connected user, as the dashboard shows it. */
    public record UserInfo(
            int session,
            String name,
            String channel,
            String remote,
            boolean muted,
            boolean deafened,
            Instant since) {
        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("session", session);
            m.put("name", name);
            m.put("channel", channel);
            m.put("remote", remote);
            m.put("muted", muted);
            m.put("deafened", deafened);
            m.put("since", since.toString());
            return m;
        }
    }

    record Target(List<Integer> sessions, List<Integer> channels, boolean children) {
    }

    /** One signed-in or signing-in client. */
    final class User {
        final Socket sock;
        final String remote;
        final InetAddress remoteIp;
        final BlockingQueue<byte[]> out = new ArrayBlockingQueue<>(1024);
        final AtomicBoolean closed = new AtomicBoolean();
        final Instant since = Instant.now();
        final AtomicLong lastSeen = new AtomicLong(System.currentTimeMillis());
        volatile SocketAddress udpAddr;
        volatile OcbCrypt crypt;
        int session;
        String name = "";
        Set<String> groups = Set.of();
        boolean admin;
        int channel;
        boolean selfMute;
        boolean selfDeaf;
        boolean mute;
        boolean deaf;
        String comment = "";
        boolean opus;
        final Set<Integer> listening = new HashSet<>();
        final Map<Integer, Target> targets = new HashMap<>();

        User(Socket sock) {
            this.sock = sock;
            this.remote = org.jtak.util.Hosts.remoteOf(sock);
            this.remoteIp = sock.getInetAddress();
        }

        void send(int type, byte[] payload) {
            if (closed.get()) {
                return;
            }
            if (!out.offer(frame(type, payload)) && type != UDP_TUNNEL) {
                close();
            }
        }

        void sendNow(int type, byte[] payload) {
            try {
                synchronized (this) {
                    OutputStream o = sock.getOutputStream();
                    o.write(frame(type, payload));
                    o.flush();
                }
            } catch (IOException e) {
                LOG.finest("voice write failed: " + e.getMessage());
            }
        }

        void close() {
            if (closed.compareAndSet(false, true)) {
                out.offer(new byte[0]);
                try {
                    sock.close();
                } catch (IOException e) {
                    LOG.finest("voice close: " + e.getMessage());
                }
            }
        }

        byte[] state(boolean full) {
            Pb.Buf b =
                    new Pb.Buf()
                            .uint(UserState.SESSION, session)
                            .str(UserState.NAME, name)
                            .uint(UserState.CHANNEL, channel);
            if (full || selfMute) {
                b.bool(UserState.SELF_MUTE, selfMute);
            }
            if (full || selfDeaf) {
                b.bool(UserState.SELF_DEAF, selfDeaf);
            }
            if (mute) {
                b.bool(UserState.MUTE, true);
            }
            if (deaf) {
                b.bool(UserState.DEAF, true);
            }
            if (!comment.isEmpty()) {
                b.str(UserState.COMMENT, comment);
            }
            for (int id : listening) {
                b.uint(UserState.LISTEN_ADD, id);
            }
            return b.toBytes();
        }

        void sendVoice(byte[] pkt) {
            SocketAddress a = udpAddr;
            DatagramSocket u = udp;
            if (a != null && u != null && crypt != null) {
                byte[] c = crypt.encrypt(pkt);
                try {
                    u.send(new DatagramPacket(c, c.length, a));
                    return;
                } catch (IOException e) {
                    LOG.finest("voice UDP send failed: " + e.getMessage());
                }
            }
            send(UDP_TUNNEL, pkt);
        }
    }

    private final String name;
    private final Auth auth;
    private final MumbleVoice voice;
    final int maxUsers;
    private final String welcome;
    final Map<Integer, Chan> channels = new HashMap<>();
    final Map<Integer, User> users = new HashMap<>();
    private int nextChannel = 1;
    private int nextSession = 1;
    private final List<ServerSocket> listeners = new ArrayList<>();
    volatile DatagramSocket udp;
    private volatile boolean closed;
    public final AtomicLong voicePackets = new AtomicLong();

    // Caps connections and closes those that do not sign in within the handshake allowance.
    public volatile org.jtak.net.ConnectionGuard guard = org.jtak.net.ConnectionGuard.uncapped();

    public Mumble(String name, Auth auth, int maxUsers, String welcome) {
        this.name = name;
        this.auth = auth;
        this.voice = new MumbleVoice(this);
        this.maxUsers = maxUsers > 0 ? maxUsers : DEFAULT_MAX_USERS;
        this.welcome = welcome == null || welcome.isBlank() ? "Welcome to " + name + " voice." : welcome;
        channels.put(0, new Chan(0, 0, name, "", "", 0));
    }

    static byte[] frame(int type, byte[] payload) {
        byte[] out = new byte[6 + payload.length];
        out[0] = (byte) (type >>> 8);
        out[1] = (byte) type;
        int n = payload.length;
        out[2] = (byte) (n >>> 24);
        out[3] = (byte) (n >>> 16);
        out[4] = (byte) (n >>> 8);
        out[5] = (byte) n;
        System.arraycopy(payload, 0, out, 6, n);
        return out;
    }

    /** Replaces the channel list, keeping the ids of channels whose names did not change. */
    public void setChannels(List<Channel> list) {
        List<Chan> changed = new ArrayList<>();
        List<Integer> removed = new ArrayList<>();
        List<User> moved = new ArrayList<>();
        List<User> all;
        synchronized (this) {
            Map<String, Chan> byName = new HashMap<>();
            for (Chan c : channels.values()) {
                if (c.id != 0) {
                    byName.put(c.name, c);
                }
            }
            Set<Integer> keep = new HashSet<>(Set.of(0));
            for (Channel c : list) {
                Chan old = byName.get(c.name());
                if (old != null) {
                    Chan now = new Chan(old.id, 0, c.name(), c.description(), c.group(), c.position());
                    channels.put(old.id, now);
                    keep.add(old.id);
                    if (!now.equals(old)) {
                        changed.add(now);
                    }
                    continue;
                }
                Chan nc = new Chan(nextChannel++, 0, c.name(), c.description(), c.group(), c.position());
                channels.put(nc.id, nc);
                keep.add(nc.id);
                changed.add(nc);
            }
            for (Integer id : new ArrayList<>(channels.keySet())) {
                if (!keep.contains(id)) {
                    removed.add(id);
                    channels.remove(id);
                }
            }
            for (User u : users.values()) {
                if (!keep.contains(u.channel)) {
                    u.channel = 0;
                    moved.add(u);
                }
                u.listening.retainAll(keep);
            }
            all = new ArrayList<>(users.values());
            for (Chan c : changed) {
                for (User u : all) {
                    u.send(CHANNEL_STATE, channelState(c, u));
                }
            }
        }
        for (User u : moved) {
            broadcast(USER_STATE, new Pb.Buf().uint(UserState.SESSION, u.session).uint(UserState.CHANNEL, 0).toBytes());
        }
        for (int id : removed) {
            broadcast(CHANNEL_REMOVE, new Pb.Buf().uint(ChannelRemove.CHANNEL, id).toBytes());
        }
    }

    /** The connected users, sorted by name. */
    public synchronized List<UserInfo> users() {
        List<UserInfo> out = new ArrayList<>();
        for (User u : users.values()) {
            Chan c = channels.get(u.channel);
            out.add(
                    new UserInfo(
                            u.session,
                            u.name,
                            c == null ? "" : c.name,
                            u.remote,
                            u.mute || u.selfMute,
                            u.deaf || u.selfDeaf,
                            u.since));
        }
        out.sort(Comparator.comparing(UserInfo::name));
        return out;
    }

    /** Disconnects a user by session number, returning false when there is no such user. */
    public boolean kick(int session, String reason) {
        User u;
        synchronized (this) {
            u = users.get(session);
        }
        if (u == null) {
            return false;
        }
        u.sendNow(USER_REMOVE, new Pb.Buf().uint(UserRemove.SESSION, session).str(UserRemove.REASON, reason).toBytes());
        u.close();
        return true;
    }

    /** Disconnects a user whose account is gone or whose groups or rights changed since they signed in. */
    public void recheck(String name, Identity current) {
        List<User> changed;
        synchronized (this) {
            changed = users.values().stream().filter(u -> u.name.equalsIgnoreCase(name))
                    .filter(u -> current == null || u.admin != current.admin() || !u.groups.equals(current.groups())).toList();
        }
        for (User u : changed) {
            kick(u.session, "your account changed; connect again");
        }
    }

    /** Accepts TLS connections on the listener until it closes. */
    public void serve(ServerSocket ln) {
        synchronized (this) {
            if (closed) {
                closeQuietly(ln);
                return;
            }
            listeners.add(ln);
        }
        Thread.ofVirtual().name("voice-accept").start(() -> guard.accept(ln, "voice port " + ln.getLocalPort(),
                Thread.ofVirtual().name("voice-conn"), s -> {
                    try {
                        serveConn(s);
                    } catch (RuntimeException e) {
                        LOG.log(Level.WARNING, "voice connection from " + org.jtak.util.Hosts.remoteOf(s) + " failed", e);
                    } finally {
                        closeQuietly(s);
                    }
                }));
    }

    private static void closeQuietly(AutoCloseable c) {
        try {
            c.close();
        } catch (Exception e) {
            LOG.finest("close: " + e.getMessage());
        }
    }

    @Override
    public void close() {
        List<User> all;
        synchronized (this) {
            closed = true;
            for (ServerSocket l : listeners) {
                closeQuietly(() -> guard.stop(l));
            }
            all = new ArrayList<>(users.values());
            if (udp != null) {
                udp.close();
            }
        }
        for (User u : all) {
            u.close();
        }
    }

    private void broadcast(int type, byte[] payload) {
        List<User> all;
        synchronized (this) {
            all = new ArrayList<>(users.values());
        }
        for (User u : all) {
            u.send(type, payload);
        }
    }

    boolean canEnter(User u, Chan c) {
        return c.group.isEmpty() || u.admin || u.groups.contains(c.group);
    }

    long perms(User u, Chan c) {
        if (!canEnter(u, c)) {
            return P_TRAVERSE;
        }
        return u.admin ? ADMIN_PERMS : USER_PERMS;
    }

    byte[] channelState(Chan c, User u) {
        Pb.Buf b = new Pb.Buf().uint(ChannelState.CHANNEL, c.id);
        if (c.id != 0) {
            b.uint(ChannelState.PARENT, c.parent);
        }
        b.str(ChannelState.NAME, c.name);
        if (!c.description.isEmpty()) {
            b.str(ChannelState.DESCRIPTION, c.description);
        }
        b.uint(ChannelState.POSITION, c.position);
        if (!c.group.isEmpty()) {
            b.bool(ChannelState.ENTER_RESTRICTED, true).bool(ChannelState.CAN_ENTER, canEnter(u, c));
        }
        return b.toBytes();
    }

    private void serveConn(Socket sock) {
        org.jtak.core.Audit.context("", sock.getInetAddress().getHostAddress());
        try {
            if (sock instanceof SSLSocket tls) {
                tls.setSoTimeout(TLS_HANDSHAKE_TIMEOUT_MS);
                tls.startHandshake();
            }
            sock.setSoTimeout(IDLE_READ_TIMEOUT_MS);
            sock.setTcpNoDelay(true);
        } catch (IOException e) {
            // The client disconnected before the session started.
            return;
        }
        User u = new User(sock);
        Thread writer = Thread.ofVirtual().name("voice-write").start(() -> writer(u));
        try {
            u.send(
                    VERSION,
                    new Pb.Buf()
                            .uint(Version.V1, SERVER_VERSION)
                            .uint(Version.V2, SERVER_VERSION_V2)
                            .str(Version.RELEASE, "JTAK Server")
                            .str(Version.OS, "JTAK Server")
                            .str(Version.OS_VERSION, "")
                            .toBytes());
            DataInputStream in = new DataInputStream(new BufferedInputStream(sock.getInputStream(), 64 << 10));
            boolean authed = false;
            while (!u.closed.get()) {
                int type = in.readUnsignedShort();
                int n = in.readInt();
                if (n < 0 || n > MAX_MESSAGE_BYTES) {
                    return;
                }
                byte[] payload = new byte[n];
                in.readFully(payload);
                u.lastSeen.set(System.currentTimeMillis());
                if (!authed) {
                    if (type == VERSION) {
                        continue;
                    }
                    if (type == PING) {
                        u.send(PING, pingReply(payload));
                        continue;
                    }
                    if (type == AUTHENTICATE && authenticate(u, payload)) {
                        authed = true;
                        guard.ready(sock);
                        continue;
                    }
                    return;
                }
                handle(u, type, payload);
            }
        } catch (IOException e) {
            LOG.finest("voice connection ended: " + e.getMessage());
        } finally {
            remove(u);
            writer.interrupt();
        }
    }

    private void writer(User u) {
        try (OutputStream o = new BufferedOutputStream(u.sock.getOutputStream(), 64 << 10)) {
            while (!u.closed.get()) {
                byte[] b = u.out.poll(WRITE_WAIT_SECONDS, TimeUnit.SECONDS);
                if (b == null || b.length == 0) {
                    continue;
                }
                synchronized (u) {
                    o.write(b);
                    if (u.out.isEmpty()) {
                        o.flush();
                    }
                }
            }
        } catch (IOException e) {
            u.close();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static byte[] pingReply(byte[] payload) {
        Pb.Msg m = Pb.parse(payload);
        return new Pb.Buf().uint(Ping.TIMESTAMP, m == null ? 0 : m.uint(Ping.TIMESTAMP)).toBytes();
    }

    static boolean validName(String n) {
        if (n.isEmpty() || n.length() > MAX_NAME_CHARS) {
            return false;
        }
        return n.codePoints().noneMatch(c -> c < 0x20 || c == 0x7f);
    }

    private boolean authenticate(User u, byte[] payload) {
        Pb.Msg m = Pb.parse(payload);
        if (m == null) {
            return false;
        }
        String user = m.str(Authenticate.USERNAME).strip();
        if (!validName(user)) {
            refuse(u, RejectType.INVALID_USERNAME, "invalid user name");
            return false;
        }
        u.opus = m.bool(Authenticate.OPUS);
        Identity id = auth.check(user, m.str(Authenticate.PASSWORD), u.remote);
        if (id == null) {
            refuse(u, RejectType.WRONG_PASSWORD, "wrong user name or password; use your TAK server account");
            LOG.warning("voice sign-in failed for " + user + " from " + u.remote);
            return false;
        }
        u.name = id.name();
        u.groups = id.groups();
        u.admin = id.admin();
        User old = null;
        List<Chan> chans;
        List<User> others;
        synchronized (this) {
            if (closed) {
                return false;
            }
            for (User o : users.values()) {
                if (o.name.equalsIgnoreCase(u.name)) {
                    old = o;
                }
            }
            if (old == null && users.size() >= maxUsers) {
                refuse(u, RejectType.SERVER_FULL, "the voice server is full");
                return false;
            }
            u.session = nextSession++;
            u.crypt = new OcbCrypt();
            users.put(u.session, u);
            chans = new ArrayList<>(channels.values());
            others = new ArrayList<>(users.values());
        }
        if (old != null) {
            old.sendNow(
                    USER_REMOVE,
                    new Pb.Buf()
                            .uint(UserRemove.SESSION, old.session)
                            .str(UserRemove.REASON, "signed in from another device")
                            .toBytes());
            old.close();
        }
        welcome(u, chans, others);
        LOG.info("voice user " + u.name + " connected from " + u.remote);
        return true;
    }

    private static void refuse(User u, int type, String reason) {
        u.sendNow(REJECT, new Pb.Buf().uint(Reject.TYPE, type).str(Reject.REASON, reason).toBytes());
    }

    /** Sends a new user the keys, channels and people, and tells the others about them. */
    private void welcome(User u, List<Chan> chans, List<User> others) {
        chans.sort(Comparator.comparingInt(Chan::id));
        OcbCrypt c = u.crypt;
        u.send(
                CRYPT_SETUP,
                new Pb.Buf()
                        .bytes(CryptSetup.KEY, c.key)
                        .bytes(CryptSetup.CLIENT_NONCE, c.decryptIv)
                        .bytes(CryptSetup.SERVER_NONCE, c.encryptIv)
                        .toBytes());
        u.send(
                CODEC_VERSION,
                new Pb.Buf()
                        .uint(CodecVersion.ALPHA, CELT_ALPHA_BITSTREAM)
                        .uint(CodecVersion.BETA, 0)
                        .bool(CodecVersion.PREFER_ALPHA, true)
                        .bool(CodecVersion.OPUS, true)
                        .toBytes());
        synchronized (this) {
            for (Chan ch : chans) {
                u.send(CHANNEL_STATE, channelState(ch, u));
            }
            for (User o : others) {
                if (o != u) {
                    u.send(USER_STATE, o.state(true));
                }
            }
            byte[] mine = u.state(true);
            for (User o : others) {
                o.send(USER_STATE, mine);
            }
            u.send(
                    SERVER_SYNC,
                    new Pb.Buf()
                            .uint(ServerSync.SESSION, u.session)
                            .uint(ServerSync.MAX_BANDWIDTH, MAX_BANDWIDTH_BPS)
                            .str(ServerSync.WELCOME, welcome)
                            .uint(ServerSync.PERMISSIONS, perms(u, channels.get(0)))
                            .toBytes());
        }
        u.send(
                SERVER_CONFIG,
                new Pb.Buf()
                        .uint(ServerConfig.MAX_BANDWIDTH, MAX_BANDWIDTH_BPS)
                        .str(ServerConfig.WELCOME, welcome)
                        .bool(ServerConfig.ALLOW_HTML, true)
                        .uint(ServerConfig.MESSAGE_LENGTH, MAX_TEXT_CHARS)
                        .uint(ServerConfig.IMAGE_MESSAGE_LENGTH, MAX_IMAGE_TEXT_CHARS)
                        .uint(ServerConfig.MAX_USERS, maxUsers)
                        .bool(ServerConfig.RECORDING_ALLOWED, false)
                        .toBytes());
    }

    private void remove(User u) {
        u.close();
        boolean was;
        synchronized (this) {
            was = u.session != 0 && users.get(u.session) == u;
            if (was) {
                users.remove(u.session);
            }
        }
        if (was) {
            broadcast(USER_REMOVE, new Pb.Buf().uint(UserRemove.SESSION, u.session).toBytes());
            LOG.info("voice user " + u.name + " disconnected");
        }
    }

    private void denied(User u, Pb.Buf b) {
        u.send(PERMISSION_DENIED, b.toBytes());
    }

    private void handle(User u, int type, byte[] payload) {
        Pb.Msg m = Pb.parse(payload);
        switch (type) {
            case PING -> answerPing(u, m);
            case UDP_TUNNEL -> {
                // Voice inside the TCP connection means the client's UDP path stopped working.
                u.udpAddr = null;
                voice.voice(u, payload);
            }
            case USER_STATE -> {
                if (m != null) {
                    userState(u, m);
                }
            }
            case TEXT_MESSAGE -> {
                if (m != null) {
                    textMessage(u, m);
                }
            }
            case VOICE_TARGET -> {
                if (m != null) {
                    voiceTarget(u, m);
                }
            }
            case PERMISSION_QUERY -> answerPermissions(u, m);
            case CRYPT_SETUP -> resyncCrypt(u, m);
            case USER_STATS -> sendStats(u, m);
            case REQUEST_BLOB -> sendBlobs(u, m);
            case ACL, BAN_LIST, QUERY_USERS, USER_LIST, CHANNEL_STATE, CHANNEL_REMOVE, CONTEXT_ACTION, USER_REMOVE -> manage(u, type, m);
            default -> {
            }
        }
    }

    private void answerPing(User u, Pb.Msg m) {
        Pb.Buf b = new Pb.Buf().uint(Ping.TIMESTAMP, m == null ? 0 : m.uint(Ping.TIMESTAMP));
        OcbCrypt c = u.crypt;
        b.uint(Ping.GOOD, c.good.get())
                .uint(Ping.LATE, c.late.get())
                .uint(Ping.LOST, c.lost.get())
                .uint(Ping.RESYNC, 0);
        u.send(PING, b.toBytes());
    }

    private void answerPermissions(User u, Pb.Msg m) {
        int id = m == null ? 0 : (int) m.uint(PermissionQuery.CHANNEL);
        synchronized (this) {
            Chan c = channels.get(id);
            if (c != null) {
                u.send(
                        PERMISSION_QUERY,
                        new Pb.Buf()
                                .uint(PermissionQuery.CHANNEL, id)
                                .uint(PermissionQuery.PERMISSIONS, perms(u, c))
                                .toBytes());
            }
        }
    }

    private void resyncCrypt(User u, Pb.Msg m) {
        byte[] civ = m == null ? null : m.bytes(CryptSetup.CLIENT_NONCE);
        OcbCrypt c = u.crypt;
        if (civ != null && civ.length == 16) {
            synchronized (c) {
                System.arraycopy(civ, 0, c.decryptIv, 0, 16);
            }
        } else {
            byte[] iv;
            synchronized (c) {
                iv = c.encryptIv.clone();
            }
            u.send(CRYPT_SETUP, new Pb.Buf().bytes(CryptSetup.SERVER_NONCE, iv).toBytes());
        }
    }

    private void sendStats(User u, Pb.Msg m) {
        int sid = m == null ? 0 : (int) m.uint(UserStats.SESSION);
        User o;
        synchronized (this) {
            o = users.get(sid);
        }
        if (o != null) {
            long now = System.currentTimeMillis();
            u.send(
                    USER_STATS,
                    new Pb.Buf()
                            .uint(UserStats.SESSION, sid)
                            .uint(
                                    UserStats.ONLINE_SECONDS,
                                    (now - o.since.toEpochMilli()) / 1000)
                            .uint(UserStats.IDLE_SECONDS, (now - o.lastSeen.get()) / 1000)
                            .bool(UserStats.OPUS, o.opus)
                            .toBytes());
        }
    }

    private void sendBlobs(User u, Pb.Msg m) {
        if (m == null) {
            return;
        }
        synchronized (this) {
            for (long sid : m.uints(RequestBlob.USER_COMMENT)) {
                User o = users.get((int) sid);
                if (o != null) {
                    u.send(
                            USER_STATE,
                            new Pb.Buf()
                                    .uint(UserState.SESSION, sid)
                                    .str(UserState.COMMENT, o.comment)
                                    .toBytes());
                }
            }
            for (long cid : m.uints(RequestBlob.CHANNEL_DESCRIPTION)) {
                Chan c = channels.get((int) cid);
                if (c != null) {
                    u.send(
                            CHANNEL_STATE,
                            new Pb.Buf()
                                    .uint(ChannelState.CHANNEL, cid)
                                    .str(ChannelState.DESCRIPTION, c.description)
                                    .toBytes());
                }
            }
        }
    }

    private void manage(User u, int type, Pb.Msg m) {
        if (type == USER_REMOVE && u.admin && m != null) {
            String reason = m.str(UserRemove.REASON);
            kick((int) m.uint(UserRemove.SESSION), reason.isEmpty() ? "removed by " + u.name : reason);
            return;
        }
        denied(
                u,
                new Pb.Buf()
                        .uint(PermissionDenied.TYPE, DenyType.PERMISSION)
                        .uint(PermissionDenied.PERMISSION, P_WRITE)
                        .uint(PermissionDenied.SESSION, u.session)
                        .str(PermissionDenied.REASON, "managed by the TAK server"));
    }

    private synchronized void voiceTarget(User u, Pb.Msg m) {
        int id = (int) m.uint(VoiceTarget.ID);
        if (id < 1 || id > LAST_VOICE_TARGET) {
            return;
        }
        List<Integer> sessions = new ArrayList<>();
        List<Integer> chans = new ArrayList<>();
        boolean children = false;
        for (byte[] raw : m.all(VoiceTarget.TARGETS)) {
            Pb.Msg t = Pb.parse(raw);
            if (t == null) {
                continue;
            }
            for (long sid : t.uints(TargetField.SESSION)) {
                sessions.add((int) sid);
            }
            if (t.has(TargetField.CHANNEL)) {
                chans.add((int) t.uint(TargetField.CHANNEL));
                children = children || t.bool(TargetField.CHILDREN);
            }
        }
        if (sessions.isEmpty() && chans.isEmpty()) {
            u.targets.remove(id);
        } else if (u.targets.size() < LAST_VOICE_TARGET || u.targets.containsKey(id)) {
            u.targets.put(id, new Target(sessions, chans, children));
        }
    }

    private void userState(User u, Pb.Msg m) {
        Pb.Buf out;
        boolean changed = false;
        synchronized (this) {
            int sid = m.has(UserState.SESSION) ? (int) m.uint(UserState.SESSION) : u.session;
            User t = users.get(sid);
            if (t == null) {
                return;
            }
            boolean self = t == u;
            if (!self && !u.admin) {
                denied(
                        u,
                        new Pb.Buf()
                                .uint(PermissionDenied.TYPE, DenyType.PERMISSION)
                                .uint(PermissionDenied.PERMISSION, P_MOVE)
                                .uint(PermissionDenied.SESSION, sid));
                return;
            }
            out = new Pb.Buf().uint(UserState.SESSION, sid).uint(UserState.ACTOR, u.session);
            if (m.has(UserState.CHANNEL)) {
                int cid = (int) m.uint(UserState.CHANNEL);
                Chan c = channels.get(cid);
                if (c == null || !canEnter(t, c)) {
                    denied(
                            u,
                            new Pb.Buf()
                                    .uint(PermissionDenied.TYPE, DenyType.PERMISSION)
                                    .uint(PermissionDenied.PERMISSION, P_ENTER)
                                    .uint(PermissionDenied.CHANNEL, cid)
                                    .uint(PermissionDenied.SESSION, sid));
                    return;
                }
                t.channel = cid;
                out.uint(UserState.CHANNEL, cid);
                changed = true;
            }
            if (self && m.has(UserState.SELF_MUTE)) {
                t.selfMute = m.bool(UserState.SELF_MUTE);
                if (!t.selfMute) {
                    t.selfDeaf = false;
                }
                out.bool(UserState.SELF_MUTE, t.selfMute);
                changed = true;
            }
            if (self && m.has(UserState.SELF_DEAF)) {
                t.selfDeaf = m.bool(UserState.SELF_DEAF);
                if (t.selfDeaf) {
                    t.selfMute = true;
                    out.bool(UserState.SELF_MUTE, true);
                }
                out.bool(UserState.SELF_DEAF, t.selfDeaf);
                changed = true;
            }
            if (u.admin && !self && m.has(UserState.MUTE)) {
                t.mute = m.bool(UserState.MUTE);
                out.bool(UserState.MUTE, t.mute);
                changed = true;
            }
            if (u.admin && !self && m.has(UserState.DEAF)) {
                t.deaf = m.bool(UserState.DEAF);
                out.bool(UserState.DEAF, t.deaf);
                changed = true;
            }
            if (self && m.has(UserState.COMMENT)) {
                String c = m.str(UserState.COMMENT);
                if (c.length() > MAX_COMMENT_CHARS) {
                    c = c.substring(0, MAX_COMMENT_CHARS);
                }
                t.comment = c;
                out.str(UserState.COMMENT, c);
                changed = true;
            }
            if (self) {
                for (long id : m.uints(UserState.LISTEN_ADD)) {
                    Chan c = channels.get((int) id);
                    if (c != null && canEnter(t, c) && t.listening.size() < 32) {
                        t.listening.add((int) id);
                        out.uint(UserState.LISTEN_ADD, id);
                        changed = true;
                    }
                }
                for (long id : m.uints(UserState.LISTEN_REMOVE)) {
                    t.listening.remove((int) id);
                    out.uint(UserState.LISTEN_REMOVE, id);
                    changed = true;
                }
            }
        }
        if (changed) {
            broadcast(USER_STATE, out.toBytes());
        }
    }

    void channelTree(int id, Set<Integer> out) {
        out.add(id);
        for (Chan c : channels.values()) {
            if (c.id != 0 && c.parent == id && !out.contains(c.id)) {
                channelTree(c.id, out);
            }
        }
    }

    private void textMessage(User u, Pb.Msg m) {
        String text = m.str(TextMessage.MESSAGE);
        if (text.isEmpty()) {
            return;
        }
        if (text.length() > MAX_IMAGE_TEXT_CHARS || (text.length() > MAX_TEXT_CHARS && !text.contains("<img"))) {
            denied(u, new Pb.Buf().uint(PermissionDenied.TYPE, DenyType.TEXT_TOO_LONG));
            return;
        }
        Set<User> recipients = new LinkedHashSet<>();
        synchronized (this) {
            for (long sid : m.uints(TextMessage.SESSION)) {
                User o = users.get((int) sid);
                if (o != null) {
                    recipients.add(o);
                }
            }
            Set<Integer> chans = new HashSet<>();
            for (long cid : m.uints(TextMessage.CHANNEL)) {
                chans.add((int) cid);
            }
            for (long cid : m.uints(TextMessage.TREE)) {
                channelTree((int) cid, chans);
            }
            for (int cid : chans) {
                Chan c = channels.get(cid);
                if (c == null || !canEnter(u, c)) {
                    continue;
                }
                for (User o : users.values()) {
                    if (o.channel == cid) {
                        recipients.add(o);
                    }
                }
            }
            recipients.remove(u);
        }
        Pb.Buf msg = new Pb.Buf().uint(TextMessage.ACTOR, u.session);
        for (long sid : m.uints(TextMessage.SESSION)) {
            msg.uint(TextMessage.SESSION, sid);
        }
        for (long cid : m.uints(TextMessage.CHANNEL)) {
            msg.uint(TextMessage.CHANNEL, cid);
        }
        for (long cid : m.uints(TextMessage.TREE)) {
            msg.uint(TextMessage.TREE, cid);
        }
        msg.str(TextMessage.MESSAGE, text);
        byte[] b = msg.toBytes();
        for (User o : recipients) {
            o.send(TEXT_MESSAGE, b);
        }
    }

    /** Opens the TCP listener and, when the port is free, the UDP voice socket. */
    public static Mumble start(
            String name,
            Auth auth,
            int maxUsers,
            String welcome,
            SSLServerSocket tcp,
            String bind,
            int port,
            org.jtak.net.ConnectionGuard guard) {
        Mumble m = new Mumble(name, auth, maxUsers, welcome);
        m.guard = guard;
        try {
            m.voice.listenUdp(new DatagramSocket(new InetSocketAddress(bind == null || bind.isBlank() ? "0.0.0.0" : bind, port)));
        } catch (IOException e) {
            LOG.warning("voice UDP unavailable on " + port + ", clients use TCP: " + e.getMessage());
        }
        m.serve(tcp);
        return m;
    }
}
