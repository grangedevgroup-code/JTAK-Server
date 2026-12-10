package org.jtak.util;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ApkTest {
    private static final long NONE = 0xffffffffL;

    private static ByteBuffer le(int n) {
        return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static byte[] pool(List<String> strings) {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        ByteBuffer offsets = le(strings.size() * 4);
        for (String s : strings) {
            offsets.putInt(data.size());
            ByteBuffer b = le(2 + s.length() * 2 + 2);
            b.putShort((short) s.length());
            b.put(s.getBytes(StandardCharsets.UTF_16LE));
            b.putShort((short) 0);
            data.writeBytes(b.array());
        }
        int start = 28 + strings.size() * 4;
        ByteBuffer h = le(28);
        h.putShort((short) 1)
                .putShort((short) 28)
                .putInt(start + data.size())
                .putInt(strings.size())
                .putInt(0)
                .putInt(0)
                .putInt(start)
                .putInt(0);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(h.array());
        out.writeBytes(offsets.array());
        out.writeBytes(data.toByteArray());
        return out.toByteArray();
    }

    private static byte[] element(int name, long[][] attrs) {
        ByteBuffer b = le(36 + attrs.length * 20);
        b.putShort((short) 0x0102).putShort((short) 16).putInt(36 + attrs.length * 20).putInt(1).putInt((int) NONE);
        b.putInt((int) NONE).putInt(name).putShort((short) 20).putShort((short) 20).putShort((short) attrs.length)
                .putShort((short) 0).putShort((short) 0).putShort((short) 0);
        for (long[] a : attrs) {
            b.putInt((int) NONE)
                    .putInt((int) a[0])
                    .putInt((int) a[1])
                    .putShort((short) 8)
                    .put((byte) 0)
                    .put((byte) a[2])
                    .putInt((int) a[3]);
        }
        return b.array();
    }

    @Test
    void readsManifestFields() {
        byte[] strings = pool(List.of("manifest", "package", "com.example.tool", "versionName", "1.5", "versionCode",
                "uses-sdk", "minSdkVersion"));
        byte[] manifest = element(0, new long[][] {{1, 2, 3, 2}, {3, 4, 3, 4}, {5, NONE, 0x10, 42}});
        byte[] sdk = element(6, new long[][] {{7, NONE, 0x10, 24}});
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(strings);
        body.writeBytes(manifest);
        body.writeBytes(sdk);
        ByteBuffer h = le(8);
        h.putShort((short) 3).putShort((short) 8).putInt(8 + body.size());
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.writeBytes(h.array());
        all.writeBytes(body.toByteArray());
        Apk.Info i = Apk.parse(all.toByteArray());
        assertEquals("com.example.tool", i.packageName());
        assertEquals("1.5", i.versionName());
        assertEquals("42", i.versionCode());
        assertEquals("24", i.minSdk());
    }

    @Test
    void ignoresGarbage() {
        assertEquals(
                "",
                Apk.parse(
                                new byte[] {
                                    3, 0, 8, 0, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x7f, 1, 2
                                })
                        .packageName());
        assertEquals("", Apk.parse(new byte[0]).packageName());
    }
}
