package org.jtak.mesh;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** The parts of the Meshtastic protocol a gateway bridge needs: channel keys, AES-CTR and the MQTT protobuf messages. */
public final class Meshtastic {
    public static final int PORT_TEXT = 1;
    public static final int PORT_POSITION = 3;
    public static final int PORT_NODEINFO = 4;
    public static final int PORT_ROUTING = 5;
    public static final int PORT_WAYPOINT = 8;
    public static final int PORT_TELEMETRY = 67;
    public static final int PORT_ATAK = 72;
    public static final int PORT_MAP_REPORT = 73;
    public static final long BROADCAST = 0xffffffffL;
    static final byte[] DEFAULT_KEY = {(byte) 0xd4, (byte) 0xf1, (byte) 0xbb, 0x3a, 0x20, 0x29, 0x07, 0x59, (byte) 0xf0, (byte) 0xbc,
        (byte) 0xff, (byte) 0xab, (byte) 0xcf, 0x4e, 0x69, 0x01};
    static final List<String> TEAMS = List.of("", "White", "Yellow", "Orange", "Magenta", "Red", "Maroon", "Purple", "Dark Blue",
            "Blue", "Cyan", "Teal", "Green", "Dark Green", "Brown");
    static final List<String> ROLES = List.of("", "Team Member", "Team Lead", "HQ", "Sniper", "Medic", "Forward Observer", "RTO", "K9");

    private Meshtastic() {
    }

    /** The AES key for a channel's pre-shared key, where one byte picks a variant of the default key and none means no encryption. */
    public static byte[] expandKey(byte[] psk) {
        if (psk.length == 0 || psk.length == 1 && psk[0] == 0) {
            return new byte[0];
        }
        if (psk.length == 1) {
            byte[] k = DEFAULT_KEY.clone();
            k[15] += (byte) (psk[0] - 1);
            return k;
        }
        if (psk.length <= 16) {
            return Arrays.copyOf(psk, 16);
        }
        if (psk.length <= 32) {
            return Arrays.copyOf(psk, 32);
        }
        throw new IllegalArgumentException("meshtastic: channel key longer than 32 bytes");
    }

    /** A channel key from settings: empty is the default public key, none turns encryption off, anything else is base64. */
    public static byte[] parseKey(String s) {
        String t = s == null ? "" : s.strip();
        if (t.isEmpty()) {
            return expandKey(new byte[] {1});
        }
        if (t.equalsIgnoreCase("none")) {
            return new byte[0];
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(t);
        } catch (IllegalArgumentException e) {
            try {
                raw = Base64.getUrlDecoder().decode(t.replaceAll("=+$", ""));
            } catch (IllegalArgumentException e2) {
                throw new IllegalArgumentException("meshtastic: channel key is not base64");
            }
        }
        return expandKey(raw);
    }

    static int xor(byte[] b) {
        int h = 0;
        for (byte c : b) {
            h ^= c & 0xff;
        }
        return h;
    }

    /** The one-byte hash radios put in a packet's channel field. */
    public static int channelHash(String name, byte[] key) {
        return xor(name.getBytes(StandardCharsets.UTF_8)) ^ xor(key);
    }

    /** Encrypts or decrypts a payload with AES-CTR, whose nonce is the packet id and the sender. */
    public static byte[] crypt(byte[] key, long packetId, long from, byte[] data) {
        if (key.length == 0) {
            return data.clone();
        }
        byte[] nonce = new byte[16];
        for (int i = 0; i < 8; i++) {
            nonce[i] = (byte) (packetId >>> (8 * i));
        }
        for (int i = 0; i < 4; i++) {
            nonce[8 + i] = (byte) (from >>> (8 * i));
        }
        try {
            Cipher c = Cipher.getInstance("AES/CTR/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(nonce));
            return c.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String nodeId(long n) {
        return String.format("!%08x", n & 0xffffffffL);
    }

    /** The node number in an id like !a1b2c3d4, or -1. */
    public static long parseNodeId(String s) {
        String t = s == null ? "" : s.strip().replaceFirst("^!", "");
        if (t.isEmpty() || t.length() > 8 || !t.matches("[0-9a-fA-F]+")) {
            return -1;
        }
        return Long.parseLong(t, 16);
    }

    public static String teamName(int n) {
        return n > 0 && n < TEAMS.size() ? TEAMS.get(n) : "Cyan";
    }

    public static String roleName(int n) {
        return n > 0 && n < ROLES.size() ? ROLES.get(n) : "Team Member";
    }

    public static int teamNumber(String name) {
        for (int i = 1; i < TEAMS.size(); i++) {
            if (TEAMS.get(i).equalsIgnoreCase(name)) {
                return i;
            }
        }
        return 10;
    }

    public static int roleNumber(String name) {
        for (int i = 1; i < ROLES.size(); i++) {
            if (ROLES.get(i).equalsIgnoreCase(name)) {
                return i;
            }
        }
        return 1;
    }

    // Protobuf fields.

    /** One field of a protobuf message. */
    record Field(int num, int wire, long u, byte[] bytes) {
    }

    interface FieldFn {
        void accept(Field f);
    }

    static void fields(byte[] b, FieldFn fn) {
        int p = 0;
        while (p < b.length) {
            long[] kv = varint(b, p);
            p = (int) kv[1];
            int num = (int) (kv[0] >>> 3);
            int wire = (int) (kv[0] & 7);
            if (num <= 0) {
                throw new IllegalArgumentException("meshtastic: malformed message");
            }
            switch (wire) {
                case 0 -> {
                    long[] v = varint(b, p);
                    p = (int) v[1];
                    fn.accept(new Field(num, wire, v[0], null));
                }
                case 1 -> {
                    need(b, p, 8);
                    long v = 0;
                    for (int i = 7; i >= 0; i--) {
                        v = v << 8 | b[p + i] & 0xff;
                    }
                    p += 8;
                    fn.accept(new Field(num, wire, v, null));
                }
                case 5 -> {
                    need(b, p, 4);
                    long v = (b[p] & 0xff) | (b[p + 1] & 0xff) << 8 | (b[p + 2] & 0xff) << 16 | (long) (b[p + 3] & 0xff) << 24;
                    p += 4;
                    fn.accept(new Field(num, wire, v, null));
                }
                case 2 -> {
                    long[] l = varint(b, p);
                    p = (int) l[1];
                    if (l[0] < 0 || l[0] > b.length - p) {
                        throw new IllegalArgumentException("meshtastic: malformed message");
                    }
                    fn.accept(new Field(num, wire, 0, Arrays.copyOfRange(b, p, p + (int) l[0])));
                    p += (int) l[0];
                }
                default -> throw new IllegalArgumentException("meshtastic: malformed message");
            }
        }
    }

    static void need(byte[] b, int p, int n) {
        if (b.length - p < n) {
            throw new IllegalArgumentException("meshtastic: malformed message");
        }
    }

    static long[] varint(byte[] b, int p) {
        long v = 0;
        for (int i = 0; i < 10 && p + i < b.length; i++) {
            v |= (long) (b[p + i] & 0x7f) << (7 * i);
            if ((b[p + i] & 0x80) == 0) {
                return new long[] {v, p + i + 1};
            }
        }
        throw new IllegalArgumentException("meshtastic: malformed message");
    }

    static String str(Field f) {
        return f.bytes() == null ? "" : new String(f.bytes(), StandardCharsets.UTF_8);
    }

    /** Builds a protobuf message field by field. */
    static final class Out {
        final ByteArrayOutputStream b = new ByteArrayOutputStream();

        void raw(long v) {
            while ((v & ~0x7fL) != 0) {
                b.write((int) (v & 0x7f) | 0x80);
                v >>>= 7;
            }
            b.write((int) v);
        }

        void tag(int num, int wire) {
            raw((long) num << 3 | wire);
        }

        Out varint(int num, long v) {
            if (v != 0) {
                tag(num, 0);
                raw(v);
            }
            return this;
        }

        Out int32(int num, int v) {
            if (v != 0) {
                tag(num, 0);
                raw(v);
            }
            return this;
        }

        Out fixed32(int num, long v) {
            return v == 0 ? this : fixed32Always(num, v);
        }

        Out fixed32Always(int num, long v) {
            tag(num, 5);
            for (int i = 0; i < 4; i++) {
                b.write((int) (v >>> (8 * i)) & 0xff);
            }
            return this;
        }

        Out bytes(int num, byte[] v) {
            if (v != null && v.length > 0) {
                tag(num, 2);
                raw(v.length);
                b.writeBytes(v);
            }
            return this;
        }

        Out string(int num, String s) {
            return bytes(num, s == null ? null : s.getBytes(StandardCharsets.UTF_8));
        }

        Out bool(int num, boolean v) {
            return v ? varint(num, 1) : this;
        }

        byte[] done() {
            return b.toByteArray();
        }
    }

    // Messages.

    /** The MQTT ServiceEnvelope a gateway publishes. */
    public static final class Envelope {
        public Packet packet;
        public String channelId = "";
        public String gatewayId = "";

        public static Envelope parse(byte[] b) {
            Envelope e = new Envelope();
            fields(b, f -> {
                switch (f.num()) {
                    case 1 -> {
                        if (f.wire() == 2) {
                            e.packet = Packet.parse(f.bytes());
                        }
                    }
                    case 2 -> e.channelId = str(f);
                    case 3 -> e.gatewayId = str(f);
                    default -> {
                    }
                }
            });
            if (e.packet == null) {
                throw new IllegalArgumentException("meshtastic: malformed message");
            }
            return e;
        }

        public byte[] marshal() {
            return new Out().bytes(1, packet == null ? null : packet.marshal()).string(2, channelId).string(3, gatewayId).done();
        }
    }

    /** A MeshPacket, either still encrypted or decoded. */
    public static final class Packet {
        public long from;
        public long to;
        public long channel;
        public long id;
        public long rxTime;
        public long hopLimit;
        public long hopStart;
        public boolean wantAck;
        public boolean viaMqtt;
        public byte[] encrypted;
        public Data decoded;

        public static Packet parse(byte[] b) {
            Packet p = new Packet();
            fields(b, f -> {
                switch (f.num()) {
                    case 1 -> p.from = f.u() & 0xffffffffL;
                    case 2 -> p.to = f.u() & 0xffffffffL;
                    case 3 -> p.channel = f.u() & 0xffffffffL;
                    case 4 -> {
                        if (f.wire() == 2) {
                            p.decoded = Data.parse(f.bytes());
                        }
                    }
                    case 5 -> p.encrypted = f.bytes();
                    case 6 -> p.id = f.u() & 0xffffffffL;
                    case 7 -> p.rxTime = f.u() & 0xffffffffL;
                    case 9 -> p.hopLimit = f.u();
                    case 10 -> p.wantAck = f.u() != 0;
                    case 14 -> p.viaMqtt = f.u() != 0;
                    case 15 -> p.hopStart = f.u();
                    default -> {
                    }
                }
            });
            return p;
        }

        public byte[] marshal() {
            Out o = new Out().fixed32Always(1, from).fixed32Always(2, to).varint(3, channel);
            if (decoded != null) {
                o.bytes(4, decoded.marshal());
            } else {
                o.bytes(5, encrypted);
            }
            return o.fixed32(6, id).fixed32(7, rxTime).varint(9, hopLimit).bool(10, wantAck).bool(14, viaMqtt).varint(15, hopStart).done();
        }
    }

    /** The decoded payload of a packet and the port that says what it holds. */
    public static final class Data {
        public int portnum;
        public byte[] payload = new byte[0];
        public long dest;
        public long source;
        public long requestId;
        public long replyId;
        public long emoji;

        public static Data parse(byte[] b) {
            Data d = new Data();
            fields(b, f -> {
                switch (f.num()) {
                    case 1 -> d.portnum = (int) f.u();
                    case 2 -> d.payload = f.bytes() == null ? new byte[0] : f.bytes();
                    case 4 -> d.dest = f.u() & 0xffffffffL;
                    case 5 -> d.source = f.u() & 0xffffffffL;
                    case 6 -> d.requestId = f.u() & 0xffffffffL;
                    case 7 -> d.replyId = f.u() & 0xffffffffL;
                    case 8 -> d.emoji = f.u() & 0xffffffffL;
                    default -> {
                    }
                }
            });
            return d;
        }

        public byte[] marshal() {
            return new Out().varint(1, portnum).bytes(2, payload).fixed32(4, dest).fixed32(5, source).fixed32(6, requestId)
                    .fixed32(7, replyId).fixed32(8, emoji).done();
        }
    }

    /** A position report in 1e-7 degree units. */
    public static final class Position {
        public int latI;
        public int lonI;
        public int altitude;
        public boolean hasAltitude;
        public long time;
        public long groundSpeed;
        public boolean hasSpeed;
        public long groundTrack;
        public boolean hasTrack;
        public long sats;
        public boolean hasPosition;

        public static Position parse(byte[] b) {
            Position p = new Position();
            boolean[] has = new boolean[2];
            fields(b, f -> {
                switch (f.num()) {
                    case 1 -> {
                        p.latI = (int) f.u();
                        has[0] = true;
                    }
                    case 2 -> {
                        p.lonI = (int) f.u();
                        has[1] = true;
                    }
                    case 3 -> {
                        p.altitude = (int) f.u();
                        p.hasAltitude = true;
                    }
                    case 4 -> p.time = f.u() & 0xffffffffL;
                    case 15 -> {
                        p.groundSpeed = f.u() & 0xffffffffL;
                        p.hasSpeed = true;
                    }
                    case 16 -> {
                        p.groundTrack = f.u() & 0xffffffffL;
                        p.hasTrack = true;
                    }
                    case 19 -> p.sats = f.u();
                    default -> {
                    }
                }
            });
            p.hasPosition = has[0] && has[1] && !(p.latI == 0 && p.lonI == 0);
            return p;
        }

        public double lat() {
            return p(latI);
        }

        public double lon() {
            return p(lonI);
        }

        private static double p(int v) {
            return v / 1e7;
        }

        /** Degrees, where radios report either hundredths or 1e-5 of a degree, or NaN when there is no track. */
        public double course() {
            if (!hasTrack) {
                return Double.NaN;
            }
            return groundTrack > 36000 ? (groundTrack / 1e5) % 360 : (groundTrack / 100.0) % 360;
        }

        public byte[] marshal() {
            return new Out().fixed32Always(1, latI & 0xffffffffL).fixed32Always(2, lonI & 0xffffffffL).int32(3, altitude)
                    .fixed32(4, time).varint(15, groundSpeed).varint(16, groundTrack).done();
        }
    }

    /** A node's names and hardware. */
    public static final class User {
        public String id = "";
        public String longName = "";
        public String shortName = "";
        public long hwModel;
        public long role;

        public static User parse(byte[] b) {
            User u = new User();
            fields(b, f -> {
                switch (f.num()) {
                    case 1 -> u.id = str(f);
                    case 2 -> u.longName = str(f);
                    case 3 -> u.shortName = str(f);
                    case 5 -> u.hwModel = f.u();
                    case 7 -> u.role = f.u();
                    default -> {
                    }
                }
            });
            return u;
        }

        public byte[] marshal() {
            return new Out().string(1, id).string(2, longName).string(3, shortName).varint(5, hwModel).varint(7, role).done();
        }
    }

    /** The battery level from a telemetry message's device metrics, or -1 when it carries none. */
    public static int battery(byte[] telemetry) {
        int[] out = {-1};
        fields(telemetry, f -> {
            if (f.num() == 2 && f.wire() == 2) {
                fields(f.bytes(), g -> {
                    if (g.num() == 1) {
                        out[0] = (int) g.u();
                    }
                });
            }
        });
        return out[0];
    }

    /** ATAK's own compact message on port 72: a contact with a position or a chat line. */
    public static final class TakPacket {
        public boolean compressed;
        public String callsign = "";
        public String deviceCallsign = "";
        public int role;
        public int team;
        public int battery;
        public boolean hasPli;
        public int latI;
        public int lonI;
        public int altitude;
        public long speed;
        public long course;
        public boolean hasChat;
        public String message = "";
        public String to = "";
        public String toCallsign = "";
        public byte[] detail;

        public static TakPacket parse(byte[] b) {
            TakPacket t = new TakPacket();
            fields(b, f -> {
                switch (f.num()) {
                    case 1 -> t.compressed = f.u() != 0;
                    case 2 -> fields(f.bytes(), g -> {
                        if (g.num() == 1) {
                            t.callsign = str(g);
                        } else if (g.num() == 2) {
                            t.deviceCallsign = str(g);
                        }
                    });
                    case 3 -> fields(f.bytes(), g -> {
                        if (g.num() == 1) {
                            t.role = (int) g.u();
                        } else if (g.num() == 2) {
                            t.team = (int) g.u();
                        }
                    });
                    case 4 -> fields(f.bytes(), g -> {
                        if (g.num() == 1) {
                            t.battery = (int) g.u();
                        }
                    });
                    case 5 -> {
                        t.hasPli = true;
                        fields(f.bytes(), g -> {
                            switch (g.num()) {
                                case 1 -> t.latI = (int) g.u();
                                case 2 -> t.lonI = (int) g.u();
                                case 3 -> t.altitude = (int) g.u();
                                case 4 -> t.speed = g.u();
                                case 5 -> t.course = g.u();
                                default -> {
                                }
                            }
                        });
                    }
                    case 6 -> {
                        t.hasChat = true;
                        fields(f.bytes(), g -> {
                            switch (g.num()) {
                                case 1 -> t.message = str(g);
                                case 2 -> t.to = str(g);
                                case 3 -> t.toCallsign = str(g);
                                default -> {
                                }
                            }
                        });
                    }
                    case 7 -> t.detail = f.bytes();
                    default -> {
                    }
                }
            });
            return t;
        }

        public byte[] marshal() {
            Out o = new Out().bool(1, compressed);
            o.bytes(2, new Out().string(1, callsign).string(2, deviceCallsign).done());
            o.bytes(3, new Out().varint(1, role).varint(2, team).done());
            if (battery > 0) {
                o.bytes(4, new Out().varint(1, battery).done());
            }
            if (hasPli) {
                o.bytes(5, new Out().fixed32Always(1, latI & 0xffffffffL).fixed32Always(2, lonI & 0xffffffffL).int32(3, altitude)
                        .varint(4, speed).varint(5, course).done());
            } else if (hasChat) {
                o.bytes(6, new Out().string(1, message).string(2, to).string(3, toCallsign).done());
            } else if (detail != null && detail.length > 0) {
                o.bytes(7, detail);
            }
            return o.done();
        }
    }
}
