package org.jtak.mqtt;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.jtak.util.MemoryBudget;

/** MQTT 3.1 and 3.1.1 packet framing, fields and topic matching. */
public final class Packets {
    // Lengths are written in base 128, seven bits per byte, and topics are at most 65535 bytes.
    private static final int LENGTH_BASE = 128;
    private static final int MAX_TOPIC_BYTES = 65535;
    static final int CONNECT = 1;
    static final int CONNACK = 2;
    static final int PUBLISH = 3;
    static final int PUBACK = 4;
    static final int PUBREC = 5;
    static final int PUBREL = 6;
    static final int PUBCOMP = 7;
    static final int SUBSCRIBE = 8;
    static final int SUBACK = 9;
    static final int UNSUBSCRIBE = 10;
    static final int UNSUBACK = 11;
    static final int PINGREQ = 12;
    static final int PINGRESP = 13;
    static final int DISCONNECT = 14;

    private Packets() {
    }

    /** One fixed header type, its flags and the rest of the packet. */
    record Packet(int kind, int flags, byte[] body) {
    }

    /** A message published on a topic. */
    public record Message(String topic, byte[] payload, String client) {
    }

    static Packet read(InputStream in, int limit, MemoryBudget.Room memory) throws IOException {
        memory.holdOne(0);
        int h = in.read();
        if (h < 0) {
            throw new EOFException();
        }
        int n = 0;
        int mult = 1;
        for (int i = 0; ; i++) {
            if (i == 4) {
                throw new IOException("mqtt: malformed packet");
            }
            int b = in.read();
            if (b < 0) {
                throw new EOFException();
            }
            n += (b & 0x7f) * mult;
            if ((b & 0x80) == 0) {
                break;
            }
            mult *= LENGTH_BASE;
        }
        if (n > limit) {
            throw new IOException("mqtt: packet too large");
        }
        byte[] body = memory.read(in, n);
        if (body.length != n) {
            throw new EOFException();
        }
        return new Packet(h >> 4, h & 0x0f, body);
    }

    static byte[] encode(int kind, int flags, byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) {
            n += p.length;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(n + 5);
        out.write(kind << 4 | flags);
        int x = n;
        do {
            int b = x % LENGTH_BASE;
            x /= LENGTH_BASE;
            out.write(x > 0 ? b | 0x80 : b);
        } while (x > 0);
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    static byte[] str(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[2 + b.length];
        out[0] = (byte) (b.length >> 8);
        out[1] = (byte) b.length;
        System.arraycopy(b, 0, out, 2, b.length);
        return out;
    }

    static byte[] u16(int v) {
        return new byte[] {(byte) (v >> 8), (byte) v};
    }

    /** Reads fields from a packet body, failing on any short read. */
    static final class Reader {
        final byte[] b;
        int pos;

        Reader(byte[] b) {
            this.b = b;
        }

        int u16() throws IOException {
            if (b.length - pos < 2) {
                throw new IOException("mqtt: malformed packet");
            }
            int v = (b[pos] & 0xff) << 8 | b[pos + 1] & 0xff;
            pos += 2;
            return v;
        }

        int u8() throws IOException {
            if (pos >= b.length) {
                throw new IOException("mqtt: malformed packet");
            }
            return b[pos++] & 0xff;
        }

        byte[] bytes() throws IOException {
            int n = u16();
            if (b.length - pos < n) {
                throw new IOException("mqtt: malformed packet");
            }
            byte[] v = java.util.Arrays.copyOfRange(b, pos, pos + n);
            pos += n;
            return v;
        }

        String string() throws IOException {
            return new String(bytes(), StandardCharsets.UTF_8);
        }

        byte[] rest() {
            return java.util.Arrays.copyOfRange(b, pos, b.length);
        }

        boolean more() {
            return pos < b.length;
        }
    }

    static byte[] publish(String topic, byte[] payload) {
        return encode(PUBLISH, 0, str(topic), payload);
    }

    static boolean validTopic(String t) {
        return !t.isEmpty()
                && t.getBytes(StandardCharsets.UTF_8).length <= MAX_TOPIC_BYTES
                && t.indexOf('+') < 0
                && t.indexOf('#') < 0
                && t.indexOf('\0') < 0;
    }

    static boolean validFilter(String f) {
        if (f.isEmpty() || f.length() > MAX_TOPIC_BYTES || f.indexOf('\0') >= 0) {
            return false;
        }
        String[] levels = f.split("/", -1);
        for (int i = 0; i < levels.length; i++) {
            String l = levels[i];
            if (l.contains("#") && (!l.equals("#") || i != levels.length - 1) || l.contains("+") && !l.equals("+")) {
                return false;
            }
        }
        return true;
    }

    /** True when a topic matches a subscription filter with + and # wildcards. */
    public static boolean match(String filter, String topic) {
        if (topic.startsWith("$") && (filter.startsWith("+") || filter.startsWith("#"))) {
            return false;
        }
        String[] fl = filter.split("/", -1);
        String[] tl = topic.split("/", -1);
        for (int i = 0; i < fl.length; i++) {
            if (fl[i].equals("#")) {
                return true;
            }
            if (i >= tl.length || !fl[i].equals("+") && !fl[i].equals(tl[i])) {
                return false;
            }
        }
        return fl.length == tl.length;
    }
}
