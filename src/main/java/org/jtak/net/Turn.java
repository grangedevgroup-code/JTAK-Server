package org.jtak.net;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.CRC32;

import org.jtak.util.Digests;
import org.jtak.util.Failures;
import org.jtak.util.Interruptible;

/** A STUN and TURN relay over UDP for browser calls, using time-limited credentials signed with a shared secret. */
public final class Turn implements AutoCloseable {
    private static final Duration JANITOR_INTERVAL = Duration.ofSeconds(30);
    private static final long FULL_WARNING_INTERVAL_MS = 60_000;

    private static final Logger LOG = Logger.getLogger(Turn.class.getName());
    private static final SecureRandom RANDOM = new SecureRandom();

    static final int MAGIC = 0x2112A442;
    static final int HEADER = 20;

    static final int BINDING = 0x001;
    static final int ALLOCATE = 0x003;
    static final int REFRESH = 0x004;
    static final int SEND = 0x006;
    static final int DATA = 0x007;
    static final int CREATE_PERMISSION = 0x008;
    static final int CHANNEL_BIND = 0x009;

    static final int REQUEST = 0x000;
    static final int INDICATION = 0x010;
    static final int SUCCESS = 0x100;
    static final int ERROR = 0x110;

    static final int A_MAPPED = 0x0001;
    static final int A_USERNAME = 0x0006;
    static final int A_INTEGRITY = 0x0008;
    static final int A_ERROR = 0x0009;
    static final int A_CHANNEL = 0x000C;
    static final int A_LIFETIME = 0x000D;
    static final int A_PEER = 0x0012;
    static final int A_DATA = 0x0013;
    static final int A_REALM = 0x0014;
    static final int A_NONCE = 0x0015;
    static final int A_RELAYED = 0x0016;
    static final int A_TRANSPORT = 0x0019;
    static final int A_XOR_MAPPED = 0x0020;
    static final int A_SOFTWARE = 0x8022;
    static final int A_FINGERPRINT = 0x8028;

    // UDP ports relayed media uses unless settings say otherwise.
    public static final int DEFAULT_RELAY_PORT_MIN = 49160;
    public static final int DEFAULT_RELAY_PORT_MAX = 49200;
    // How many relay addresses one user may hold at a time unless settings say otherwise.
    public static final int DEFAULT_MAX_PER_USER = 10;
    // A STUN header is a 2-byte type, a 2-byte length, the 4-byte magic cookie and a 12-byte transaction id.
    static final int TXID_OFFSET = 8;
    static final int TXID_BYTES = 12;
    // Message integrity is an HMAC-SHA1 of 20 bytes after its 4-byte attribute header.
    private static final int INTEGRITY_BYTES = 20;
    private static final int ATTRIBUTE_HEADER_BYTES = 4;
    private static final int UDP_PACKET_BYTES = 65536;
    private static final int ENCODE_START_BYTES = 256;
    // Relayed transport must be UDP, which is IP protocol number 17.
    private static final int UDP_PROTOCOL = 17;
    // A nonce is a timestamp followed by 16 hex characters of its signature.
    private static final int NONCE_MAC_BYTES = 8;
    private static final int NONCE_MAC_CHARS = NONCE_MAC_BYTES * 2;

    // How many addresses one client may let through at a time.
    static final int MAX_PERMISSIONS = 1000;
    private static final Duration DEFAULT_LIFE = Duration.ofMinutes(10);
    private static final Duration MAX_LIFE = Duration.ofHours(1);
    private static final Duration PERMISSION_LIFE = Duration.ofMinutes(5);
    private static final Duration CHANNEL_LIFE = Duration.ofMinutes(10);
    private static final Duration NONCE_LIFE = Duration.ofHours(1);

    /** Relay settings, where allowPeer may be null to refuse loopback, link-local, multicast and unspecified peers. */
    public record Settings(String realm, Function<String, byte[]> secretOf, InetAddress relayIp, int portMin, int portMax, int maxPerUser,
                           Predicate<InetAddress> allowPeer) {
    }

    record Attr(int type, byte[] value) {
    }

    /** One parsed STUN message. */
    static final class Msg {
        int method;
        int cls;
        byte[] txid = new byte[TXID_BYTES];
        List<Attr> attrs = new ArrayList<>();
        byte[] raw;

        byte[] get(int type) {
            for (Attr a : attrs) {
                if (a.type == type) {
                    return a.value;
                }
            }
            return null;
        }
    }

    /** A peer whose messages carry a channel number instead of its address until the channel runs out. */
    record Channel(InetSocketAddress peer, Instant expires) {
        boolean isOpen() {
            return Instant.now().isBefore(expires);
        }
    }

    /** One client's relayed transport address and what it may reach. */
    static final class Allocation {
        final String key;
        final String user;
        final InetSocketAddress client;
        final DatagramSocket relay;
        volatile Instant expires;
        final Map<InetAddress, Instant> perms = new HashMap<>();
        final Map<Integer, Channel> channels = new HashMap<>();
        final Map<InetSocketAddress, Integer> byPeer = new HashMap<>();

        Allocation(String key, String user, InetSocketAddress client, DatagramSocket relay, Instant expires) {
            this.key = key;
            this.user = user;
            this.client = client;
            this.relay = relay;
            this.expires = expires;
        }

        synchronized boolean permitted(InetAddress ip) {
            Instant exp = perms.get(ip);
            return exp != null && Instant.now().isBefore(exp);
        }

        /** Lets a peer through for a while, or returns false when the client already lets too many through. */
        synchronized boolean permit(InetAddress ip) {
            Instant now = Instant.now();
            if (!perms.containsKey(ip) && perms.size() >= MAX_PERMISSIONS) {
                perms.values().removeIf(now::isAfter);
                if (perms.size() >= MAX_PERMISSIONS) {
                    return false;
                }
            }
            perms.put(ip, now.plus(PERMISSION_LIFE));
            return true;
        }
    }

    private final Settings cfg;
    final DatagramSocket socket;
    private final Map<String, Allocation> allocs = new ConcurrentHashMap<>();
    private final byte[] nonceKey = new byte[32];
    private final Thread reader = Thread.ofVirtual().name("turn").unstarted(this::serve);
    private final Thread janitor = Thread.ofVirtual().name("turn-janitor").unstarted(this::dropExpiredForEver);

    private final Duration sweepEvery;

    private Turn(Settings cfg, DatagramSocket socket, Duration sweepEvery) {
        this.cfg = cfg;
        this.sweepEvery = sweepEvery;
        this.socket = socket;
        RANDOM.nextBytes(nonceKey);
    }

    /** Opens the relay on the given address and port and starts serving. */
    public static Turn listen(String bind, int port, Settings s) throws IOException {
        return listen(bind, port, s, JANITOR_INTERVAL);
    }

    static Turn listen(String bind, int port, Settings s, Duration sweepEvery) throws IOException {
        String host = bind.isBlank() ? "0.0.0.0" : bind;
        boolean hasPorts = s.portMin > 0 && s.portMax >= s.portMin;
        DatagramSocket sock = new DatagramSocket(null);
        Ports.bind(sock, new InetSocketAddress(host, port), "call relay (TURN)");
        Turn t = new Turn(new Settings(s.realm.isBlank() ? "jtak" : s.realm, s.secretOf, s.relayIp,
                hasPorts ? s.portMin : DEFAULT_RELAY_PORT_MIN, hasPorts ? s.portMax : DEFAULT_RELAY_PORT_MAX,
                s.maxPerUser > 0 ? s.maxPerUser : DEFAULT_MAX_PER_USER, s.allowPeer), sock, sweepEvery);
        t.reader.start();
        t.janitor.start();
        return t;
    }

    public int port() {
        return socket.getLocalPort();
    }

    public int allocations() {
        return allocs.size();
    }

    /** Returns a user name and password that the relay accepts until the time to live runs out. */
    public static String[] credentials(byte[] secret, String user, Duration ttl) {
        String name = (Instant.now().plus(ttl).getEpochSecond()) + ":" + user;
        return new String[] {
            name,
            Base64.getEncoder()
                    .encodeToString(Digests.hmac("HmacSHA1", secret, name.getBytes(StandardCharsets.UTF_8)))
        };
    }

    @Override
    public void close() {
        janitor.interrupt();
        Datagrams.stop(socket, reader);
        for (Allocation a : allocs.values()) {
            a.relay.close();
        }
        allocs.clear();
    }

    private void dropExpiredForEver() {
        while (Interruptible.pause(sweepEvery.toMillis())) {
            dropExpired(Instant.now());
        }
    }

    void dropExpired(Instant now) {
        dropWhere(a -> now.isAfter(a.expires));
    }

    /** One relay of an account, or null when it has none. */
    Allocation allocationOf(String user) {
        return allocs.values().stream().filter(a -> a.user.equalsIgnoreCase(user)).findFirst().orElse(null);
    }

    /** Ends every relay of an account. */
    public void dropUser(String user) {
        dropWhere(a -> a.user.equalsIgnoreCase(user));
    }

    private void dropWhere(Predicate<Allocation> isOver) {
        allocs.values().removeIf(a -> {
            if (isOver.test(a)) {
                a.relay.close();
                return true;
            }
            return false;
        });
    }

    private void serve() {
        Datagrams.serve(socket, UDP_PACKET_BYTES, "the call relay",
                p -> packet((InetSocketAddress) p.getSocketAddress(), Arrays.copyOf(p.getData(), p.getLength())));
    }

    private void packet(InetSocketAddress from, byte[] b) {
        if (b.length >= 4 && (b[0] & 0xc0) == 0x40) {
            channelData(from, b);
            return;
        }
        Msg m = parse(b);
        if (m != null) {
            handle(from, m);
        }
    }

    void send(InetSocketAddress to, byte[] b) {
        try {
            socket.send(new DatagramPacket(b, b.length, to));
        } catch (IOException e) {
            LOG.fine("TURN send failed: " + Failures.reason(e));
        }
    }

    static int msgType(int method, int cls) {
        return (method & 0x000f) | (method & 0x0070) << 1 | (method & 0x0f80) << 2 | cls;
    }

    static boolean isStun(byte[] b) {
        return b.length >= HEADER && (b[0] & 0xc0) == 0 && ByteBuffer.wrap(b, 4, 4).getInt() == MAGIC;
    }

    /** Parses a STUN message, or returns null when the bytes are not one. */
    static Msg parse(byte[] b) {
        if (!isStun(b)) {
            return null;
        }
        int n = ((b[2] & 0xff) << 8) | (b[3] & 0xff);
        if (HEADER + n > b.length || n % 4 != 0) {
            return null;
        }
        Msg m = new Msg();
        m.raw = Arrays.copyOf(b, HEADER + n);
        int t = ((b[0] & 0xff) << 8) | (b[1] & 0xff);
        m.method = t & 0x000f | (t & 0x00e0) >> 1 | (t & 0x3e00) >> 2;
        m.cls = t & 0x0110;
        System.arraycopy(b, TXID_OFFSET, m.txid, 0, TXID_BYTES);
        int pos = HEADER;
        int end = HEADER + n;
        while (pos + 4 <= end) {
            int type = ((b[pos] & 0xff) << 8) | (b[pos + 1] & 0xff);
            int len = ((b[pos + 2] & 0xff) << 8) | (b[pos + 3] & 0xff);
            if (pos + 4 + len > end) {
                return null;
            }
            m.attrs.add(new Attr(type, Arrays.copyOfRange(b, pos + 4, pos + 4 + len)));
            pos += 4 + ((len + 3) & ~3);
        }
        return m;
    }

    /** Builds a STUN message one attribute at a time. */
    static final class Builder {
        private byte[] buf = new byte[ENCODE_START_BYTES];
        private int len = HEADER;

        Builder(int method, int cls, byte[] txid) {
            put16(0, msgType(method, cls));
            put32(4, MAGIC);
            System.arraycopy(txid, 0, buf, TXID_OFFSET, TXID_BYTES);
        }

        private void ensure(int n) {
            if (len + n > buf.length) {
                buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + n));
            }
        }

        private void put16(int at, int v) {
            buf[at] = (byte) (v >>> 8);
            buf[at + 1] = (byte) v;
        }

        private void put32(int at, int v) {
            put16(at, v >>> 16);
            put16(at + 2, v);
        }

        Builder add(int type, byte[] v) {
            int padded = (v.length + 3) & ~3;
            ensure(4 + padded);
            put16(len, type);
            put16(len + 2, v.length);
            System.arraycopy(v, 0, buf, len + 4, v.length);
            Arrays.fill(buf, len + 4 + v.length, len + 4 + padded, (byte) 0);
            len += 4 + padded;
            put16(2, len - HEADER);
            return this;
        }

        Builder integrity(byte[] key) {
            put16(2, len - HEADER + 24);
            byte[] mac = Digests.hmac("HmacSHA1", key, Arrays.copyOf(buf, len));
            return add(A_INTEGRITY, mac);
        }

        byte[] fingerprint() {
            put16(2, len - HEADER + 8);
            CRC32 crc = new CRC32();
            crc.update(buf, 0, len);
            int v = (int) crc.getValue() ^ 0x5354554e;
            add(A_FINGERPRINT, new byte[] {(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v});
            return Arrays.copyOf(buf, len);
        }

        byte[] bytes() {
            return Arrays.copyOf(buf, len);
        }
    }

    static byte[] errorCode(int code, String reason) {
        byte[] r = reason.getBytes(StandardCharsets.UTF_8);
        byte[] v = new byte[4 + r.length];
        v[2] = (byte) (code / 100);
        v[3] = (byte) (code % 100);
        System.arraycopy(r, 0, v, 4, r.length);
        return v;
    }

    static byte[] xorAddr(InetSocketAddress addr, byte[] txid) {
        byte[] ip = addr.getAddress().getAddress();
        int port = addr.getPort() ^ (MAGIC >>> 16);
        byte[] mask = new byte[16];
        ByteBuffer.wrap(mask).putInt(MAGIC).put(txid);
        byte[] v = new byte[4 + ip.length];
        v[1] = (byte) (ip.length == 4 ? 0x01 : 0x02);
        v[2] = (byte) (port >>> 8);
        v[3] = (byte) port;
        for (int i = 0; i < ip.length; i++) {
            v[4 + i] = (byte) (ip[i] ^ mask[i]);
        }
        return v;
    }

    static InetSocketAddress parseXorAddr(byte[] v, byte[] txid) {
        if (v == null || v.length < 8) {
            return null;
        }
        int port = (((v[2] & 0xff) << 8) | (v[3] & 0xff)) ^ (MAGIC >>> 16);
        // Family 1 is an IPv4 address of 4 bytes and family 2 an IPv6 address of 16.
        int n = 0;
        if (v[1] == 0x01) {
            n = 4;
        } else if (v[1] == 0x02) {
            n = 16;
        }
        if (n == 0 || v.length < 4 + n) {
            return null;
        }
        byte[] mask = new byte[16];
        ByteBuffer.wrap(mask).putInt(MAGIC).put(txid);
        byte[] ip = new byte[n];
        for (int i = 0; i < n; i++) {
            ip[i] = (byte) (v[4 + i] ^ mask[i]);
        }
        try {
            return new InetSocketAddress(InetAddress.getByAddress(ip), port);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    static byte[] longTermKey(String user, String realm, String pass) {
        return Digests.digest("MD5").digest((user + ":" + realm + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    static boolean checkIntegrity(Msg m, byte[] key) {
        byte[] raw = m.raw;
        int pos = HEADER;
        while (pos + 4 <= raw.length) {
            int t = ((raw[pos] & 0xff) << 8) | (raw[pos + 1] & 0xff);
            int l = ((raw[pos + 2] & 0xff) << 8) | (raw[pos + 3] & 0xff);
            if (t == A_INTEGRITY) {
                if (l != INTEGRITY_BYTES || pos + ATTRIBUTE_HEADER_BYTES + INTEGRITY_BYTES > raw.length) {
                    return false;
                }
                byte[] cp = Arrays.copyOf(raw, pos);
                int n = pos - HEADER + 24;
                cp[2] = (byte) (n >>> 8);
                cp[3] = (byte) n;
                return MessageDigest.isEqual(Digests.hmac("HmacSHA1", key, cp), Arrays.copyOfRange(raw, pos + 4, pos + 24));
            }
            pos += 4 + ((l + 3) & ~3);
        }
        return false;
    }

    private String nonce() {
        String ts = Long.toHexString(Instant.now().getEpochSecond());
        return ts + nonceMac(ts);
    }

    private String nonceMac(String ts) {
        return HexFormat.of()
                .formatHex(
                        Arrays.copyOf(
                                Digests.hmacSha256(nonceKey, ts.getBytes(StandardCharsets.UTF_8)),
                                NONCE_MAC_BYTES));
    }

    boolean nonceOk(String n) {
        if (n.length() <= NONCE_MAC_CHARS) {
            return false;
        }
        String ts = n.substring(0, n.length() - NONCE_MAC_CHARS);
        if (!MessageDigest.isEqual(
                nonceMac(ts).getBytes(StandardCharsets.UTF_8),
                n.substring(n.length() - NONCE_MAC_CHARS).getBytes(StandardCharsets.UTF_8))) {
            return false;
        }
        return Instant.ofEpochSecond(Long.parseLong(ts, 16)).plus(NONCE_LIFE).isAfter(Instant.now());
    }

    /** The account in a user name of the form time:account. */
    private static String owner(String user) {
        return user.substring(user.indexOf(':') + 1);
    }

    private String password(String user) {
        int colon = user.indexOf(':');
        if (colon < 0) {
            return null;
        }
        try {
            if (Instant.now().getEpochSecond() > Long.parseLong(user.substring(0, colon))) {
                return null;
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return Base64.getEncoder().encodeToString(Digests.hmac("HmacSHA1", cfg.secretOf.apply(owner(user)), user.getBytes(StandardCharsets.UTF_8)));
    }

    private void reply(InetSocketAddress to, Msg m, int cls, byte[] key, Attr... attrs) {
        Builder b = new Builder(m.method, cls, m.txid);
        for (Attr a : attrs) {
            b.add(a.type, a.value);
        }
        b.add(A_SOFTWARE, "JTAK Server".getBytes(StandardCharsets.UTF_8));
        if (key != null) {
            b.integrity(key);
        }
        send(to, b.fingerprint());
    }

    private void fail(InetSocketAddress to, Msg m, int code, String reason, byte[] key) {
        if (code == 401 || code == 438) {
            reply(
                    to,
                    m,
                    ERROR,
                    key,
                    new Attr(A_ERROR, errorCode(code, reason)),
                    new Attr(A_REALM, cfg.realm.getBytes(StandardCharsets.UTF_8)),
                    new Attr(A_NONCE, nonce().getBytes(StandardCharsets.UTF_8)));
        } else {
            reply(to, m, ERROR, key, new Attr(A_ERROR, errorCode(code, reason)));
        }
    }

    private void handle(InetSocketAddress from, Msg m) {
        if (m.cls == INDICATION) {
            if (m.method == SEND) {
                sendIndication(from, m);
            }
            return;
        }
        if (m.cls != REQUEST) {
            return;
        }
        if (m.method == BINDING) {
            reply(from, m, SUCCESS, null, new Attr(A_XOR_MAPPED, xorAddr(from, m.txid)));
            return;
        }
        byte[] user = m.get(A_USERNAME);
        byte[] nonce = m.get(A_NONCE);
        if (user == null || nonce == null || m.get(A_INTEGRITY) == null) {
            fail(from, m, 401, "Unauthorized", null);
            return;
        }
        if (!nonceOk(new String(nonce, StandardCharsets.UTF_8))) {
            fail(from, m, 438, "Stale Nonce", null);
            return;
        }
        String name = new String(user, StandardCharsets.UTF_8);
        String pass = password(name);
        byte[] key = pass == null ? null : longTermKey(name, cfg.realm, pass);
        if (key == null || !checkIntegrity(m, key)) {
            fail(from, m, 401, "Unauthorized", null);
            return;
        }
        String who = owner(name);
        switch (m.method) {
            case ALLOCATE -> allocate(from, m, key, who);
            case REFRESH -> refresh(from, m, key);
            case CREATE_PERMISSION -> createPermission(from, m, key);
            case CHANNEL_BIND -> channelBind(from, m, key);
            default -> fail(from, m, 400, "Bad Request", key);
        }
    }

    private static Duration lifetime(Msg m) {
        byte[] v = m.get(A_LIFETIME);
        if (v != null && v.length == 4) {
            Duration d = Duration.ofSeconds(ByteBuffer.wrap(v).getInt() & 0xffffffffL);
            return d.compareTo(MAX_LIFE) > 0 ? MAX_LIFE : d;
        }
        return DEFAULT_LIFE;
    }

    private static Attr lifetimeAttr(Duration d) {
        return new Attr(A_LIFETIME, ByteBuffer.allocate(4).putInt((int) d.toSeconds()).array());
    }

    private static String key(InetSocketAddress a) {
        return a.getAddress().getHostAddress() + "|" + a.getPort();
    }

    // Opens a port of the range, or any free port when other programs or Windows hold the whole usual range.
    private DatagramSocket listenRelay() {
        int span = cfg.portMax - cfg.portMin + 1;
        int start = RANDOM.nextInt(span);
        for (int i = 0; i < span; i++) {
            int port = cfg.portMin + (start + i) % span;
            try {
                return new DatagramSocket(port);
            } catch (SocketException e) {
                continue;
            }
        }
        boolean isUsualRange = cfg.portMin == DEFAULT_RELAY_PORT_MIN && cfg.portMax == DEFAULT_RELAY_PORT_MAX;
        DatagramSocket other = isUsualRange && allocs.size() < span ? listenAnywhere() : null;
        warnNoPort(other == null ? "so a call cannot use the relay" : "so calls use other relay ports, which a firewall or router may not let through");
        return other;
    }

    private static DatagramSocket listenAnywhere() {
        try {
            return new DatagramSocket();
        } catch (SocketException e) {
            LOG.log(Level.WARNING, "the system gave the call relay no port", e);
            return null;
        }
    }

    private void warnNoPort(String result) {
        long now = System.currentTimeMillis();
        if (now - lastFullWarning > FULL_WARNING_INTERVAL_MS) {
            lastFullWarning = now;
            LOG.warning("no relay port free in " + cfg.portMin + "-" + cfg.portMax + ", " + result + "; other programs hold the ports or, on Windows, "
                    + "they fall in a reserved range (netsh int ipv4 show excludedportrange protocol=udp), so set calls.relayPorts to another range");
        }
    }

    private volatile long lastFullWarning;

    private void allocate(InetSocketAddress from, Msg m, byte[] key, String user) {
        if (allocs.containsKey(key(from))) {
            fail(from, m, 437, "Allocation Mismatch", key);
            return;
        }
        byte[] tr = m.get(A_TRANSPORT);
        if (tr == null || tr.length < 1 || tr[0] != UDP_PROTOCOL) {
            fail(from, m, 442, "Unsupported Transport Protocol", key);
            return;
        }
        if (allocs.values().stream().filter(a -> a.user.equals(user)).count() >= cfg.maxPerUser) {
            fail(from, m, 486, "Allocation Quota Reached", key);
            return;
        }
        DatagramSocket relay = listenRelay();
        if (relay == null) {
            fail(from, m, 508, "Insufficient Capacity", key);
            return;
        }
        Duration life = lifetime(m);
        if (life.isZero()) {
            life = DEFAULT_LIFE;
        }
        Allocation a = new Allocation(key(from), user, from, relay, Instant.now().plus(life));
        allocs.put(a.key, a);
        Thread.ofVirtual().name("turn-relay").start(() -> relayLoop(a));
        InetAddress ip = cfg.relayIp != null ? cfg.relayIp : socket.getLocalAddress();
        InetSocketAddress relayed = new InetSocketAddress(ip, relay.getLocalPort());
        LOG.fine("turn allocation for " + user + " from " + from + " at " + relayed);
        reply(from, m, SUCCESS, key, new Attr(A_RELAYED, xorAddr(relayed, m.txid)),
                new Attr(A_XOR_MAPPED, xorAddr(from, m.txid)), lifetimeAttr(life));
    }

    private void refresh(InetSocketAddress from, Msg m, byte[] key) {
        Allocation a = allocs.get(key(from));
        if (a == null) {
            fail(from, m, 437, "Allocation Mismatch", key);
            return;
        }
        Duration life = lifetime(m);
        if (life.isZero()) {
            allocs.remove(a.key);
            a.relay.close();
        } else {
            a.expires = Instant.now().plus(life);
        }
        reply(from, m, SUCCESS, key, lifetimeAttr(life));
    }

    boolean peerAllowed(InetAddress ip) {
        if (cfg.allowPeer != null) {
            return cfg.allowPeer.test(ip);
        }
        return !ip.isAnyLocalAddress()
                && !ip.isMulticastAddress()
                && !ip.isLoopbackAddress()
                && !ip.isLinkLocalAddress();
    }

    private void createPermission(InetSocketAddress from, Msg m, byte[] key) {
        Allocation a = allocs.get(key(from));
        if (a == null) {
            fail(from, m, 437, "Allocation Mismatch", key);
            return;
        }
        List<InetSocketAddress> peers = new ArrayList<>();
        for (Attr at : m.attrs) {
            if (at.type != A_PEER) {
                continue;
            }
            InetSocketAddress p = parseXorAddr(at.value, m.txid);
            if (p == null) {
                fail(from, m, 400, "Bad Request", key);
                return;
            }
            if (!peerAllowed(p.getAddress())) {
                fail(from, m, 403, "Forbidden", key);
                return;
            }
            peers.add(p);
        }
        if (peers.isEmpty()) {
            fail(from, m, 400, "Bad Request", key);
            return;
        }
        if (!peers.stream().allMatch(p -> a.permit(p.getAddress()))) {
            fail(from, m, 508, "Insufficient Capacity", key);
            return;
        }
        reply(from, m, SUCCESS, key);
    }

    private void channelBind(InetSocketAddress from, Msg m, byte[] key) {
        Allocation a = allocs.get(key(from));
        if (a == null) {
            fail(from, m, 437, "Allocation Mismatch", key);
            return;
        }
        byte[] cv = m.get(A_CHANNEL);
        InetSocketAddress peer = parseXorAddr(m.get(A_PEER), m.txid);
        if (cv == null || cv.length < 2 || peer == null) {
            fail(from, m, 400, "Bad Request", key);
            return;
        }
        int ch = ((cv[0] & 0xff) << 8) | (cv[1] & 0xff);
        if (ch < 0x4000 || ch > 0x7FFF || !peerAllowed(peer.getAddress())) {
            fail(from, m, 400, "Bad Request", key);
            return;
        }
        synchronized (a) {
            Channel old = a.channels.get(ch);
            Integer oldCh = a.byPeer.get(peer);
            if ((old != null && !old.peer().equals(peer)) || (oldCh != null && oldCh != ch)) {
                fail(from, m, 400, "Bad Request", key);
                return;
            }
            if (!a.permit(peer.getAddress())) {
                fail(from, m, 508, "Insufficient Capacity", key);
                return;
            }
            a.channels.put(ch, new Channel(peer, Instant.now().plus(CHANNEL_LIFE)));
            a.byPeer.put(peer, ch);
        }
        reply(from, m, SUCCESS, key);
    }

    private void sendIndication(InetSocketAddress from, Msg m) {
        Allocation a = allocs.get(key(from));
        byte[] data = m.get(A_DATA);
        InetSocketAddress peer = parseXorAddr(m.get(A_PEER), m.txid);
        if (a == null || data == null || peer == null || !a.permitted(peer.getAddress())) {
            return;
        }
        relaySend(a, data, peer);
    }

    private void channelData(InetSocketAddress from, byte[] b) {
        Allocation a = allocs.get(key(from));
        if (a == null) {
            return;
        }
        int ch = ((b[0] & 0xff) << 8) | (b[1] & 0xff);
        int n = ((b[2] & 0xff) << 8) | (b[3] & 0xff);
        if (4 + n > b.length) {
            return;
        }
        Channel channel;
        synchronized (a) {
            channel = a.channels.get(ch);
        }
        if (channel == null || !channel.isOpen() || !a.permitted(channel.peer().getAddress())) {
            return;
        }
        relaySend(a, Arrays.copyOfRange(b, 4, 4 + n), channel.peer());
    }

    private static void relaySend(Allocation a, byte[] data, InetSocketAddress peer) {
        try {
            a.relay.send(new DatagramPacket(data, data.length, peer));
        } catch (IOException e) {
            LOG.fine("TURN relay send failed: " + Failures.reason(e));
        }
    }

    private void relayLoop(Allocation a) {
        byte[] buf = new byte[UDP_PACKET_BYTES];
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        while (Datagrams.receive(a.relay, p, "a relay port for calls")) {
            InetSocketAddress peer = (InetSocketAddress) p.getSocketAddress();
            if (!a.permitted(peer.getAddress())) {
                continue;
            }
            int n = p.getLength();
            Integer ch;
            synchronized (a) {
                ch = a.byPeer.get(peer);
                if (ch != null && !a.channels.get(ch).isOpen()) {
                    ch = null;
                }
            }
            if (ch != null) {
                byte[] out = new byte[4 + n];
                out[0] = (byte) (ch >>> 8);
                out[1] = (byte) (int) ch;
                out[2] = (byte) (n >>> 8);
                out[3] = (byte) n;
                System.arraycopy(buf, 0, out, 4, n);
                send(a.client, out);
                continue;
            }
            byte[] txid = new byte[TXID_BYTES];
            RANDOM.nextBytes(txid);
            Builder bd = new Builder(DATA, INDICATION, txid);
            bd.add(A_PEER, xorAddr(peer, txid));
            bd.add(A_DATA, Arrays.copyOf(buf, n));
            send(a.client, bd.fingerprint());
        }
    }
}
