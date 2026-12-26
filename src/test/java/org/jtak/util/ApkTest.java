package org.jtak.util;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

public class ApkTest {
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

    /** A whole manifest in Android's binary XML, for tests that damage it. */
    public static byte[] sampleManifest() {
        return chunk(3, 8, pool(List.of("manifest", "package", "com.example.tool", "versionName", "1.5")), element(0, new long[][] {{1, 2, 3, 2}, {3, 4, 3, 4}}));
    }

    /** A resource table with a text and a picture, for tests that damage it. */
    public static byte[] sampleResources() {
        byte[] first = le(4).putInt(0).array();
        return table(resourceType(1, 0, 0, first, value(3, 0)), resourceType(6, 0, 160, first, value(3, 1)));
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

    // Where the resource table of sampleResources() keeps its text and its picture.
    private static final long[] SAMPLE_LABEL = {1, NONE, 1, TEXT_ID};
    private static final long[] SAMPLE_ICON = {2, NONE, 1, 0x7f060000L};

    /** An APK of a program that is no plugin, with a picture of these bytes. */
    public static byte[] program(byte[] picture) throws java.io.IOException {
        byte[] names = pool(List.of("application", "label", "icon", "manifest", "package", "org.example.program"));
        return apk(chunk(3, 8, names, element(3, new long[][] {{4, 5, 3, 5}}), element(0, new long[][] {SAMPLE_LABEL, SAMPLE_ICON})), sampleResources(), picture);
    }

    private static byte[] apk(byte[] manifest, byte[] resources, byte[] picture) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            for (Object[] file : new Object[][] {{"AndroidManifest.xml", manifest}, {"resources.arsc", resources}, {"res/a.png", picture}}) {
                if (file[1] != null) {
                    z.putNextEntry(new ZipEntry((String) file[0]));
                    z.write((byte[]) file[1]);
                }
            }
        }
        return out.toByteArray();
    }

    private static byte[] application(long[]... attributes) {
        return chunk(3, 8, pool(List.of("application", "label", "icon", "Own name")), element(0, attributes));
    }

    @Test
    void labelsAndIconsAreOptional(@TempDir Path dir) throws Exception {
        long[] ownName = {1, NONE, 3, 3};
        long[] colorIcon = {2, NONE, 0x1c, 5};
        byte[] picture = new byte[20];
        Object[][] cases = {
            {application(ownName, SAMPLE_ICON), sampleResources(), picture, "Own name", picture},
            {application(SAMPLE_LABEL, colorIcon), sampleResources(), picture, "Route tool", null},
            {application(ownName, colorIcon), sampleResources(), picture, "Own name", null},
            {application(SAMPLE_LABEL, SAMPLE_ICON), null, picture, "", null},
            {application(SAMPLE_LABEL, SAMPLE_ICON), sampleResources(), null, "Route tool", null},
            {application(SAMPLE_LABEL, SAMPLE_ICON), sampleResources(), new byte[(1 << 20) + 1], "Route tool", null},
            {application(new long[] {1, NONE, 0x11, 255}), sampleResources(), picture, "", null}};
        for (Object[] each : cases) {
            Path file = Files.write(dir.resolve("some.apk"), apk((byte[]) each[0], (byte[]) each[1], (byte[]) each[2]));
            assertEquals(each[3], Apk.read(file).label());
            assertArrayEquals((byte[]) each[4], Apk.read(file).icon());
        }
        assertEquals("255", Apk.parse(chunk(3, 8, pool(List.of("manifest", "versionCode")), element(0, new long[][] {{1, NONE, 0x11, 255}}))).versionCode());
    }

    @Test
    void theSharpestPngIsTheIcon() {
        byte[] first = le(4).putInt(0).array();
        byte[] shortType = {1, 2, 8, 0, 12, 0, 0, 0, 0, 0, 0, 0};
        Apk.Resources r = Apk.Resources.parse(table(shortType, resourceType(6, 0, 480, first, value(3, 3)), resourceType(6, 0, 320, first, value(0x1c, 1)),
                resourceType(6, 0, 160, first, value(3, 2)), resourceType(6, 0, 0xfffe, first, value(3, 1))));
        assertEquals("res/b.png", r.bestPng(0x7f060000L));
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

    private static byte[] manifestTag(int attributeSize, int attributes) {
        byte[] tag = element(0, new long[][] {{1, 2, 3, 2}});
        ByteBuffer.wrap(tag).order(ByteOrder.LITTLE_ENDIAN).putShort(26, (short) attributeSize).putShort(28, (short) attributes);
        return tag;
    }

    @Test
    void attributesAreReadUntilTheFileEnds() {
        byte[] names = pool(List.of("manifest", "package", "com.example.tool"));
        assertEquals("com.example.tool", Apk.parse(chunk(3, 8, names, manifestTag(0, 1))).packageName(), "the usual attribute size was not assumed");
        assertEquals("com.example.tool", Apk.parse(chunk(3, 8, names, manifestTag(20, 500))).packageName());
        byte[] tooSmall = {2, 1, 8, 0, 4, 0, 0, 0};
        assertEquals("com.example.tool", Apk.parse(chunk(3, 8, names, manifestTag(20, 1), tooSmall, names)).packageName());
    }

    @Test
    void damagedResourceTablesGiveWhatCameBefore() {
        byte[] good = resourceType(1, 0, 0, le(4).putInt(0).array(), value(3, 0));
        byte[] pastTheEnd = resourceType(2, 0, 0, le(4).putInt(1 << 20).array(), value(3, 0));
        byte[] listOfValues = resourceType(3, 0, 0, le(4).putInt(0).array(), le(16).putShort((short) 8).putShort((short) 1).array());
        byte[] tooSmall = {1, 2, 8, 0, 4, 0, 0, 0};
        Apk.Resources r = Apk.Resources.parse(table(good, pastTheEnd, listOfValues, tooSmall, resourceType(4, 0, 0, le(4).putInt(0).array(), value(3, 0))));
        assertEquals("Route tool", r.string(TEXT_ID));
        for (long id : new long[] {0x7f020000L, 0x7f030000L, 0x7f040000L}) {
            assertEquals("", r.string(id));
        }
        byte[] cut = chunk(2, 12, new byte[4], pool(List.of("Route tool")), tooSmall, resourcePackage(good));
        assertEquals("", Apk.Resources.parse(cut).string(TEXT_ID));
    }

    @Test
    void anAppWithoutResourcesStillHasItsName(@TempDir Path dir) throws Exception {
        Path apk = dir.resolve("small.apk");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(apk))) {
            z.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            z.write(chunk(3, 8, pool(List.of("manifest", "package", "com.example.tool")), manifestTag(20, 1)));
        }
        assertEquals("com.example.tool", Apk.read(apk).packageName());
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

    @Test
    void longAndCutTextsAreRead() {
        String name = "n".repeat(0x8001);
        ByteBuffer wide = le(4 + name.length() * 2).putShort((short) 0x8000).putShort((short) name.length()).put(name.getBytes(StandardCharsets.UTF_16LE));
        byte[] fields = le(20).putInt(1).putInt(0).putInt(0).putInt(28 + 4).putInt(0).array();
        byte[] entry = {8, 0, 8, 3, 0, 0, 0, 0};
        byte[] type = resourceType(1, 0, 160, le(4).putInt(0).array(), entry);
        byte[] table = chunk(2, 12, new byte[4], chunk(1, 28, fields, new byte[4], wide.array()), resourcePackage(type));
        assertEquals(name, Apk.Resources.parse(table).string(TEXT_ID));
        byte[] utf8 = le(20).putInt(1).putInt(0).putInt(0x100).putInt(28 + 4).putInt(0).array();
        for (byte[] cut : new byte[][] {{}, {5}, {5, (byte) 0x80}, {5, 5, 'a'}}) {
            byte[] tag = element(0, new long[][] {{0, 0, 3, 0}});
            assertEquals("", Apk.parse(chunk(3, 8, chunk(1, 28, utf8, new byte[4], cut), tag)).packageName());
        }
    }

    @Test
    void namesThatEndEarlyAreEmpty() {
        byte wide = (byte) 0x80;
        assertEquals("ab", Apk.string(new byte[] {2, 2, 'a', 'b'}, 0, true));
        for (byte[] cut : List.of(new byte[0], new byte[] {1}, new byte[] {1, wide}, new byte[] {1, 5, 'a'}, new byte[] {wide, 0, wide})) {
            assertEquals("", Apk.string(cut, 0, true), java.util.Arrays.toString(cut));
        }
        assertEquals("", Apk.string(new byte[4], -1, true));
    }
}
