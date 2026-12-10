package org.jtak.http2;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** HPACK header compression from RFC 7541, decoding everything and encoding plain literals. */
public final class Hpack {
    // The Huffman code covers 256 byte values and an end-of-string symbol, which fits in a trie of under 600 nodes.
    private static final int HUFFMAN_SYMBOLS = 257;
    private static final int END_OF_STRING = 256;
    private static final int TRIE_NODES = 600;
    // Integers past 2 to the 28th are rejected, which is 21 bits of continuation after the prefix.
    private static final int MAX_INTEGER_SHIFT = 21;
    private Hpack() {
    }

    /** One header field. */
    public record Field(String name, String value) {
    }

    /** Thrown when a header block cannot be decoded. */
    public static final class HpackException extends Exception {
        HpackException(String message) {
            super(message);
        }
    }

    private static final int[] CODES = {
            0x1ff8, 0x7fffd8, 0xfffffe2, 0xfffffe3, 0xfffffe4, 0xfffffe5, 0xfffffe6, 0xfffffe7,
            0xfffffe8, 0xffffea, 0x3ffffffc, 0xfffffe9, 0xfffffea, 0x3ffffffd, 0xfffffeb, 0xfffffec,
            0xfffffed, 0xfffffee, 0xfffffef, 0xffffff0, 0xffffff1, 0xffffff2, 0x3ffffffe, 0xffffff3,
            0xffffff4, 0xffffff5, 0xffffff6, 0xffffff7, 0xffffff8, 0xffffff9, 0xffffffa, 0xffffffb,
            0x14, 0x3f8, 0x3f9, 0xffa, 0x1ff9, 0x15, 0xf8, 0x7fa,
            0x3fa, 0x3fb, 0xf9, 0x7fb, 0xfa, 0x16, 0x17, 0x18,
            0x0, 0x1, 0x2, 0x19, 0x1a, 0x1b, 0x1c, 0x1d,
            0x1e, 0x1f, 0x5c, 0xfb, 0x7ffc, 0x20, 0xffb, 0x3fc,
            0x1ffa, 0x21, 0x5d, 0x5e, 0x5f, 0x60, 0x61, 0x62,
            0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a,
            0x6b, 0x6c, 0x6d, 0x6e, 0x6f, 0x70, 0x71, 0x72,
            0xfc, 0x73, 0xfd, 0x1ffb, 0x7fff0, 0x1ffc, 0x3ffc, 0x22,
            0x7ffd, 0x3, 0x23, 0x4, 0x24, 0x5, 0x25, 0x26,
            0x27, 0x6, 0x74, 0x75, 0x28, 0x29, 0x2a, 0x7,
            0x2b, 0x76, 0x2c, 0x8, 0x9, 0x2d, 0x77, 0x78,
            0x79, 0x7a, 0x7b, 0x7ffe, 0x7fc, 0x3ffd, 0x1ffd, 0xffffffc,
            0xfffe6, 0x3fffd2, 0xfffe7, 0xfffe8, 0x3fffd3, 0x3fffd4, 0x3fffd5, 0x7fffd9,
            0x3fffd6, 0x7fffda, 0x7fffdb, 0x7fffdc, 0x7fffdd, 0x7fffde, 0xffffeb, 0x7fffdf,
            0xffffec, 0xffffed, 0x3fffd7, 0x7fffe0, 0xffffee, 0x7fffe1, 0x7fffe2, 0x7fffe3,
            0x7fffe4, 0x1fffdc, 0x3fffd8, 0x7fffe5, 0x3fffd9, 0x7fffe6, 0x7fffe7, 0xffffef,
            0x3fffda, 0x1fffdd, 0xfffe9, 0x3fffdb, 0x3fffdc, 0x7fffe8, 0x7fffe9, 0x1fffde,
            0x7fffea, 0x3fffdd, 0x3fffde, 0xfffff0, 0x1fffdf, 0x3fffdf, 0x7fffeb, 0x7fffec,
            0x1fffe0, 0x1fffe1, 0x3fffe0, 0x1fffe2, 0x7fffed, 0x3fffe1, 0x7fffee, 0x7fffef,
            0xfffea, 0x3fffe2, 0x3fffe3, 0x3fffe4, 0x7ffff0, 0x3fffe5, 0x3fffe6, 0x7ffff1,
            0x3ffffe0, 0x3ffffe1, 0xfffeb, 0x7fff1, 0x3fffe7, 0x7ffff2, 0x3fffe8, 0x1ffffec,
            0x3ffffe2, 0x3ffffe3, 0x3ffffe4, 0x7ffffde, 0x7ffffdf, 0x3ffffe5, 0xfffff1, 0x1ffffed,
            0x7fff2, 0x1fffe3, 0x3ffffe6, 0x7ffffe0, 0x7ffffe1, 0x3ffffe7, 0x7ffffe2, 0xfffff2,
            0x1fffe4, 0x1fffe5, 0x3ffffe8, 0x3ffffe9, 0xffffffd, 0x7ffffe3, 0x7ffffe4, 0x7ffffe5,
            0xfffec, 0xfffff3, 0xfffed, 0x1fffe6, 0x3fffe9, 0x1fffe7, 0x1fffe8, 0x7ffff3,
            0x3fffea, 0x3fffeb, 0x1ffffee, 0x1ffffef, 0xfffff4, 0xfffff5, 0x3ffffea, 0x7ffff4,
            0x3ffffeb, 0x7ffffe6, 0x3ffffec, 0x3ffffed, 0x7ffffe7, 0x7ffffe8, 0x7ffffe9, 0x7ffffea,
            0x7ffffeb, 0xffffffe, 0x7ffffec, 0x7ffffed, 0x7ffffee, 0x7ffffef, 0x7fffff0, 0x3ffffee,
            0x3fffffff,
    };
    private static final byte[] LENGTHS = {
            13, 23, 28, 28, 28, 28, 28, 28, 28, 24, 30, 28, 28, 30, 28, 28,
            28, 28, 28, 28, 28, 28, 30, 28, 28, 28, 28, 28, 28, 28, 28, 28,
            6, 10, 10, 12, 13, 6, 8, 11, 10, 10, 8, 11, 8, 6, 6, 6,
            5, 5, 5, 6, 6, 6, 6, 6, 6, 6, 7, 8, 15, 6, 12, 10,
            13, 6, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7,
            7, 7, 7, 7, 7, 7, 7, 7, 8, 7, 8, 13, 19, 13, 14, 6,
            15, 5, 6, 5, 6, 5, 6, 6, 6, 5, 7, 7, 6, 6, 6, 5,
            6, 7, 6, 5, 5, 6, 7, 7, 7, 7, 7, 15, 11, 14, 13, 28,
            20, 22, 20, 20, 22, 22, 22, 23, 22, 23, 23, 23, 23, 23, 24, 23,
            24, 24, 22, 23, 24, 23, 23, 23, 23, 21, 22, 23, 22, 23, 23, 24,
            22, 21, 20, 22, 22, 23, 23, 21, 23, 22, 22, 24, 21, 22, 23, 23,
            21, 21, 22, 21, 23, 22, 23, 23, 20, 22, 22, 22, 23, 22, 22, 23,
            26, 26, 20, 19, 22, 23, 22, 25, 26, 26, 26, 27, 27, 26, 24, 25,
            19, 21, 26, 27, 27, 26, 27, 24, 21, 21, 26, 26, 28, 27, 27, 27,
            20, 24, 20, 21, 22, 21, 21, 23, 22, 22, 25, 25, 24, 24, 26, 23,
            26, 27, 26, 26, 27, 27, 27, 27, 27, 28, 27, 27, 27, 27, 27, 26,
            30,
    };
    private static final String[][] STATIC = {
            {":authority", ""},
            {":method", "GET"},
            {":method", "POST"},
            {":path", "/"},
            {":path", "/index.html"},
            {":scheme", "http"},
            {":scheme", "https"},
            {":status", "200"},
            {":status", "204"},
            {":status", "206"},
            {":status", "304"},
            {":status", "400"},
            {":status", "404"},
            {":status", "500"},
            {"accept-charset", ""},
            {"accept-encoding", "gzip, deflate"},
            {"accept-language", ""},
            {"accept-ranges", ""},
            {"accept", ""},
            {"access-control-allow-origin", ""},
            {"age", ""},
            {"allow", ""},
            {"authorization", ""},
            {"cache-control", ""},
            {"content-disposition", ""},
            {"content-encoding", ""},
            {"content-language", ""},
            {"content-length", ""},
            {"content-location", ""},
            {"content-range", ""},
            {"content-type", ""},
            {"cookie", ""},
            {"date", ""},
            {"etag", ""},
            {"expect", ""},
            {"expires", ""},
            {"from", ""},
            {"host", ""},
            {"if-match", ""},
            {"if-modified-since", ""},
            {"if-none-match", ""},
            {"if-range", ""},
            {"if-unmodified-since", ""},
            {"last-modified", ""},
            {"link", ""},
            {"location", ""},
            {"max-forwards", ""},
            {"proxy-authenticate", ""},
            {"proxy-authorization", ""},
            {"range", ""},
            {"referer", ""},
            {"refresh", ""},
            {"retry-after", ""},
            {"server", ""},
            {"set-cookie", ""},
            {"strict-transport-security", ""},
            {"transfer-encoding", ""},
            {"user-agent", ""},
            {"vary", ""},
            {"via", ""},
            {"www-authenticate", ""},
    };

    private static final int[] TREE = buildTree();

    /** A binary trie over the Huffman codes, two ints per node, leaves stored as minus symbol minus one. */
    private static int[] buildTree() {
        int[] tree = new int[2 * TRIE_NODES];
        int next = 1;
        for (int sym = 0; sym < HUFFMAN_SYMBOLS; sym++) {
            int code = CODES[sym];
            int len = LENGTHS[sym];
            int node = 0;
            for (int i = len - 1; i >= 0; i--) {
                int bit = (code >>> i) & 1;
                int slot = node * 2 + bit;
                if (i == 0) {
                    tree[slot] = -sym - 1;
                } else {
                    if (tree[slot] == 0) {
                        tree[slot] = next++;
                    }
                    node = tree[slot];
                }
            }
        }
        return tree;
    }

    static String huffmanDecode(byte[] b, int off, int len) throws HpackException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(len * 2);
        int node = 0;
        int depth = 0;
        boolean allOnes = true;
        for (int i = off; i < off + len; i++) {
            for (int s = 7; s >= 0; s--) {
                int bit = (b[i] >>> s) & 1;
                int v = TREE[node * 2 + bit];
                depth++;
                allOnes &= bit == 1;
                if (v < 0) {
                    int sym = -v - 1;
                    if (sym == END_OF_STRING) {
                        throw new HpackException("Huffman string contains EOS");
                    }
                    out.write(sym);
                    node = 0;
                    depth = 0;
                    allOnes = true;
                } else if (v == 0) {
                    throw new HpackException("bad Huffman code");
                } else {
                    node = v;
                }
            }
        }
        if (depth > 7 || !allOnes) {
            throw new HpackException("bad Huffman padding");
        }
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    /** Decodes header blocks for one connection, keeping its dynamic table. */
    public static final class Decoder {
        private final List<Field> dynamic = new ArrayList<>();
        private int size;
        private int maxSize;
        private final int limit;
        private final int maxListBytes;
        private byte[] b;
        private int pos;
        private int end;

        public Decoder(int limit, int maxListBytes) {
            this.limit = limit;
            this.maxListBytes = maxListBytes;
            this.maxSize = limit;
        }

        public List<Field> decode(byte[] block) throws HpackException {
            b = block;
            pos = 0;
            end = block.length;
            List<Field> out = new ArrayList<>();
            int total = 0;
            boolean fieldSeen = false;
            while (pos < end) {
                int first = b[pos] & 0xff;
                Field f;
                if ((first & 0x80) != 0) {
                    f = entry(integer(7));
                } else if ((first & 0xc0) == 0x40) {
                    f = literal(6);
                    add(f);
                } else if ((first & 0xe0) == 0x20) {
                    if (fieldSeen) {
                        throw new HpackException("table size update after a header field");
                    }
                    int n = integer(5);
                    if (n > limit) {
                        throw new HpackException("table size update above the limit");
                    }
                    maxSize = n;
                    evict();
                    continue;
                } else {
                    f = literal(4);
                }
                fieldSeen = true;
                total += f.name.length() + f.value.length() + 32;
                if (total > maxListBytes) {
                    throw new HpackException("header list too large");
                }
                out.add(f);
            }
            return out;
        }

        private Field literal(int prefix) throws HpackException {
            int idx = integer(prefix);
            String name = idx == 0 ? string() : entry(idx).name;
            return new Field(name, string());
        }

        private Field entry(int idx) throws HpackException {
            if (idx <= 0) {
                throw new HpackException("index 0");
            }
            if (idx <= STATIC.length) {
                return new Field(STATIC[idx - 1][0], STATIC[idx - 1][1]);
            }
            int d = idx - STATIC.length - 1;
            if (d >= dynamic.size()) {
                throw new HpackException("index past the dynamic table");
            }
            return dynamic.get(d);
        }

        private void add(Field f) {
            int s = f.name.length() + f.value.length() + 32;
            if (s > maxSize) {
                dynamic.clear();
                size = 0;
                return;
            }
            dynamic.addFirst(f);
            size += s;
            evict();
        }

        private void evict() {
            while (size > maxSize && !dynamic.isEmpty()) {
                Field f = dynamic.removeLast();
                size -= f.name.length() + f.value.length() + 32;
            }
        }

        private int integer(int prefix) throws HpackException {
            int mask = (1 << prefix) - 1;
            int v = b[pos++] & mask;
            if (v < mask) {
                return v;
            }
            int shift = 0;
            while (true) {
                if (pos >= end) {
                    throw new HpackException("truncated integer");
                }
                int c = b[pos++] & 0xff;
                if (shift > MAX_INTEGER_SHIFT) {
                    throw new HpackException("integer too large");
                }
                v += (c & 0x7f) << shift;
                shift += 7;
                if ((c & 0x80) == 0) {
                    return v;
                }
            }
        }

        private String string() throws HpackException {
            if (pos >= end) {
                throw new HpackException("truncated string");
            }
            boolean huff = (b[pos] & 0x80) != 0;
            int len = integer(7);
            if (len < 0 || len > end - pos) {
                throw new HpackException("string past the end of the block");
            }
            String s = huff ? huffmanDecode(b, pos, len) : new String(b, pos, len, StandardCharsets.ISO_8859_1);
            pos += len;
            return s;
        }
    }

    /** Encodes a header list as literals that never touch the peer's dynamic table. */
    public static byte[] encode(List<Field> fields) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Field f : fields) {
            int exact = 0;
            int named = 0;
            for (int i = 0; i < STATIC.length; i++) {
                if (STATIC[i][0].equals(f.name)) {
                    if (named == 0) {
                        named = i + 1;
                    }
                    if (STATIC[i][1].equals(f.value)) {
                        exact = i + 1;
                        break;
                    }
                }
            }
            if (exact > 0) {
                integer(out, 0x80, 7, exact);
                continue;
            }
            integer(out, 0x00, 4, named);
            if (named == 0) {
                string(out, f.name);
            }
            string(out, f.value);
        }
        return out.toByteArray();
    }

    private static void string(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.ISO_8859_1);
        integer(out, 0x00, 7, b.length);
        out.writeBytes(b);
    }

    private static void integer(ByteArrayOutputStream out, int flags, int prefix, int v) {
        int mask = (1 << prefix) - 1;
        if (v < mask) {
            out.write(flags | v);
            return;
        }
        out.write(flags | mask);
        v -= mask;
        while (v >= 0x80) {
            out.write((v & 0x7f) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }
}
