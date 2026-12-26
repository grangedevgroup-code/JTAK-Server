package org.jtak.pki;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/** ASN.1 DER encoder and a small decoder for certificate requests. */
public final class Der {
    // An object id stores its first two parts as one number, first times 40 plus second.
    private static final int OID_FIRST_ARC_FACTOR = 40;
    // Certificates write years 1950 to 2049 as UTCTime and other years as GeneralizedTime.
    private static final int UTC_TIME_FIRST_YEAR = 1950;
    private static final int UTC_TIME_END_YEAR = 2050;
    public static final int INTEGER = 0x02;
    public static final int BIT_STRING = 0x03;
    public static final int OCTET_STRING = 0x04;
    public static final int NULL = 0x05;
    public static final int OID = 0x06;
    public static final int UTC_TIME = 0x17;
    public static final int GENERALIZED_TIME = 0x18;
    public static final int SEQUENCE = 0x30;
    public static final int SET = 0x31;
    public static final int BOOLEAN = 0x01;

    private Der() {
    }

    public static byte[] tlv(int tag, byte[] value) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(value.length);
        o.write(tag);
        int n = value.length;
        if (n < 0x80) {
            o.write(n);
        } else if (n < 0x100) {
            o.write(0x81);
            o.write(n);
        } else if (n < 0x10000) {
            o.write(0x82);
            o.write(n >> 8);
            o.write(n);
        } else if (n < 0x1000000) {
            o.write(0x83);
            o.write(n >> 16);
            o.write(n >> 8);
            o.write(n);
        } else {
            o.write(0x84);
            o.write(n >>> 24);
            o.write(n >> 16);
            o.write(n >> 8);
            o.write(n);
        }
        o.writeBytes(value);
        return o.toByteArray();
    }

    public static byte[] seq(byte[]... parts) {
        return tlv(SEQUENCE, concat(parts));
    }

    public static byte[] set(byte[]... parts) {
        return tlv(SET, concat(parts));
    }

    public static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            if (p != null) {
                o.writeBytes(p);
            }
        }
        return o.toByteArray();
    }

    public static byte[] integer(BigInteger v) {
        return tlv(INTEGER, v.toByteArray());
    }

    public static byte[] integer(long v) {
        return integer(BigInteger.valueOf(v));
    }

    public static byte[] bool(boolean v) {
        return tlv(BOOLEAN, new byte[] {(byte) (v ? 0xff : 0)});
    }

    public static byte[] nul() {
        return new byte[] {NULL, 0};
    }

    public static byte[] octets(byte[] v) {
        return tlv(OCTET_STRING, v);
    }

    public static byte[] bits(byte[] v) {
        byte[] b = new byte[v.length + 1];
        System.arraycopy(v, 0, b, 1, v.length);
        return tlv(BIT_STRING, b);
    }

    /** Encodes a named bit list such as key usage, trimming trailing zero bits. */
    public static byte[] namedBits(int mask) {
        if (mask == 0) {
            return tlv(BIT_STRING, new byte[] {0});
        }
        int bytes = mask > 0xff ? 2 : 1;
        byte[] v = new byte[bytes];
        for (int bit = 0; bit < bytes * 8; bit++) {
            if ((mask & (1 << bit)) != 0) {
                v[bit / 8] |= (byte) (0x80 >> (bit % 8));
            }
        }
        int last = v[bytes - 1] & 0xff;
        int unused = Integer.numberOfTrailingZeros(last);
        byte[] b = new byte[bytes + 1];
        b[0] = (byte) unused;
        System.arraycopy(v, 0, b, 1, bytes);
        return tlv(BIT_STRING, b);
    }

    public static byte[] explicit(int n, byte[] inner) {
        return tlv(0xa0 | n, inner);
    }

    public static byte[] implicitPrimitive(int n, byte[] value) {
        return tlv(0x80 | n, value);
    }

    public static byte[] oid(String dotted) {
        String[] p = dotted.split("\\.");
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(Integer.parseInt(p[0]) * OID_FIRST_ARC_FACTOR + Integer.parseInt(p[1]));
        for (int k = 2; k < p.length; k++) {
            long v = Long.parseLong(p[k]);
            byte[] tmp = new byte[10];
            int n = 0;
            do {
                tmp[n++] = (byte) (v & 0x7f);
                v >>>= 7;
            } while (v != 0);
            for (int j = n - 1; j >= 0; j--) {
                o.write(tmp[j] | (j > 0 ? 0x80 : 0));
            }
        }
        return tlv(OID, o.toByteArray());
    }

    public static byte[] time(Instant t) {
        int year = t.atZone(ZoneOffset.UTC).getYear();
        if (year >= UTC_TIME_FIRST_YEAR && year < UTC_TIME_END_YEAR) {
            String s = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC).format(t);
            return tlv(UTC_TIME, s.getBytes(StandardCharsets.US_ASCII));
        }
        String s = DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'").withZone(ZoneOffset.UTC).format(t);
        return tlv(GENERALIZED_TIME, s.getBytes(StandardCharsets.US_ASCII));
    }

    /** One decoded element. */
    public record Node(int tag, byte[] buf, int start, int valueStart, int end) {
        public byte[] value() {
            return java.util.Arrays.copyOfRange(buf, valueStart, end);
        }

        public byte[] encoded() {
            return java.util.Arrays.copyOfRange(buf, start, end);
        }

        public List<Node> children() {
            List<Node> out = new ArrayList<>();
            int p = valueStart;
            while (p < end) {
                Node c = read(buf, p, end);
                out.add(c);
                p = c.end;
            }
            return out;
        }

        /** One of the parts inside this one, which has to be there. */
        public Node child(int index) {
            List<Node> parts = children();
            if (index >= parts.size()) {
                throw new DerException("a part is missing");
            }
            return parts.get(index);
        }

        public String oidString() {
            StringBuilder b = new StringBuilder();
            long acc = 0;
            for (byte part : value()) {
                acc = (acc << 7) | (part & 0x7f);
                if ((part & 0x80) == 0) {
                    b.append(b.isEmpty() ? firstTwoParts(acc) : "." + acc);
                    acc = 0;
                }
            }
            return b.toString();
        }
    }

    // The first part of an object id is at most 2, so whatever is left belongs to the second.
    private static String firstTwoParts(long number) {
        long first = Math.min(number / OID_FIRST_ARC_FACTOR, 2);
        return first + "." + (number - first * OID_FIRST_ARC_FACTOR);
    }

    /** Thrown on malformed DER. */
    public static final class DerException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public DerException(String msg) {
            super(msg);
        }
    }

    public static Node read(byte[] b) {
        Node n = read(b, 0, b.length);
        if (n.end != b.length) {
            throw new DerException("trailing data after DER element");
        }
        return n;
    }

    public static Node read(byte[] b, int p, int limit) {
        if (p + 2 > limit) {
            throw new DerException("truncated DER");
        }
        int tag = b[p] & 0xff;
        if ((tag & 0x1f) == 0x1f) {
            throw new DerException("high tag numbers are not supported");
        }
        int lb = b[p + 1] & 0xff;
        int q = p + 2;
        long len;
        if (lb < 0x80) {
            len = lb;
        } else {
            int n = lb & 0x7f;
            if (n == 0 || n > 4 || q + n > limit) {
                throw new DerException("bad DER length");
            }
            len = 0;
            for (int k = 0; k < n; k++) {
                len = (len << 8) | (b[q++] & 0xff);
            }
        }
        if (len > limit - q) {
            throw new DerException("DER length past end");
        }
        return new Node(tag, b, p, q, q + (int) len);
    }
}
