package org.jtak.voice;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** A minimal protobuf reader and writer for Mumble control messages. */
final class Pb {
    private static final int MAX_FIELDS = 4096;
    private Pb() {
    }

    record Field(int num, int wire, long v, byte[] b) {
    }

    /** A parsed message as a flat list of fields in wire order. */
    static final class Msg {
        final List<Field> fields = new ArrayList<>();

        boolean has(int num) {
            for (Field f : fields) {
                if (f.num == num) {
                    return true;
                }
            }
            return false;
        }

        long uint(int num) {
            long v = 0;
            for (Field f : fields) {
                if (f.num == num && f.wire != 2) {
                    v = f.v;
                }
            }
            return v;
        }

        boolean bool(int num) {
            return uint(num) != 0;
        }

        byte[] bytes(int num) {
            byte[] b = null;
            for (Field f : fields) {
                if (f.num == num && f.wire == 2) {
                    b = f.b;
                }
            }
            return b;
        }

        String str(int num) {
            byte[] b = bytes(num);
            return b == null ? "" : new String(b, StandardCharsets.UTF_8);
        }

        /** Every value of a repeated integer field, packed or not. */
        List<Long> uints(int num) {
            List<Long> out = new ArrayList<>();
            for (Field f : fields) {
                if (f.num != num) {
                    continue;
                }
                if (f.wire == 2) {
                    int[] pos = {0};
                    while (pos[0] < f.b.length) {
                        long v = varint(f.b, pos);
                        if (pos[0] < 0) {
                            break;
                        }
                        out.add(v);
                    }
                    continue;
                }
                out.add(f.v);
            }
            return out;
        }

        List<byte[]> all(int num) {
            List<byte[]> out = new ArrayList<>();
            for (Field f : fields) {
                if (f.num == num && f.wire == 2) {
                    out.add(f.b);
                }
            }
            return out;
        }
    }

    /** Reads a varint at pos[0], advancing it, or sets pos[0] to -1 and returns -1 when the bytes run out. */
    static long varint(byte[] b, int[] pos) {
        long v = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (pos[0] < 0 || pos[0] >= b.length) {
                pos[0] = -1;
                return -1;
            }
            int x = b[pos[0]++] & 0xff;
            v |= (long) (x & 0x7f) << shift;
            if (x < 0x80) {
                return v;
            }
        }
        pos[0] = -1;
        return -1;
    }

    /** Parses a message, or returns null when it is malformed. */
    static Msg parse(byte[] b) {
        Msg m = new Msg();
        int[] pos = {0};
        while (pos[0] < b.length) {
            long key = varint(b, pos);
            if (pos[0] < 0) {
                return null;
            }
            int num = (int) (key >>> 3);
            int wire = (int) (key & 7);
            long v = 0;
            byte[] bytes = null;
            switch (wire) {
                case 0 -> {
                    v = varint(b, pos);
                    if (pos[0] < 0) {
                        return null;
                    }
                }
                case 1 -> {
                    if (pos[0] + 8 > b.length) {
                        return null;
                    }
                    for (int i = 7; i >= 0; i--) {
                        v = v << 8 | (b[pos[0] + i] & 0xff);
                    }
                    pos[0] += 8;
                }
                case 2 -> {
                    long len = varint(b, pos);
                    if (pos[0] < 0 || len < 0 || len > b.length - pos[0]) {
                        return null;
                    }
                    bytes = java.util.Arrays.copyOfRange(b, pos[0], pos[0] + (int) len);
                    pos[0] += (int) len;
                }
                case 5 -> {
                    if (pos[0] + 4 > b.length) {
                        return null;
                    }
                    for (int i = 3; i >= 0; i--) {
                        v = v << 8 | (b[pos[0] + i] & 0xff);
                    }
                    pos[0] += 4;
                }
                default -> {
                    return null;
                }
            }
            if (m.fields.size() < MAX_FIELDS) {
                m.fields.add(new Field(num, wire, v, bytes));
            }
        }
        return m;
    }

    /** Builds a message field by field. */
    static final class Buf {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        private void raw(long v) {
            while ((v & ~0x7fL) != 0) {
                out.write((int) (v & 0x7f) | 0x80);
                v >>>= 7;
            }
            out.write((int) v);
        }

        Buf uint(int num, long v) {
            raw((long) num << 3);
            raw(v);
            return this;
        }

        Buf bool(int num, boolean v) {
            return uint(num, v ? 1 : 0);
        }

        Buf bytes(int num, byte[] v) {
            raw((long) num << 3 | 2);
            raw(v.length);
            out.writeBytes(v);
            return this;
        }

        Buf str(int num, String v) {
            return bytes(num, v.getBytes(StandardCharsets.UTF_8));
        }

        byte[] toBytes() {
            return out.toByteArray();
        }
    }
}
