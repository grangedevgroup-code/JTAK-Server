package org.jtak.media;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class Mp4WriterTest {
    private static final byte[] SPS = {0x67, 0x42, 0, 0x1f};
    private static final byte[] PPS = {0x68, 1};
    private static final H264.SpsInfo INFO = new H264.SpsInfo(66, 0, 31, 640, 480);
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
        Mp4Writer writer = new Mp4Writer(saved, SPS, PPS, INFO);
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

    @Test
    void dayLongRecordingsKeepTheirLength() throws Exception {
        final long hours = 26;
        final int secondsPerHour = 3600;
        Path saved = folder.resolve("day.mp4");
        try (Mp4Writer writer = new Mp4Writer(saved, SPS, PPS, INFO)) {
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
        Mp4Writer writer = new Mp4Writer(folder.resolve("none.mp4"), SPS, PPS, INFO);
        assertThrows(Mp4Writer.NothingRecordedException.class, writer::close);
        assertEquals(List.of(), files());
    }

    @Test
    void damagedFragmentsAreNotRecorded() throws Exception {
        Path saved = folder.resolve("b.mp4");
        try (Mp4Writer writer = new Mp4Writer(saved, SPS, PPS, INFO)) {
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
}
