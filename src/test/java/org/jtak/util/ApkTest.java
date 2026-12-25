package org.jtak.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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

    private static byte[] chunk(int type, int headerSize, byte[]... body) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (byte[] b : body) {
            all.writeBytes(b);
        }
        byte[] header = le(8).putShort((short) type).putShort((short) headerSize).putInt(8 + all.size()).array();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(header);
        out.writeBytes(all.toByteArray());
        return out.toByteArray();
    }

    // A text table in UTF-8 whose entries may all point at the same text.
    private static byte[] sharedText(int entries, byte[] text) {
        int header = 28;
        byte[] lengths = {(byte) (text.length >> 8 | 0x80), (byte) text.length, (byte) (text.length >> 8 | 0x80), (byte) text.length};
        byte[] fields = le(20).putInt(entries).putInt(0).putInt(0x100).putInt(header + entries * 4).putInt(0).array();
        return chunk(1, header, fields, new byte[entries * 4], lengths, text);
    }

    @Test
    @Timeout(20)
    void manyEntriesThatShareOneTextCostNothing() {
        byte[] text = "manifest".repeat(4000).getBytes(StandardCharsets.UTF_8);
        byte[] tag = element(0, new long[][] {{1, 2, 3, 2}});
        Apk.Info i = Apk.parse(chunk(3, 8, sharedText(99_000, text), tag));
        assertEquals("", i.packageName());
    }

    @Test
    void textLengthsOfTwoBytesAreRead() {
        String name = "x".repeat(300);
        byte[] table = sharedText(1, name.getBytes(StandardCharsets.UTF_8));
        byte[] entry = {8, 0, 8, 3, 0, 0, 0, 0};
        assertEquals(name, Apk.Resources.parse(chunk(2, 12, new byte[4], table, resourcePackage(resourceType(1, 0, 160, le(4).putInt(0).array(), entry)))).string(TEXT_ID));
    }

    private static final long TEXT_ID = 0x7f010000L;
    private static final int SPARSE = 1;
    private static final int SHORT_OFFSETS = 2;

    private static byte[] resourceType(int id, int flags, int density, byte[] offsets, byte[] entries) {
        int header = 84;
        int width = flags == SHORT_OFFSETS ? 2 : 4;
        ByteBuffer fields = le(header - 8);
        fields.put((byte) id).put((byte) flags).putShort((short) 0).putInt(offsets.length / width).putInt(header + offsets.length);
        fields.putShort(26, (short) density);
        return chunk(0x0201, header, fields.array(), offsets, entries);
    }

    private static byte[] resourcePackage(byte[]... types) {
        int header = 288;
        byte[] fields = le(header - 8).putInt(0x7f).array();
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (byte[] t : types) {
            all.writeBytes(t);
        }
        return chunk(0x0200, header, fields, all.toByteArray());
    }

    // A full resource entry that holds one value.
    private static byte[] value(int type, int data) {
        return le(16).putShort((short) 8).putShort((short) 0).putInt(0).putShort((short) 8).put((byte) 0).put((byte) type).putInt(data).array();
    }

    private static byte[] table(byte[]... types) {
        return chunk(2, 12, new byte[4], pool(List.of("Route tool", "res/a.png", "res/b.png", "res/c.xml")), resourcePackage(types));
    }

    @Test
    void everyFormOfResourceEntryIsRead() {
        int text = 3;
        int reference = 1;
        int number = 0x10;
        byte[] missing = le(4).putInt(-1).array();
        Apk.Resources r = Apk.Resources.parse(table(
                resourceType(1, 0, 0, le(4).putInt(0).array(), value(text, 0)),
                resourceType(2, SPARSE, 0, le(4).putShort((short) 9).putShort((short) 0).array(), value(reference, (int) TEXT_ID)),
                resourceType(3, SHORT_OFFSETS, 0, le(4).putShort((short) -1).putShort((short) 0).array(), value(number, 5)),
                resourceType(4, 0, 0, missing, value(text, 0)),
                resourceType(5, 0, 0, le(4).putInt(0).array(), value(reference, 0x7f050000)),
                resourceType(6, 0, 160, le(4).putInt(0).array(), value(text, 1)),
                resourceType(6, 0, 480, le(4).putInt(0).array(), value(text, 2)),
                resourceType(6, 0, 0xffff, le(4).putInt(0).array(), value(text, 3))));
        assertEquals("Route tool", r.string(TEXT_ID));
        assertEquals("Route tool", r.string(0x7f020009L));
        assertEquals("", r.string(0x7f030001L), "a number is not a text");
        assertEquals("", r.string(0x7f040000L));
        assertEquals("", r.string(0x7f050000L), "an entry that refers to itself has no text");
        assertEquals("res/b.png", r.bestPng(0x7f060000L));
        assertEquals("", r.bestPng(1));
        assertEquals("", Apk.Resources.parse(new byte[20]).string(TEXT_ID));
    }

    @Test
    void labelAndIconComeFromTheResourceTable(@TempDir Path dir) throws Exception {
        int reference = 1;
        byte[] names = pool(List.of("application", "label", "icon"));
        byte[] tag = element(0, new long[][] {{1, NONE, reference, TEXT_ID}, {2, NONE, reference, 0x7f060000L}});
        byte[] resources = table(resourceType(1, 0, 0, le(4).putInt(0).array(), value(3, 0)), resourceType(6, 0, 160, le(4).putInt(0).array(), value(3, 1)));
        Path apk = dir.resolve("tool.apk");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(apk))) {
            z.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            z.write(chunk(3, 8, names, tag));
            z.putNextEntry(new ZipEntry("resources.arsc"));
            z.write(resources);
            z.putNextEntry(new ZipEntry("res/a.png"));
            z.write(new byte[] {1, 2, 3});
        }
        Apk.Info i = Apk.read(apk);
        assertEquals("Route tool", i.label());
        assertArrayEquals(new byte[] {1, 2, 3}, i.icon());
    }

    @Test
    void filesThatAreNotAppsHaveNoDetails(@TempDir Path dir) throws Exception {
        Path text = Files.writeString(dir.resolve("a.apk"), "not a zip");
        Path empty = dir.resolve("b.apk");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(empty))) {
            z.putNextEntry(new ZipEntry("readme.txt"));
        }
        assertEquals("", Apk.read(text).packageName());
        assertEquals("", Apk.read(empty).packageName());
    }
}
