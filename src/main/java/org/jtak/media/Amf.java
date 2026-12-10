package org.jtak.media;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** AMF0, the value encoding RTMP commands use. */
public final class Amf {
    // AMF0 type markers this decoder reads.
    private static final int NUMBER = 0;
    private static final int BOOLEAN = 1;
    private static final int STRING = 2;
    private static final int OBJECT = 3;
    private static final int NULL = 5;
    private static final int UNDEFINED_MARKER = 6;
    private static final int ECMA_ARRAY = 8;
    private static final int STRICT_ARRAY = 10;
    private static final int DATE = 11;
    private static final int LONG_STRING = 12;
    /** The AMF undefined value, which differs from null on the wire. */
    public static final Object UNDEFINED = new Object();

    private Amf() {
    }

    /** Every value in the buffer, stopping at the first malformed one. */
    public static List<Object> decode(byte[] b) {
        List<Object> out = new ArrayList<>();
        int[] pos = {0};
        while (pos[0] < b.length) {
            try {
                out.add(value(b, pos, 0));
            } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
                break;
            }
        }
        return out;
    }

    private static String string(byte[] b, int[] pos, boolean longForm) {
        int n;
        if (longForm) {
            n = ByteBuffer.wrap(b, pos[0], 4).getInt();
            pos[0] += 4;
        } else {
            n = (b[pos[0]] & 0xff) << 8 | b[pos[0] + 1] & 0xff;
            pos[0] += 2;
        }
        if (n < 0 || n > b.length - pos[0]) {
            throw new IllegalArgumentException("bad amf0 string");
        }
        String s = new String(b, pos[0], n, StandardCharsets.UTF_8);
        pos[0] += n;
        return s;
    }

    private static Map<String, Object> props(byte[] b, int[] pos, int depth) {
        Map<String, Object> obj = new LinkedHashMap<>();
        while (true) {
            if (b.length - pos[0] >= 3 && b[pos[0]] == 0 && b[pos[0] + 1] == 0 && b[pos[0] + 2] == 9) {
                pos[0] += 3;
                return obj;
            }
            String k = string(b, pos, false);
            Object v = value(b, pos, depth + 1);
            if (obj.size() < 1024) {
                obj.put(k, v);
            }
        }
    }

    private static Object value(byte[] b, int[] pos, int depth) {
        if (pos[0] >= b.length || depth > 16) {
            throw new IllegalArgumentException("bad amf0 data");
        }
        int type = b[pos[0]++] & 0xff;
        switch (type) {
            case NUMBER -> {
                double d = ByteBuffer.wrap(b, pos[0], 8).getDouble();
                pos[0] += 8;
                return d;
            }
            case BOOLEAN -> {
                return b[pos[0]++] != 0;
            }
            case STRING -> {
                return string(b, pos, false);
            }
            case LONG_STRING -> {
                return string(b, pos, true);
            }
            case OBJECT -> {
                return props(b, pos, depth);
            }
            case ECMA_ARRAY -> {
                pos[0] += 4;
                return props(b, pos, depth);
            }
            case NULL -> {
                return null;
            }
            case UNDEFINED_MARKER -> {
                return UNDEFINED;
            }
            case STRICT_ARRAY -> {
                int count = ByteBuffer.wrap(b, pos[0], 4).getInt();
                pos[0] += 4;
                if (count < 0 || count > b.length) {
                    throw new IllegalArgumentException("bad amf0 array");
                }
                List<Object> arr = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    Object v = value(b, pos, depth + 1);
                    if (arr.size() < 1024) {
                        arr.add(v);
                    }
                }
                return arr;
            }
            case DATE -> {
                double d = ByteBuffer.wrap(b, pos[0], 8).getDouble();
                pos[0] += 10;
                return d;
            }
            default -> throw new IllegalArgumentException("unsupported amf0 type " + type);
        }
    }

    public static byte[] encode(Object... vals) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Object v : vals) {
            append(out, v);
        }
        return out.toByteArray();
    }

    private static void str(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.write(b.length >> 8);
        out.write(b.length);
        out.writeBytes(b);
    }

    private static void append(ByteArrayOutputStream out, Object v) {
        if (v == null) {
            out.write(5);
        } else if (v == UNDEFINED) {
            out.write(6);
        } else if (v instanceof Number n) {
            out.write(0);
            out.writeBytes(ByteBuffer.allocate(8).putDouble(n.doubleValue()).array());
        } else if (v instanceof Boolean x) {
            out.write(1);
            out.write(x ? 1 : 0);
        } else if (v instanceof String s) {
            out.write(2);
            str(out, s);
        } else if (v instanceof Map<?, ?> m) {
            out.write(3);
            for (Map.Entry<?, ?> e : new TreeMap<>(m).entrySet()) {
                str(out, String.valueOf(e.getKey()));
                append(out, e.getValue());
            }
            out.writeBytes(new byte[] {0, 0, 9});
        } else {
            out.write(5);
        }
    }
}
