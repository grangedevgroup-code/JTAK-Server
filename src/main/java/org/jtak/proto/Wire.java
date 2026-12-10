package org.jtak.proto;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** Protocol Buffers wire format reader and writer. */
public final class Wire {
    public static final int VARINT = 0;
    public static final int FIXED64 = 1;
    public static final int BYTES = 2;
    public static final int FIXED32 = 5;

    private Wire() {
    }

    /** Thrown when a message is not valid protobuf. */
    public static final class WireException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public WireException(String msg) {
            super(msg);
        }
    }

    /** Sequential reader over one encoded message. */
    public static final class Reader {
        private final byte[] b;
        private int i;
        private final int end;
        public int field;
        public int wireType;

        public Reader(byte[] b) {
            this(b, 0, b.length);
        }

        public Reader(byte[] b, int off, int len) {
            this.b = b;
            this.i = off;
            this.end = off + len;
        }

        /** Advances to the next field and returns false at the end of the message. */
        public boolean next() {
            if (i >= end) {
                return false;
            }
            long key = varint();
            field = (int) (key >>> 3);
            wireType = (int) (key & 7);
            if (field <= 0) {
                throw new WireException("bad field number");
            }
            return true;
        }

        public long varint() {
            long v = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                if (i >= end) {
                    throw new WireException("truncated varint");
                }
                int x = b[i++] & 0xff;
                v |= (long) (x & 0x7f) << shift;
                if ((x & 0x80) == 0) {
                    return v;
                }
            }
            throw new WireException("varint too long");
        }

        public double fixed64Double() {
            return Double.longBitsToDouble(fixed64());
        }

        public long fixed64() {
            if (end - i < 8) {
                throw new WireException("truncated fixed64");
            }
            long v = 0;
            for (int k = 0; k < 8; k++) {
                v |= (long) (b[i++] & 0xff) << (8 * k);
            }
            return v;
        }

        public int fixed32() {
            if (end - i < 4) {
                throw new WireException("truncated fixed32");
            }
            int v = 0;
            for (int k = 0; k < 4; k++) {
                v |= (b[i++] & 0xff) << (8 * k);
            }
            return v;
        }

        public byte[] bytes() {
            long n = varint();
            if (n < 0 || n > end - i) {
                throw new WireException("truncated length-delimited field");
            }
            byte[] out = java.util.Arrays.copyOfRange(b, i, i + (int) n);
            i += (int) n;
            return out;
        }

        public String string() {
            return new String(bytes(), StandardCharsets.UTF_8);
        }

        public Reader sub() {
            long n = varint();
            if (n < 0 || n > end - i) {
                throw new WireException("truncated sub-message");
            }
            Reader r = new Reader(b, i, (int) n);
            i += (int) n;
            return r;
        }

        public double dbl() {
            if (wireType == FIXED64) {
                return fixed64Double();
            }
            if (wireType == FIXED32) {
                return Float.intBitsToFloat(fixed32());
            }
            skip();
            return 0;
        }

        public void skip() {
            switch (wireType) {
                case VARINT -> varint();
                case FIXED64 -> fixed64();
                case BYTES -> bytes();
                case FIXED32 -> fixed32();
                default -> throw new WireException("unsupported wire type " + wireType);
            }
        }
    }

    /** Appending writer. */
    public static final class Writer {
        private static final int START_BYTES = 256;
        private final ByteArrayOutputStream o = new ByteArrayOutputStream(START_BYTES);

        public Writer varintRaw(long v) {
            while ((v & ~0x7fL) != 0) {
                o.write((int) ((v & 0x7f) | 0x80));
                v >>>= 7;
            }
            o.write((int) v);
            return this;
        }

        private void key(int field, int type) {
            varintRaw(((long) field << 3) | type);
        }

        public Writer uint(int field, long v) {
            if (v != 0) {
                key(field, VARINT);
                varintRaw(v);
            }
            return this;
        }

        public Writer dbl(int field, double v) {
            if (v != 0 || Double.doubleToRawLongBits(v) != 0) {
                key(field, FIXED64);
                long bits = Double.doubleToRawLongBits(v);
                for (int k = 0; k < 8; k++) {
                    o.write((int) (bits >>> (8 * k)) & 0xff);
                }
            }
            return this;
        }

        public Writer str(int field, String v) {
            if (v != null && !v.isEmpty()) {
                bytes(field, v.getBytes(StandardCharsets.UTF_8));
            }
            return this;
        }

        public Writer bytes(int field, byte[] v) {
            key(field, BYTES);
            varintRaw(v.length);
            o.writeBytes(v);
            return this;
        }

        /** Writes a sub-message unless it is empty. */
        public Writer msg(int field, Writer sub) {
            if (sub != null && sub.size() > 0) {
                bytes(field, sub.toByteArray());
            }
            return this;
        }

        public int size() {
            return o.size();
        }

        public byte[] toByteArray() {
            return o.toByteArray();
        }
    }

    public static byte[] varintBytes(long v) {
        return new Writer().varintRaw(v).toByteArray();
    }
}
