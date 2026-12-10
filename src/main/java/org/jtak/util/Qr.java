package org.jtak.util;

import java.nio.charset.StandardCharsets;

/** A QR code encoder for byte-mode text at error correction level M, versions 1 to 40. */
public final class Qr {
    private static final int[] ECC_PER_BLOCK = {
        10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26,
        26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28};
    private static final int[] BLOCKS = {
        1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16,
        17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49};
    private static final int FORMAT_LEVEL_M = 0;

    private final int version;
    private final int size;
    private final boolean[][] dark;
    private final boolean[][] reserved;

    // A version 1 code is 21 modules wide and each version adds 4.
    private static final int VERSION_1_SIZE_MODULES = 21;
    private static final int SIZE_STEP_MODULES = 4;
    private static final int MAX_VERSION = 40;
    // The most bytes a version 40 code holds at the low error correction level.
    private static final int MAX_BYTES = 2953;
    private static final int DEFLATE_BUFFER_BYTES = 8192;
    // Byte mode starts with a 4-bit mode marker and a length of 8 bits, or 16 bits from version 10.
    private static final int MODE_BITS = 4;
    private static final int SHORT_LENGTH_BITS = 8;
    private static final int LONG_LENGTH_BITS = 16;
    private static final int LONG_LENGTH_FROM_VERSION = 10;
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};
    // The PNG header holds width and height as four-byte numbers and five one-byte settings.
    private static final int PNG_HEADER_BYTES = 13;

    private Qr(int version) {
        this.version = version;
        this.size = VERSION_1_SIZE_MODULES + (version - 1) * SIZE_STEP_MODULES;
        this.dark = new boolean[size][size];
        this.reserved = new boolean[size][size];
    }

    /** Encodes UTF-8 text into the smallest QR code that holds it. */
    public static Qr encode(String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_BYTES) {
            throw new IllegalArgumentException("too much text for a QR code");
        }
        for (int v = 1; v <= MAX_VERSION; v++) {
            int capacityBits = dataCodewords(v) * Byte.SIZE;
            int lengthBits = v < LONG_LENGTH_FROM_VERSION ? SHORT_LENGTH_BITS : LONG_LENGTH_BITS;
            int needBits = MODE_BITS + lengthBits + data.length * Byte.SIZE;
            if (needBits <= capacityBits) {
                Qr q = new Qr(v);
                q.build(data);
                return q;
            }
        }
        throw new IllegalArgumentException("text is too long for a QR code");
    }

    public int size() {
        return size;
    }

    public int version() {
        return version;
    }

    /** True when the module at column x and row y is dark. */
    public boolean get(int x, int y) {
        return x >= 0 && y >= 0 && x < size && y < size && dark[y][x];
    }

    /** Renders the code as an SVG with a four-module quiet zone. */
    public String svg() {
        int full = size + 8;
        StringBuilder sb = new StringBuilder();
        sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 ").append(full).append(' ').append(full)
                .append("\" shape-rendering=\"crispEdges\"><rect width=\"100%\" height=\"100%\" fill=\"#fff\"/><path fill=\"#000\" d=\"");
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (dark[y][x]) {
                    sb.append('M').append(x + 4).append(',').append(y + 4).append("h1v1h-1z");
                }
            }
        }
        return sb.append("\"/></svg>").toString();
    }

    /** Renders the code as a black and white PNG with the given module size and quiet zone in modules. */
    public byte[] png(int scale, int quiet) {
        int px = (size + 2 * quiet) * scale;
        int rowBytes = (px + 7) / 8;
        java.io.ByteArrayOutputStream raw = new java.io.ByteArrayOutputStream();
        for (int y = 0; y < px; y++) {
            raw.write(0);
            byte[] row = new byte[rowBytes];
            int my = y / scale - quiet;
            for (int x = 0; x < px; x++) {
                int mx = x / scale - quiet;
                boolean black = my >= 0 && my < size && mx >= 0 && mx < size && dark[my][mx];
                if (!black) {
                    row[x >> 3] |= (byte) (0x80 >>> (x & 7));
                }
            }
            raw.writeBytes(row);
        }
        java.util.zip.Deflater d = new java.util.zip.Deflater(9);
        d.setInput(raw.toByteArray());
        d.finish();
        java.io.ByteArrayOutputStream z = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[DEFLATE_BUFFER_BYTES];
        while (!d.finished()) {
            z.write(buf, 0, d.deflate(buf));
        }
        d.end();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.writeBytes(PNG_SIGNATURE);
        java.nio.ByteBuffer ihdr = java.nio.ByteBuffer.allocate(PNG_HEADER_BYTES).putInt(px).putInt(px);
        ihdr.put((byte) 1).put((byte) 0).put((byte) 0).put((byte) 0).put((byte) 0);
        chunk(out, "IHDR", ihdr.array());
        chunk(out, "IDAT", z.toByteArray());
        chunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void chunk(java.io.ByteArrayOutputStream out, String type, byte[] data) {
        byte[] t = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        out.writeBytes(java.nio.ByteBuffer.allocate(4).putInt(data.length).array());
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(t);
        crc.update(data);
        out.writeBytes(t);
        out.writeBytes(data);
        out.writeBytes(java.nio.ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
    }

    /** Renders the code with Unicode half blocks so one text row shows two module rows. */
    public String terminal() {
        StringBuilder sb = new StringBuilder();
        for (int y = -4; y < size + 4; y += 2) {
            for (int x = -4; x < size + 4; x++) {
                boolean top = get(x, y);
                boolean bottom = get(x, y + 1);
                sb.append(halfBlock(top, bottom));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    // Counts the modules left for data in a version, using the QR standard's formula.
    @SuppressWarnings("checkstyle:magicnumber")
    private static int rawModules(int v) {
        int n = (16 * v + 128) * v + 64;
        if (v >= 2) {
            int align = v / 7 + 2;
            n -= (25 * align - 10) * align - 55;
            if (v >= 7) {
                n -= 36;
            }
        }
        return n;
    }

    private static int dataCodewords(int v) {
        return rawModules(v) / 8 - ECC_PER_BLOCK[v - 1] * BLOCKS[v - 1];
    }

    private void build(byte[] data) {
        drawFunctionPatterns();
        byte[] codewords = addErrorCorrection(packData(data));
        placeData(codewords);
        int best = 0;
        long bestPenalty = Long.MAX_VALUE;
        for (int m = 0; m < 8; m++) {
            applyMask(m);
            drawFormat(m);
            long p = penalty();
            if (p < bestPenalty) {
                bestPenalty = p;
                best = m;
            }
            applyMask(m);
        }
        applyMask(best);
        drawFormat(best);
    }

    private byte[] packData(byte[] data) {
        int capacity = dataCodewords(version);
        BitWriter w = new BitWriter(capacity * 8);
        w.put(0b0100, 4);
        w.put(data.length, version < 10 ? 8 : 16);
        for (byte b : data) {
            w.put(b & 0xff, 8);
        }
        w.put(0, Math.min(4, capacity * 8 - w.length));
        w.put(0, (8 - w.length % 8) % 8);
        for (int pad = 0xEC; w.length < capacity * 8; pad ^= 0xEC ^ 0x11) {
            w.put(pad, 8);
        }
        return w.bytes();
    }

    private byte[] addErrorCorrection(byte[] data) {
        int blocks = BLOCKS[version - 1];
        int ecc = ECC_PER_BLOCK[version - 1];
        int total = rawModules(version) / 8;
        int shortBlocks = blocks - total % blocks;
        int shortLen = total / blocks;
        byte[] generator = generator(ecc);
        byte[][] parts = new byte[blocks][];
        int pos = 0;
        for (int b = 0; b < blocks; b++) {
            int dataLen = shortLen - ecc + (b < shortBlocks ? 0 : 1);
            byte[] block = new byte[dataLen + ecc];
            System.arraycopy(data, pos, block, 0, dataLen);
            pos += dataLen;
            byte[] rem = remainder(block, dataLen, generator);
            System.arraycopy(rem, 0, block, dataLen, ecc);
            parts[b] = block;
        }
        byte[] out = new byte[total];
        int k = 0;
        for (int i = 0; i <= shortLen; i++) {
            for (int b = 0; b < blocks; b++) {
                int dataLen = parts[b].length - ecc;
                if (i < dataLen) {
                    out[k++] = parts[b][i];
                }
            }
        }
        for (int i = 0; i < ecc; i++) {
            for (int b = 0; b < blocks; b++) {
                out[k++] = parts[b][parts[b].length - ecc + i];
            }
        }
        return out;
    }

    private static int gfMul(int a, int b) {
        int r = 0;
        for (int i = 7; i >= 0; i--) {
            r = (r << 1) ^ ((r >>> 7) * 0x11D);
            r ^= ((b >>> i) & 1) * a;
        }
        return r & 0xff;
    }

    private static byte[] generator(int degree) {
        int[] g = new int[degree];
        g[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) {
                g[j] = gfMul(g[j], root);
                if (j + 1 < degree) {
                    g[j] ^= g[j + 1];
                }
            }
            root = gfMul(root, 2);
        }
        byte[] out = new byte[degree];
        for (int i = 0; i < degree; i++) {
            out[i] = (byte) g[i];
        }
        return out;
    }

    private static byte[] remainder(byte[] block, int dataLen, byte[] generator) {
        int n = generator.length;
        int[] r = new int[n];
        for (int i = 0; i < dataLen; i++) {
            int factor = (block[i] & 0xff) ^ r[0];
            System.arraycopy(r, 1, r, 0, n - 1);
            r[n - 1] = 0;
            for (int j = 0; j < n; j++) {
                r[j] ^= gfMul(generator[j] & 0xff, factor);
            }
        }
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) r[i];
        }
        return out;
    }

    private void set(int x, int y, boolean on) {
        dark[y][x] = on;
        reserved[y][x] = true;
    }

    private void drawFunctionPatterns() {
        for (int i = 0; i < size; i++) {
            set(6, i, i % 2 == 0);
            set(i, 6, i % 2 == 0);
        }
        drawFinder(3, 3);
        drawFinder(size - 4, 3);
        drawFinder(3, size - 4);
        int[] align = alignmentPositions();
        for (int i = 0; i < align.length; i++) {
            for (int j = 0; j < align.length; j++) {
                boolean corner =
                        (i == 0 && j == 0)
                                || (i == 0 && j == align.length - 1)
                                || (i == align.length - 1 && j == 0);
                if (!corner) {
                    drawAlignment(align[i], align[j]);
                }
            }
        }
        drawFormat(0);
        drawVersion();
    }

    private void drawFinder(int cx, int cy) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int x = cx + dx;
                int y = cy + dy;
                if (x >= 0 && y >= 0 && x < size && y < size) {
                    int d = Math.max(Math.abs(dx), Math.abs(dy));
                    set(x, y, d != 2 && d != 4);
                }
            }
        }
    }

    private void drawAlignment(int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                set(cx + dx, cy + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
            }
        }
    }

    // Places the alignment patterns where the QR standard puts them for this version.
    @SuppressWarnings("checkstyle:magicnumber")
    private int[] alignmentPositions() {
        if (version == 1) {
            return new int[0];
        }
        int count = version / 7 + 2;
        int step = version == 32 ? 26 : (version * 4 + count * 2 + 1) / (count * 2 - 2) * 2;
        int[] out = new int[count];
        out[0] = 6;
        for (int i = count - 1, pos = size - 7; i >= 1; i--, pos -= step) {
            out[i] = pos;
        }
        return out;
    }

    // Writes the format bits into the module positions the QR standard reserves for them.
    @SuppressWarnings("checkstyle:magicnumber")
    private void drawFormat(int mask) {
        int data = FORMAT_LEVEL_M << 3 | mask;
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        }
        int bits = (data << 10 | rem) ^ 0x5412;
        for (int i = 0; i <= 5; i++) {
            set(8, i, bit(bits, i));
        }
        set(8, 7, bit(bits, 6));
        set(8, 8, bit(bits, 7));
        set(7, 8, bit(bits, 8));
        for (int i = 9; i < 15; i++) {
            set(14 - i, 8, bit(bits, i));
        }
        for (int i = 0; i < 8; i++) {
            set(size - 1 - i, 8, bit(bits, i));
        }
        for (int i = 8; i < 15; i++) {
            set(8, size - 15 + i, bit(bits, i));
        }
        set(8, size - 8, true);
    }

    // Writes the version bits into the module positions the QR standard reserves for them.
    @SuppressWarnings("checkstyle:magicnumber")
    private void drawVersion() {
        if (version < 7) {
            return;
        }
        int rem = version;
        for (int i = 0; i < 12; i++) {
            rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
        }
        int bits = version << 12 | rem;
        for (int i = 0; i < 18; i++) {
            int a = size - 11 + i % 3;
            int b = i / 3;
            set(a, b, bit(bits, i));
            set(b, a, bit(bits, i));
        }
    }

    private static boolean bit(int value, int i) {
        return ((value >>> i) & 1) != 0;
    }

    private void placeData(byte[] codewords) {
        int i = 0;
        int total = codewords.length * 8;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) {
                right = 5;
            }
            boolean upward = ((right + 1) & 2) == 0;
            for (int vert = 0; vert < size; vert++) {
                int y = upward ? size - 1 - vert : vert;
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    if (!reserved[y][x] && i < total) {
                        dark[y][x] = ((codewords[i >>> 3] >>> (7 - (i & 7))) & 1) != 0;
                        i++;
                    }
                }
            }
        }
    }

    private void applyMask(int mask) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (reserved[y][x]) {
                    continue;
                }
                boolean flip = switch (mask) {
                    case 0 -> (x + y) % 2 == 0;
                    case 1 -> y % 2 == 0;
                    case 2 -> x % 3 == 0;
                    case 3 -> (x + y) % 3 == 0;
                    case 4 -> (x / 3 + y / 2) % 2 == 0;
                    case 5 -> x * y % 2 + x * y % 3 == 0;
                    case 6 -> (x * y % 2 + x * y % 3) % 2 == 0;
                    default -> ((x + y) % 2 + x * y % 3) % 2 == 0;
                };
                if (flip) {
                    dark[y][x] = !dark[y][x];
                }
            }
        }
    }

    // Scores a mask with the QR standard's four penalty rules, where lower is better.
    @SuppressWarnings("checkstyle:magicnumber")
    private long penalty() {
        long p = 0;
        for (int pass = 0; pass < 2; pass++) {
            for (int a = 0; a < size; a++) {
                int run = 1;
                int history = 0;
                for (int b = 0; b < size; b++) {
                    boolean c = pass == 0 ? dark[a][b] : dark[b][a];
                    boolean prev = b > 0 && (pass == 0 ? dark[a][b - 1] : dark[b - 1][a]);
                    if (b > 0 && c == prev) {
                        run++;
                        if (run == 5) {
                            p += 3;
                        } else if (run > 5) {
                            p++;
                        }
                    } else {
                        run = 1;
                    }
                    history = ((history << 1) | (c ? 1 : 0)) & 0x7ff;
                    if (b >= 10 && (history == 0b10111010000 || history == 0b00001011101)) {
                        p += 40;
                    }
                }
            }
        }
        int darkCount = 0;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (dark[y][x]) {
                    darkCount++;
                }
                if (x + 1 < size && y + 1 < size && dark[y][x] == dark[y][x + 1]
                        && dark[y][x] == dark[y + 1][x] && dark[y][x] == dark[y + 1][x + 1]) {
                    p += 3;
                }
            }
        }
        int total = size * size;
        int k = Math.abs(darkCount * 20 - total * 10) / total;
        return p + k * 10L;
    }

    private static final class BitWriter {
        private final byte[] buf;
        private int length;

        BitWriter(int capacityBits) {
            buf = new byte[(capacityBits + 7) / 8];
        }

        void put(int value, int bits) {
            for (int i = bits - 1; i >= 0; i--) {
                if (((value >>> i) & 1) != 0) {
                    buf[length >>> 3] |= (byte) (0x80 >>> (length & 7));
                }
                length++;
            }
        }

        byte[] bytes() {
            return buf;
        }
    }

    // The terminal character that draws two stacked modules, where a set module shows as blank.
    private static char halfBlock(boolean top, boolean bottom) {
        if (top && bottom) {
            return ' ';
        }
        if (top) {
            return '▄';
        }
        if (bottom) {
            return '▀';
        }
        return '█';
    }
}
