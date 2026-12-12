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
import java.util.Arrays;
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

/** A Mumble voice server whose channels are TAK groups and whose accounts are the TAK server's. */
public final class Mumble implements AutoCloseable {
    private static final int TLS_HANDSHAKE_TIMEOUT_MS = 15_000;
    private static final int IDLE_READ_TIMEOUT_MS = 45_000;
    private static final long UDP_CLEAN_INTERVAL_MS = 60_000;

    private static final Logger LOG = Logger.getLogger(Mumble.class.getName());

    static final int VERSION = 0;
    static final int UDP_TUNNEL = 1;
    static final int AUTHENTICATE = 2;
    static final int PING = 3;
    static final int REJECT = 4;
    static final int SERVER_SYNC = 5;
    static final int CHANNEL_REMOVE = 6;
    static final int CHANNEL_STATE = 7;
    static final int USER_REMOVE = 8;
    static final int USER_STATE = 9;
    static final int BAN_LIST = 10;
    static final int TEXT_MESSAGE = 11;
    static final int PERMISSION_DENIED = 12;
    static final int ACL = 13;
    static final int QUERY_USERS = 14;
    static final int CRYPT_SETUP = 15;
    static final int CONTEXT_ACTION = 17;
    static final int USER_LIST = 18;
    static final int VOICE_TARGET = 19;
    static final int PERMISSION_QUERY = 20;
    static final int CODEC_VERSION = 21;
    static final int USER_STATS = 22;
    static final int REQUEST_BLOB = 23;
    static final int SERVER_CONFIG = 24;

    static final long P_WRITE = 0x1;
    static final long P_TRAVERSE = 0x2;
    static final long P_ENTER = 0x4;
    static final long P_SPEAK = 0x8;
    static final long P_MUTE_DEAFEN = 0x10;
    static final long P_MOVE = 0x20;
    static final long P_WHISPER = 0x100;
    static final long P_TEXT = 0x200;
    static final long P_LISTEN = 0x800;
    static final long P_KICK = 0x10000;
    static final long USER_PERMS = P_TRAVERSE | P_ENTER | P_SPEAK | P_WHISPER | P_TEXT | P_LISTEN;
    static final long ADMIN_PERMS = USER_PERMS | P_WRITE | P_MUTE_DEAFEN | P_MOVE | P_KICK;

    static final int MAX_MESSAGE_BYTES = 8 << 20;
    static final int MAX_TEXT_CHARS = 5000;
    static final int MAX_IMAGE_TEXT_CHARS = 131072;
    static final int MAX_COMMENT_CHARS = 5000;
    static final int MAX_BANDWIDTH_BPS = 558000;
    static final int SERVER_VERSION = 1 << 16 | 4 << 8;

    // Field numbers of the Mumble protocol messages, one class per message.
    private static final class UserState {
        static final int SESSION = 1;
        static final int ACTOR = 2;
        static final int NAME = 3;
        static final int CHANNEL = 5;
        static final int MUTE = 6;
        static final int DEAF = 7;
        static final int SELF_MUTE = 9;
        static final int SELF_DEAF = 10;
        static final int COMMENT = 14;
        static final int LISTEN_ADD = 21;
        static final int LISTEN_REMOVE = 22;
    }

    private static final class UserRemove {
        static final int SESSION = 1;
        static final int ACTOR = 2;
        static final int REASON = 3;
    }

    private static final class ChannelRemove {
        static final int CHANNEL = 1;
    }

    private static final class ChannelState {
        static final int CHANNEL = 1;
        static final int PARENT = 2;
        static final int NAME = 3;
        static final int DESCRIPTION = 5;
        static final int POSITION = 9;
        static final int ENTER_RESTRICTED = 12;
        static final int CAN_ENTER = 13;
    }

    private static final class Version {
        static final int V1 = 1;
        static final int RELEASE = 2;
        static final int OS = 3;
        static final int OS_VERSION = 4;
        static final int V2 = 5;
    }

    private static final class Ping {
        static final int TIMESTAMP = 1;
        static final int GOOD = 2;
        static final int LATE = 3;
        static final int LOST = 4;
        static final int RESYNC = 5;
    }

    private static final class Authenticate {
        static final int USERNAME = 1;
        static final int PASSWORD = 2;
        static final int OPUS = 5;
    }

    private static final class Reject {
        static final int TYPE = 1;
        static final int REASON = 2;
    }

    private static final class CryptSetup {
        static final int KEY = 1;
        static final int CLIENT_NONCE = 2;
        static final int SERVER_NONCE = 3;
    }

    private static final class CodecVersion {
        static final int ALPHA = 1;
        static final int BETA = 2;
        static final int PREFER_ALPHA = 3;
        static final int OPUS = 4;
    }

    private static final class ServerSync {
        static final int SESSION = 1;
        static final int MAX_BANDWIDTH = 2;
        static final int WELCOME = 3;
        static final int PERMISSIONS = 4;
    }

    private static final class ServerConfig {
        static final int MAX_BANDWIDTH = 1;
        static final int WELCOME = 2;
        static final int ALLOW_HTML = 3;
        static final int MESSAGE_LENGTH = 4;
        static final int IMAGE_MESSAGE_LENGTH = 5;
        static final int MAX_USERS = 6;
        static final int RECORDING_ALLOWED = 7;
    }

    private static final class PermissionQuery {
        static final int CHANNEL = 1;
        static final int PERMISSIONS = 2;
    }

    private static final class UserStats {
        static final int SESSION = 1;
        static final int ONLINE_SECONDS = 16;
        static final int IDLE_SECONDS = 17;
        static final int OPUS = 19;
    }

    private static final class RequestBlob {
        static final int USER_COMMENT = 2;
        static final int CHANNEL_DESCRIPTION = 3;
    }

    private static final class PermissionDenied {
        static final int PERMISSION = 1;
        static final int CHANNEL = 2;
        static final int SESSION = 3;
        static final int REASON = 4;
        static final int TYPE = 5;
    }

    private static final class VoiceTarget {
        static final int ID = 1;
        static final int TARGETS = 2;
    }

    private static final class TargetField {
        static final int SESSION = 1;
        static final int CHANNEL = 2;
        static final int CHILDREN = 5;
    }

    private static final class TextMessage {
        static final int ACTOR = 1;
        static final int SESSION = 2;
        static final int CHANNEL = 3;
        static final int TREE = 4;
        static final int MESSAGE = 5;
    }

    // Why a client was refused at sign-in.
    private static final class RejectType {
        static final int INVALID_USERNAME = 2;
        static final int WRONG_PASSWORD = 3;
        static final int SERVER_FULL = 6;
    }

    // Why a request was denied.
    private static final class DenyType {
        static final int PERMISSION = 1;
        static final int TEXT_TOO_LONG = 4;
    }

    // The codec id clients expect for the CELT alpha bitstream, and version 1.4.0 in the newer version format.
    private static final long CELT_ALPHA_BITSTREAM = -2147483637L;
    private static final long SERVER_VERSION_V2 = 1L << 48 | 4L << 32;

    public static final int DEFAULT_MAX_USERS = 200;
    private static final int WRITE_WAIT_SECONDS = 30;
    private static final int MAX_NAME_CHARS = 128;
    // Clients pick voice targets 1 to 30, and target 31 sends their voice back to them as a test.
    private static final int LAST_VOICE_TARGET = 30;
    private static final int SERVER_LOOPBACK_TARGET = 31;
    private static final int UDP_PACKET_BYTES = 2048;
    // A server list ping is four zero bytes followed by an 8-byte value to echo back.
    private static final int UDP_PING_BYTES = 12;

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
            this.remote = sock.getRemoteSocketAddress().toString().replaceFirst("^/", "");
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
    private final int maxUsers;
    private final String welcome;
    private final Map<Integer, Chan> channels = new HashMap<>();
    private final Map<Integer, User> users = new HashMap<>();
    private int nextChannel = 1;
    private int nextSession = 1;
    private final List<ServerSocket> listeners = new ArrayList<>();
    private volatile DatagramSocket udp;
    private volatile boolean closed;
    public final AtomicLong voicePackets = new AtomicLong();

    // Caps connections and closes those that do not sign in within the handshake allowance.
    public volatile org.jtak.net.ConnectionGuard guard = org.jtak.net.ConnectionGuard.uncapped();

    public Mumble(String name, Auth auth, int maxUsers, String welcome) {
        this.name = name;
        this.auth = auth;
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
        List<Chan> added = new ArrayList<>();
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
                    channels.put(old.id, new Chan(old.id, 0, c.name(), c.description(), c.group(), c.position()));
                    keep.add(old.id);
                    continue;
                }
                Chan nc = new Chan(nextChannel++, 0, c.name(), c.description(), c.group(), c.position());
                channels.put(nc.id, nc);
                keep.add(nc.id);
                added.add(nc);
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
            for (Chan c : added) {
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
                        LOG.log(Level.WARNING, "voice connection from " + s.getRemoteSocketAddress() + " failed", e);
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
                closeQuietly(l);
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
            u.sendNow(
                    REJECT,
                    new Pb.Buf()
                            .uint(Reject.TYPE, RejectType.INVALID_USERNAME)
                            .str(Reject.REASON, "invalid user name")
                            .toBytes());
            return false;
        }
        u.opus = m.bool(Authenticate.OPUS);
        Identity id = auth.check(user, m.str(Authenticate.PASSWORD), u.remote);
        if (id == null) {
            u.sendNow(
                    REJECT,
                    new Pb.Buf()
                            .uint(Reject.TYPE, RejectType.WRONG_PASSWORD)
                            .str(
                                    Reject.REASON,
                                    "wrong user name or password; use your TAK server account")
                            .toBytes());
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
                u.sendNow(
                        REJECT,
                        new Pb.Buf()
                                .uint(Reject.TYPE, RejectType.SERVER_FULL)
                                .str(Reject.REASON, "the voice server is full")
                                .toBytes());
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
        LOG.info("voice user " + u.name + " connected from " + u.remote);
        return true;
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
            case PING -> {
                Pb.Buf b = new Pb.Buf().uint(Ping.TIMESTAMP, m == null ? 0 : m.uint(Ping.TIMESTAMP));
                OcbCrypt c = u.crypt;
                b.uint(Ping.GOOD, c.good.get())
                        .uint(Ping.LATE, c.late.get())
                        .uint(Ping.LOST, c.lost.get())
                        .uint(Ping.RESYNC, 0);
                u.send(PING, b.toBytes());
            }
            case UDP_TUNNEL -> voice(u, payload);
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
            case PERMISSION_QUERY -> {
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
            case CRYPT_SETUP -> {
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
            case USER_STATS -> {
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
            case REQUEST_BLOB -> {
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
            case ACL, BAN_LIST, QUERY_USERS, USER_LIST, CHANNEL_STATE, CHANNEL_REMOVE, CONTEXT_ACTION, USER_REMOVE -> {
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
            default -> {
            }
        }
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

    private void channelTree(int id, Set<Integer> out) {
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

    /** Appends a Mumble voice varint, which differs from the protobuf one. */
    static void appendVarint(java.io.ByteArrayOutputStream b, long v) {
        if (v < 0x80) {
            b.write((int) v);
        } else if (v < 0x4000) {
            b.write((int) (v >>> 8) | 0x80);
            b.write((int) v);
        } else if (v < 0x200000) {
            b.write((int) (v >>> 16) | 0xc0);
            b.write((int) (v >>> 8));
            b.write((int) v);
        } else if (v < 0x10000000) {
            b.write((int) (v >>> 24) | 0xe0);
            b.write((int) (v >>> 16));
            b.write((int) (v >>> 8));
            b.write((int) v);
        } else {
            b.write(0xf0);
            b.write((int) (v >>> 24));
            b.write((int) (v >>> 16));
            b.write((int) (v >>> 8));
            b.write((int) v);
        }
    }

    record Dest(User user, int flag) {
    }

    void voice(User u, byte[] data) {
        if (data.length < 2) {
            return;
        }
        int kind = (data[0] & 0xff) >>> 5;
        int tgt = data[0] & 0x1f;
        if (kind == 1) {
            u.sendVoice(data);
            return;
        }
        List<Dest> dests = new ArrayList<>();
        synchronized (this) {
            if (u.mute || u.selfMute) {
                return;
            }
            Set<User> seen = new HashSet<>(Set.of(u));
            java.util.function.BiConsumer<User, Integer> add = (o, flag) -> {
                if (!seen.contains(o) && !o.deaf && !o.selfDeaf) {
                    seen.add(o);
                    dests.add(new Dest(o, flag));
                }
            };
            if (tgt == SERVER_LOOPBACK_TARGET) {
                dests.add(new Dest(u, 0));
            } else if (tgt == 0) {
                Chan c = channels.get(u.channel);
                if (c != null && canEnter(u, c)) {
                    for (User o : users.values()) {
                        if (o.channel == u.channel || o.listening.contains(u.channel)) {
                            add.accept(o, 0);
                        }
                    }
                }
            } else {
                Target t = u.targets.get(tgt);
                if (t != null) {
                    for (int sid : t.sessions) {
                        User o = users.get(sid);
                        if (o != null) {
                            add.accept(o, 2);
                        }
                    }
                    Set<Integer> chans = new HashSet<>();
                    for (int cid : t.channels) {
                        Chan c = channels.get(cid);
                        if (c != null && canEnter(u, c)) {
                            if (t.children) {
                                channelTree(cid, chans);
                            } else {
                                chans.add(cid);
                            }
                        }
                    }
                    for (User o : users.values()) {
                        if (chans.contains(o.channel)) {
                            add.accept(o, 1);
                        }
                    }
                }
            }
        }
        if (dests.isEmpty()) {
            return;
        }
        voicePackets.incrementAndGet();
        for (Dest d : dests) {
            java.io.ByteArrayOutputStream pkt = new java.io.ByteArrayOutputStream(data.length + 6);
            pkt.write(kind << 5 | d.flag);
            appendVarint(pkt, u.session);
            pkt.write(data, 1, data.length - 1);
            d.user.sendVoice(pkt.toByteArray());
        }
    }

    /** Receives encrypted voice and pings over UDP, matching each sender to a signed-in user by address and key. */
    public void listenUdp(DatagramSocket socket) {
        udp = socket;
        Thread.ofVirtual().name("voice-udp").start(() -> {
            byte[] buf = new byte[UDP_PACKET_BYTES];
            Map<SocketAddress, User> byAddr = new HashMap<>();
            long lastClean = System.currentTimeMillis();
            while (!socket.isClosed()) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    socket.receive(p);
                } catch (IOException e) {
                    if (socket.isClosed()) {
                        return;
                    }
                    continue;
                }
                byte[] pkt = Arrays.copyOf(p.getData(), p.getLength());
                SocketAddress from = p.getSocketAddress();
                if (pkt.length == UDP_PING_BYTES && pkt[0] == 0 && pkt[1] == 0 && pkt[2] == 0 && pkt[3] == 0) {
                    int count;
                    synchronized (this) {
                        count = users.size();
                    }
                    java.nio.ByteBuffer r = java.nio.ByteBuffer.allocate(24);
                    r.putInt(SERVER_VERSION).put(pkt, 4, 8).putInt(count).putInt(maxUsers).putInt(MAX_BANDWIDTH_BPS);
                    try {
                        socket.send(new DatagramPacket(r.array(), 24, from));
                    } catch (IOException e) {
                        LOG.finest("voice ping reply failed: " + e.getMessage());
                    }
                    continue;
                }
                if (System.currentTimeMillis() - lastClean > UDP_CLEAN_INTERVAL_MS) {
                    byAddr.values().removeIf(x -> x.closed.get());
                    lastClean = System.currentTimeMillis();
                }
                User u = byAddr.get(from);
                byte[] plain = null;
                if (u != null) {
                    if (u.closed.get()) {
                        byAddr.remove(from);
                        u = null;
                    } else {
                        plain = u.crypt.decrypt(pkt);
                        if (plain == null) {
                            continue;
                        }
                    }
                }
                if (u == null) {
                    List<User> cands = new ArrayList<>();
                    InetAddress ip = ((InetSocketAddress) from).getAddress();
                    synchronized (this) {
                        for (User o : users.values()) {
                            if (o.remoteIp.equals(ip) && o.crypt != null) {
                                cands.add(o);
                            }
                        }
                    }
                    for (User o : cands) {
                        byte[] d = o.crypt.decrypt(pkt);
                        if (d != null) {
                            u = o;
                            plain = d;
                            break;
                        }
                    }
                    if (u == null) {
                        continue;
                    }
                    byAddr.put(from, u);
                    u.udpAddr = from;
                }
                if (plain.length > 0) {
                    voice(u, plain);
                }
            }
        });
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
            m.listenUdp(new DatagramSocket(new InetSocketAddress(bind == null || bind.isBlank() ? "0.0.0.0" : bind, port)));
        } catch (IOException e) {
            LOG.warning("voice UDP unavailable on " + port + ", clients use TCP: " + e.getMessage());
        }
        m.serve(tcp);
        return m;
    }
}
