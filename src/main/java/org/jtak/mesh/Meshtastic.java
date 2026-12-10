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

/** The parts of the Meshtastic protocol a gateway bridge needs, such as channel keys and MQTT messages. */
public final class Meshtastic {
    // Positions come as whole numbers of ten-millionths of a degree.
    public static final double DEGREE_SCALE = 1e7;
    // Ground track comes in hundredths of a degree, or in hundred-thousandths when the value is above a full turn.
    private static final long MAX_HUNDREDTHS = 36000;
    private static final double HUNDREDTHS_SCALE = 100;
    private static final double FINE_TRACK_SCALE = 1e5;


    // Wire types and field numbers of the Meshtastic protocol messages, one class per message.
    private static final class WireType {
        static final int VARINT = 0;
        static final int FIXED64 = 1;
        static final int LENGTH_DELIMITED = 2;
        static final int FIXED32 = 5;
    }

    private static final class EnvelopeField {
        static final int PACKET = 1;
        static final int CHANNEL_ID = 2;
        static final int GATEWAY_ID = 3;
    }

    private static final class PacketField {
        static final int FROM = 1;
        static final int TO = 2;
        static final int CHANNEL = 3;
        static final int DECODED = 4;
        static final int ENCRYPTED = 5;
        static final int ID = 6;
        static final int RX_TIME = 7;
        static final int HOP_LIMIT = 9;
        static final int WANT_ACK = 10;
        static final int VIA_MQTT = 14;
        static final int HOP_START = 15;
    }

    private static final class DataField {
        static final int PORTNUM = 1;
        static final int PAYLOAD = 2;
        static final int DEST = 4;
        static final int SOURCE = 5;
        static final int REQUEST_ID = 6;
        static final int REPLY_ID = 7;
        static final int EMOJI = 8;
    }

    private static final class PositionField {
        static final int LATITUDE = 1;
        static final int LONGITUDE = 2;
        static final int ALTITUDE = 3;
        static final int TIME = 4;
        static final int GROUND_SPEED = 15;
        static final int GROUND_TRACK = 16;
        static final int SATS_IN_VIEW = 19;
    }

    private static final class UserField {
        static final int ID = 1;
        static final int LONG_NAME = 2;
        static final int SHORT_NAME = 3;
        static final int HW_MODEL = 5;
        static final int ROLE = 7;
    }

    private static final class TelemetryField {
        static final int DEVICE_METRICS = 2;
    }

    private static final class DeviceMetricsField {
        static final int BATTERY_LEVEL = 1;
    }

    private static final class TakPacketField {
        static final int COMPRESSED = 1;
        static final int CONTACT = 2;
        static final int GROUP = 3;
        static final int STATUS = 4;
        static final int PLI = 5;
        static final int CHAT = 6;
        static final int DETAIL = 7;
    }

    private static final class TakContactField {
        static final int CALLSIGN = 1;
        static final int DEVICE_CALLSIGN = 2;
    }

    private static final class TakGroupField {
        static final int ROLE = 1;
        static final int TEAM = 2;
    }

    private static final class TakStatusField {
        static final int BATTERY = 1;
    }

    private static final class TakPliField {
        static final int LATITUDE = 1;
        static final int LONGITUDE = 2;
        static final int ALTITUDE = 3;
        static final int SPEED = 4;
        static final int COURSE = 5;
    }

    private static final class TakChatField {
        static final int MESSAGE = 1;
        static final int TO = 2;
        static final int TO_CALLSIGN = 3;
    }

    public static final int PORT_TEXT = 1;
    public static final int PORT_POSITION = 3;
    public static final int PORT_NODEINFO = 4;
    public static final int PORT_ROUTING = 5;
    public static final int PORT_WAYPOINT = 8;
    public static final int PORT_TELEMETRY = 67;
    public static final int PORT_ATAK = 72;
    public static final int PORT_MAP_REPORT = 73;
    public static final long BROADCAST = 0xffffffffL;
    static final byte[] DEFAULT_KEY = {
        (byte) 0xd4,
        (byte) 0xf1,
        (byte) 0xbb,
        0x3a,
        0x20,
        0x29,
        0x07,
        0x59,
        (byte) 0xf0,
        (byte) 0xbc,
        (byte) 0xff,
        (byte) 0xab,
        (byte) 0xcf,
        0x4e,
        0x69,
        0x01
    };
    static final List<String> TEAMS = List.of("", "White", "Yellow", "Orange", "Magenta", "Red", "Maroon", "Purple", "Dark Blue",
            "Blue", "Cyan", "Teal", "Green", "Dark Green", "Brown");
    static final List<String> ROLES = List.of("", "Team Member", "Team Lead", "HQ", "Sniper", "Medic", "Forward Observer", "RTO", "K9");

    private Meshtastic() {
    }

    /** The AES key for a channel's pre-shared key, where one byte picks a default key variant. */
    public static byte[] expandKey(byte[] psk) {
        if (psk.length == 0 || psk.length == 1 && psk[0] == 0) {
            return new byte[0];
        }
        if (psk.length == 1) {
            byte[] k = DEFAULT_KEY.clone();
            k[k.length - 1] += (byte) (psk[0] - 1);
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

    /** A channel key from settings, where empty is the default key, none is no encryption and others are base64. */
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
                case WireType.VARINT -> {
                    long[] v = varint(b, p);
                    p = (int) v[1];
                    fn.accept(new Field(num, wire, v[0], null));
                }
                case WireType.FIXED64 -> {
                    need(b, p, 8);
                    long v = 0;
                    for (int i = 7; i >= 0; i--) {
                        v = v << 8 | b[p + i] & 0xff;
                    }
                    p += 8;
                    fn.accept(new Field(num, wire, v, null));
                }
                case WireType.FIXED32 -> {
                    need(b, p, 4);
                    long v =
                            (b[p] & 0xff)
                                    | (b[p + 1] & 0xff) << 8
                                    | (b[p + 2] & 0xff) << 16
                                    | (long) (b[p + 3] & 0xff) << 24;
                    p += 4;
                    fn.accept(new Field(num, wire, v, null));
                }
                case WireType.LENGTH_DELIMITED -> {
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
                    case EnvelopeField.PACKET -> {
                        if (f.wire() == WireType.LENGTH_DELIMITED) {
                            e.packet = Packet.parse(f.bytes());
                        }
                    }
                    case EnvelopeField.CHANNEL_ID -> e.channelId = str(f);
                    case EnvelopeField.GATEWAY_ID -> e.gatewayId = str(f);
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
            return new Out()
                    .bytes(EnvelopeField.PACKET, packet == null ? null : packet.marshal())
                    .string(EnvelopeField.CHANNEL_ID, channelId)
                    .string(EnvelopeField.GATEWAY_ID, gatewayId)
                    .done();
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
                    case PacketField.FROM -> p.from = f.u() & 0xffffffffL;
                    case PacketField.TO -> p.to = f.u() & 0xffffffffL;
                    case PacketField.CHANNEL -> p.channel = f.u() & 0xffffffffL;
                    case PacketField.DECODED -> {
                        if (f.wire() == WireType.LENGTH_DELIMITED) {
                            p.decoded = Data.parse(f.bytes());
                        }
                    }
                    case PacketField.ENCRYPTED -> p.encrypted = f.bytes();
                    case PacketField.ID -> p.id = f.u() & 0xffffffffL;
                    case PacketField.RX_TIME -> p.rxTime = f.u() & 0xffffffffL;
                    case PacketField.HOP_LIMIT -> p.hopLimit = f.u();
                    case PacketField.WANT_ACK -> p.wantAck = f.u() != 0;
                    case PacketField.VIA_MQTT -> p.viaMqtt = f.u() != 0;
                    case PacketField.HOP_START -> p.hopStart = f.u();
                    default -> {
                    }
                }
            });
            return p;
        }

        public byte[] marshal() {
            Out o =
                    new Out()
                            .fixed32Always(PacketField.FROM, from)
                            .fixed32Always(PacketField.TO, to)
                            .varint(PacketField.CHANNEL, channel);
            if (decoded != null) {
                o.bytes(PacketField.DECODED, decoded.marshal());
            } else {
                o.bytes(PacketField.ENCRYPTED, encrypted);
            }
            return o.fixed32(PacketField.ID, id)
                    .fixed32(PacketField.RX_TIME, rxTime)
                    .varint(PacketField.HOP_LIMIT, hopLimit)
                    .bool(PacketField.WANT_ACK, wantAck)
                    .bool(PacketField.VIA_MQTT, viaMqtt)
                    .varint(PacketField.HOP_START, hopStart)
                    .done();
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
                    case DataField.PORTNUM -> d.portnum = (int) f.u();
                    case DataField.PAYLOAD -> d.payload = f.bytes() == null ? new byte[0] : f.bytes();
                    case DataField.DEST -> d.dest = f.u() & 0xffffffffL;
                    case DataField.SOURCE -> d.source = f.u() & 0xffffffffL;
                    case DataField.REQUEST_ID -> d.requestId = f.u() & 0xffffffffL;
                    case DataField.REPLY_ID -> d.replyId = f.u() & 0xffffffffL;
                    case DataField.EMOJI -> d.emoji = f.u() & 0xffffffffL;
                    default -> {
                    }
                }
            });
            return d;
        }

        public byte[] marshal() {
            return new Out()
                    .varint(DataField.PORTNUM, portnum)
                    .bytes(DataField.PAYLOAD, payload)
                    .fixed32(DataField.DEST, dest)
                    .fixed32(DataField.SOURCE, source)
                    .fixed32(DataField.REQUEST_ID, requestId)
                    .fixed32(DataField.REPLY_ID, replyId)
                    .fixed32(DataField.EMOJI, emoji)
                    .done();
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
                    case PositionField.LATITUDE -> {
                        p.latI = (int) f.u();
                        has[0] = true;
                    }
                    case PositionField.LONGITUDE -> {
                        p.lonI = (int) f.u();
                        has[1] = true;
                    }
                    case PositionField.ALTITUDE -> {
                        p.altitude = (int) f.u();
                        p.hasAltitude = true;
                    }
                    case PositionField.TIME -> p.time = f.u() & 0xffffffffL;
                    case PositionField.GROUND_SPEED -> {
                        p.groundSpeed = f.u() & 0xffffffffL;
                        p.hasSpeed = true;
                    }
                    case PositionField.GROUND_TRACK -> {
                        p.groundTrack = f.u() & 0xffffffffL;
                        p.hasTrack = true;
                    }
                    case PositionField.SATS_IN_VIEW -> p.sats = f.u();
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
            return v / DEGREE_SCALE;
        }

        /** Degrees, where radios report either hundredths or 1e-5 of a degree, or NaN when there is no track. */
        public double course() {
            if (!hasTrack) {
                return Double.NaN;
            }
            double degrees =
                    groundTrack > MAX_HUNDREDTHS
                            ? groundTrack / FINE_TRACK_SCALE
                            : groundTrack / HUNDREDTHS_SCALE;
            return degrees % 360;
        }

        public byte[] marshal() {
            return new Out()
                    .fixed32Always(PositionField.LATITUDE, latI & 0xffffffffL)
                    .fixed32Always(PositionField.LONGITUDE, lonI & 0xffffffffL)
                    .int32(PositionField.ALTITUDE, altitude)
                    .fixed32(PositionField.TIME, time)
                    .varint(PositionField.GROUND_SPEED, groundSpeed)
                    .varint(PositionField.GROUND_TRACK, groundTrack)
                    .done();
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
                    case UserField.ID -> u.id = str(f);
                    case UserField.LONG_NAME -> u.longName = str(f);
                    case UserField.SHORT_NAME -> u.shortName = str(f);
                    case UserField.HW_MODEL -> u.hwModel = f.u();
                    case UserField.ROLE -> u.role = f.u();
                    default -> {
                    }
                }
            });
            return u;
        }

        public byte[] marshal() {
            return new Out()
                    .string(UserField.ID, id)
                    .string(UserField.LONG_NAME, longName)
                    .string(UserField.SHORT_NAME, shortName)
                    .varint(UserField.HW_MODEL, hwModel)
                    .varint(UserField.ROLE, role)
                    .done();
        }
    }

    /** The battery level from a telemetry message's device metrics, or -1 when it carries none. */
    public static int battery(byte[] telemetry) {
        int[] out = {-1};
        fields(telemetry, f -> {
            if (f.num() == TelemetryField.DEVICE_METRICS && f.wire() == WireType.LENGTH_DELIMITED) {
                fields(f.bytes(), g -> {
                    if (g.num() == DeviceMetricsField.BATTERY_LEVEL) {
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
                    case TakPacketField.COMPRESSED -> t.compressed = f.u() != 0;
                    case TakPacketField.CONTACT -> fields(f.bytes(), g -> {
                        if (g.num() == TakContactField.CALLSIGN) {
                            t.callsign = str(g);
                        } else if (g.num() == TakContactField.DEVICE_CALLSIGN) {
                            t.deviceCallsign = str(g);
                        }
                    });
                    case TakPacketField.GROUP -> fields(f.bytes(), g -> {
                        if (g.num() == TakGroupField.ROLE) {
                            t.role = (int) g.u();
                        } else if (g.num() == TakGroupField.TEAM) {
                            t.team = (int) g.u();
                        }
                    });
                    case TakPacketField.STATUS -> fields(f.bytes(), g -> {
                        if (g.num() == TakStatusField.BATTERY) {
                            t.battery = (int) g.u();
                        }
                    });
                    case TakPacketField.PLI -> {
                        t.hasPli = true;
                        fields(f.bytes(), g -> {
                            switch (g.num()) {
                                case TakPliField.LATITUDE -> t.latI = (int) g.u();
                                case TakPliField.LONGITUDE -> t.lonI = (int) g.u();
                                case TakPliField.ALTITUDE -> t.altitude = (int) g.u();
                                case TakPliField.SPEED -> t.speed = g.u();
                                case TakPliField.COURSE -> t.course = g.u();
                                default -> {
                                }
                            }
                        });
                    }
                    case TakPacketField.CHAT -> {
                        t.hasChat = true;
                        fields(f.bytes(), g -> {
                            switch (g.num()) {
                                case TakChatField.MESSAGE -> t.message = str(g);
                                case TakChatField.TO -> t.to = str(g);
                                case TakChatField.TO_CALLSIGN -> t.toCallsign = str(g);
                                default -> {
                                }
                            }
                        });
                    }
                    case TakPacketField.DETAIL -> t.detail = f.bytes();
                    default -> {
                    }
                }
            });
            return t;
        }

        public byte[] marshal() {
            Out o = new Out().bool(TakPacketField.COMPRESSED, compressed);
            o.bytes(
                    TakPacketField.CONTACT,
                    new Out()
                            .string(TakContactField.CALLSIGN, callsign)
                            .string(TakContactField.DEVICE_CALLSIGN, deviceCallsign)
                            .done());
            o.bytes(
                    TakPacketField.GROUP,
                    new Out()
                            .varint(TakGroupField.ROLE, role)
                            .varint(TakGroupField.TEAM, team)
                            .done());
            if (battery > 0) {
                o.bytes(TakPacketField.STATUS, new Out().varint(TakStatusField.BATTERY, battery).done());
            }
            if (hasPli) {
                o.bytes(
                        TakPacketField.PLI,
                        new Out()
                                .fixed32Always(TakPliField.LATITUDE, latI & 0xffffffffL)
                                .fixed32Always(TakPliField.LONGITUDE, lonI & 0xffffffffL)
                                .int32(TakPliField.ALTITUDE, altitude)
                                .varint(TakPliField.SPEED, speed)
                                .varint(TakPliField.COURSE, course)
                                .done());
            } else if (hasChat) {
                o.bytes(
                        TakPacketField.CHAT,
                        new Out()
                                .string(TakChatField.MESSAGE, message)
                                .string(TakChatField.TO, to)
                                .string(TakChatField.TO_CALLSIGN, toCallsign)
                                .done());
            } else if (detail != null && detail.length > 0) {
                o.bytes(TakPacketField.DETAIL, detail);
            }
            return o.done();
        }
    }
}
