package org.jtak.media;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class Mp4WriterTest {
    private static final byte[] SPS = {0x67, 0x42, 0, 0x1f};
    private static final byte[] PPS = {0x68, 1};
    private static final H264.SpsInfo INFO = new H264.SpsInfo(66, 0, 31, 640, 480);
    private static final Live.Picture PICTURE = new Live.Picture(SPS, PPS, INFO);
    private static final int BOX_HEADER_BYTES = 8;
    private static final int LARGE_BOX_HEADER_BYTES = 16;
    @TempDir
    Path folder;

    private static byte[] fragment(int duration, byte[] frame) {
        return Fmp4.fragment(1, 0, List.of(new Fmp4.Sample(frame, duration, true)));
    }

    private static byte[] frame(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static int find(byte[] file, String boxType) {
        int at = new String(file, StandardCharsets.ISO_8859_1).indexOf(boxType);
        return at - BOX_HEADER_BYTES / 2;
    }

    private List<Path> files() throws IOException {
        try (var list = Files.list(folder)) {
            return list.toList();
        }
    }

    private Path workingFile() throws IOException {
        return files().stream().filter(Mp4Writer::isWorkingFile).findFirst().orElseThrow();
    }

    @Test
    void whatAFailedWriteLeavesIsCutOff() throws Exception {
        Path saved = folder.resolve("a.mp4");
        Mp4Writer writer = new Mp4Writer(saved, PICTURE, Map.of());
        writer.writeFragment(fragment(3000, frame("first")));
        writer.writeFragment(fragment(3000, frame("second")));
        Files.write(workingFile(), frame("half a fra"), StandardOpenOption.APPEND);
        writer.close();
        writer.close();
        byte[] file = Files.readAllBytes(saved);
        int mdat = find(file, "mdat");
        assertEquals(file.length - mdat, ByteBuffer.wrap(file, mdat + BOX_HEADER_BYTES, Long.BYTES).getLong());
        byte[] media = java.util.Arrays.copyOfRange(file, mdat + LARGE_BOX_HEADER_BYTES, file.length);
        assertArrayEquals(frame("firstsecond"), media);
        assertEquals(List.of(saved), files());
    }

    // Leaves the files of a recording as they are when the server is killed.
    private Path killed(int frames) throws IOException {
        byte[] sps = java.util.HexFormat.of().parseHex("6764001eacd940a02ff97011000003000100000300320f162d96");
        Path video = folder.resolve("killed.mp4");
        try (Mp4Writer writer = new Mp4Writer(video, new Live.Picture(sps, PPS, H264.parseSps(sps)), Map.of("path", "yard/caf\u00e9"))) {
            for (int number = 0; number < frames; number++) {
                writer.writeFragment(fragment(3000, frame("frame" + number)));
            }
            Path copies = Files.createDirectory(folder.resolve("copies"));
            for (Path file : files()) {
                if (Files.isRegularFile(file)) {
                    Files.copy(file, copies.resolve(file.getFileName()));
                }
            }
            return copies;
        } catch (Mp4Writer.NothingRecordedException e) {
            return folder.resolve("copies");
        }
    }

    private static Path working(Path folder, boolean isIndex) throws IOException {
        try (var list = Files.list(folder)) {
            return list.filter(file -> RecordingIndex.isIndex(file) == isIndex).findFirst().orElseThrow();
        }
    }

    private static String frames(Path video) throws IOException {
        byte[] file = Files.readAllBytes(video);
        return new String(file, find(file, "mdat") + LARGE_BOX_HEADER_BYTES, file.length - find(file, "mdat") - LARGE_BOX_HEADER_BYTES, StandardCharsets.US_ASCII);
    }

    @Test
    void aRecordingIsSavedAfterTheServerWasKilled() throws Exception {
        Path left = killed(3);
        assertNull(Mp4Writer.recover(working(left, true)), "the list of pictures was taken for a recording");
        try (Mp4Writer writer = Mp4Writer.recover(working(left, false))) {
            assertEquals("yard/caf\u00e9", writer.details().get("path"));
            assertEquals(left.resolve("killed.mp4"), writer.path());
            assertTrue(writer.uses(working(left, true)) && writer.uses(working(left, false)) && !writer.uses(writer.path()));
            assertEquals(9000.0 / Live.TIMESCALE, writer.duration());
        }
        assertArrayEquals(Files.readAllBytes(folder.resolve("killed.mp4")), Files.readAllBytes(left.resolve("killed.mp4")), "it is not the file that the server would have saved");
        try (var list = Files.list(left)) {
            assertEquals(1, list.count(), "working files stayed behind");
        }
    }

    /** A power cut can keep the newer part of one file and lose the newer part of the other. */
    @Test
    void whatAPowerCutDamagedIsLeftOutOfTheRecording() throws Exception {
        Path left = killed(3);
        Path data = working(left, false);
        Path index = working(left, true);
        byte[] allData = Files.readAllBytes(data);
        String allLines = Files.readString(index);
        String lastLine = "6,3000,1\n";
        assertTrue(allLines.endsWith(lastLine), allLines);
        String before = allLines.substring(0, allLines.length() - lastLine.length());
        for (String damaged : List.of("6,3000,1", "6,3000,\n", "\0".repeat(8) + "\n" + lastLine)) {
            Files.write(data, allData);
            Files.writeString(index, before + damaged);
            try (Mp4Writer writer = Mp4Writer.recover(data)) {
                assertEquals(6000.0 / Live.TIMESCALE, writer.duration());
            }
            assertEquals("frame0frame1", frames(left.resolve("killed.mp4")));
        }
        Files.write(data, java.util.Arrays.copyOf(allData, allData.length - 1));
        Files.writeString(index, allLines);
        try (Mp4Writer writer = Mp4Writer.recover(data)) {
            assertEquals(12, writer.bytes());
        }
        assertEquals("frame0frame1", frames(left.resolve("killed.mp4")));
    }

    @Test
    void aRecordingWithoutPicturesOrListCannotBeSaved() throws Exception {
        Path left = killed(0);
        Path data = working(left, false);
        assertEquals("nothing was recorded yet", assertThrows(IOException.class, () -> Mp4Writer.recover(data)).getMessage());
        Files.delete(working(left, true));
        assertNull(Mp4Writer.recover(data));
        assertNull(Mp4Writer.recover(left.resolve(".final-1.tmp")));
    }

    @Test
    void dayLongRecordingsKeepTheirLength() throws Exception {
        final long hours = 26;
        final int secondsPerHour = 3600;
        Path saved = folder.resolve("day.mp4");
        try (Mp4Writer writer = new Mp4Writer(saved, PICTURE, Map.of())) {
            for (int hour = 0; hour < hours; hour++) {
                writer.writeFragment(fragment(secondsPerHour * Live.TIMESCALE, frame("hour")));
            }
            assertEquals((double) hours * secondsPerHour, writer.duration());
        }
        byte[] file = Files.readAllBytes(saved);
        ByteBuffer box = ByteBuffer.wrap(file).position(find(file, "mdhd") + BOX_HEADER_BYTES);
        assertEquals(1, box.getInt() >>> 24, "the length needs the 64-bit form");
        box.getLong();
        box.getLong();
        assertEquals(Live.TIMESCALE, box.getInt());
        assertEquals(hours * secondsPerHour * Live.TIMESCALE, box.getLong());
    }

    @Test
    void anEmptyRecordingLeavesNothingBehind() throws Exception {
        Mp4Writer writer = new Mp4Writer(folder.resolve("none.mp4"), PICTURE, Map.of());
        assertThrows(Mp4Writer.NothingRecordedException.class, writer::close);
        assertEquals(List.of(), files());
    }

    private static byte[] box(String type, byte[] body) {
        return ByteBuffer.allocate(BOX_HEADER_BYTES + body.length).putInt(BOX_HEADER_BYTES + body.length).put(frame(type)).put(body).array();
    }

    @Test
    void fragmentsWithEveryOptionalFieldAreRecorded() throws Exception {
        int everyField = 0x0f05;
        int sampleBytes = 5;
        byte[] run = ByteBuffer.allocate(32).putInt(everyField).putInt(1).putInt(0).putInt(0).putInt(3000).putInt(sampleBytes).putInt(0).putInt(0).array();
        byte[] head = box("moof", box("traf", box("trun", run)));
        // A size of one says that the real size follows as eight bytes.
        byte[] media = ByteBuffer.allocate(16 + sampleBytes).putInt(1).put(frame("mdat")).putLong(16 + sampleBytes).put(frame("frame")).array();
        try (Mp4Writer writer = new Mp4Writer(folder.resolve("c.mp4"), PICTURE, Map.of())) {
            writer.writeFragment(ByteBuffer.allocate(head.length + media.length).put(head).put(media).array());
            assertEquals(sampleBytes, writer.bytes());
            assertEquals(3000.0 / Live.TIMESCALE, writer.duration());
        }
    }

    @Test
    void damagedFragmentsAreNotRecorded() throws Exception {
        Path saved = folder.resolve("b.mp4");
        try (Mp4Writer writer = new Mp4Writer(saved, PICTURE, Map.of())) {
            byte[] good = fragment(3000, frame("frame"));
            byte[] cut = java.util.Arrays.copyOf(good, good.length - 2);
            byte[] shorter = good.clone();
            shorter[find(good, "mdat") + 3]--;
            byte[] largeSize = ByteBuffer.allocate(BOX_HEADER_BYTES + 2).putInt(1).put(frame("mdat")).array();
            byte[] tinySize = ByteBuffer.allocate(BOX_HEADER_BYTES).putInt(3).put(frame("mdat")).array();
            for (byte[] bad : List.of(cut, shorter, largeSize, tinySize, frame("no boxes"), new byte[0])) {
                assertThrows(IOException.class, () -> writer.writeFragment(bad));
            }
            assertEquals(0, writer.bytes());
            writer.writeFragment(good);
        }
        assertEquals(1, files().size());
    }

    @Test
    void aRecordingOfOnePictureThatCannotBeSavedSaysWhy() throws Exception {
        assumeTrue(Files.getFileStore(folder).supportsFileAttributeView("posix") && !org.jtak.util.Proc.isAdministrator(), "an administrator can write everywhere");
        Mp4Writer writer = new Mp4Writer(folder.resolve("one.mp4"), PICTURE, Map.of());
        writer.writeFragment(fragment(3000, frame("only")));
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assertThrows(AccessDeniedException.class, writer::close);
        } finally {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        assertFalse(Files.exists(folder.resolve("one.mp4")));
    }

    private static byte[] joined(byte[]... parts) {
        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
        for (byte[] part : parts) {
            all.writeBytes(part);
        }
        return all.toByteArray();
    }

    @Test
    void partsThatDoNotDescribePicturesAreSkipped() throws Exception {
        int onlySizes = 0x200;
        int onlyLengths = 0x100;
        byte[] sized = ByteBuffer.allocate(12).putInt(onlySizes).putInt(1).putInt(5).array();
        byte[] timed = ByteBuffer.allocate(12).putInt(onlyLengths).putInt(1).putInt(3000).array();
        byte[] empty = box("trun", new byte[4]);
        try (Mp4Writer writer = new Mp4Writer(folder.resolve("d.mp4"), PICTURE, Map.of())) {
            writer.writeFragment(box("mdat", new byte[0]));
            assertEquals("0 0.0", writer.bytes() + " " + writer.duration());
            writer.writeFragment(joined(box("free", new byte[3]), box("moof", box("traf", joined(empty, box("tfhd", new byte[8]), box("trun", sized)))), box("mdat", frame("frame"))));
            assertEquals("5 0.0", writer.bytes() + " " + writer.duration());
            writer.writeFragment(joined(box("moof", box("traf", box("trun", timed))), box("mdat", new byte[0])));
            assertEquals("5 " + 3000.0 / Live.TIMESCALE, writer.bytes() + " " + writer.duration());
        }
        assertEquals("frame", frames(folder.resolve("d.mp4")));
    }

    @Test
    void picturesOfDifferentLengthsAreListedInRuns() throws Exception {
        Path saved = folder.resolve("e.mp4");
        try (Mp4Writer writer = new Mp4Writer(saved, PICTURE, Map.of())) {
            for (int length : new int[] {3000, 3000, 1500}) {
                writer.writeFragment(fragment(length, frame("frame")));
            }
        }
        byte[] file = Files.readAllBytes(saved);
        ByteBuffer runs = ByteBuffer.wrap(file).position(find(file, "stts") + BOX_HEADER_BYTES + 4);
        assertEquals("2: 2x3000 1x1500", runs.getInt() + ": " + runs.getInt() + "x" + runs.getInt() + " " + runs.getInt() + "x" + runs.getInt());
    }

    @Test
    void onlyWorkingFilesLookLikeOne() {
        for (String name : List.of("a.mp4", "a.tmp", ".recording-1.mp4", ".final-1.mp4")) {
            assertFalse(Mp4Writer.isWorkingFile(folder.resolve(name)), name);
        }
        for (String name : List.of(".recording-1.tmp", ".recording-1.index.tmp", ".final-1.tmp")) {
            assertTrue(Mp4Writer.isWorkingFile(folder.resolve(name)), name);
        }
    }
}
