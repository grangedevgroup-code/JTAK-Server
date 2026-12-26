package org.jtak.media;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.jtak.media.Fmp4.box;
import static org.jtak.media.Fmp4.cat;
import static org.jtak.media.Fmp4.fullBox;
import static org.jtak.media.Fmp4.u16;
import static org.jtak.media.Fmp4.u32;
import static org.jtak.media.Fmp4.u64;

/** Writes live fragments into an ordinary MP4 file with its index at the front, so any player can open and seek it, or at the end when the disk is full. */
public class Mp4Writer implements AutoCloseable {
    private static final String WORKING_PREFIX = ".recording-";
    private static final String WORKING_SUFFIX = ".tmp";
    private static final String COPY_PREFIX = ".final-";
    // The iso5 brand version and the reserved bytes of a handler box, as the MP4 format writes them.
    private static final int FTYP_MINOR_VERSION = 512;
    private static final int HDLR_RESERVED_BYTES = 12;
    private static final byte[] FTYP = box("ftyp", "isom".getBytes(StandardCharsets.US_ASCII), u32(FTYP_MINOR_VERSION),
            "isomiso2avc1mp41".getBytes(StandardCharsets.US_ASCII));
    private static final int MEDIA_HEADER_BYTES = 16;
    private static final int HEAD_BYTES = FTYP.length + MEDIA_HEADER_BYTES;
    // Left free on a full disk for the file that describes the recording.
    private static final int DETAILS_ROOM_BYTES = 16 * 1024;
    private final Path path;
    private final Path data;
    private final OutputStream out;
    private final RecordingIndex index;
    private final Live.Picture picture;
    private final Map<String, Object> details;
    private final List<long[]> samples = new ArrayList<>();
    private long bytes;
    private long total;
    private boolean closed;

    /** Starts a recording, whose details are kept with it in case the server is killed. */
    public Mp4Writer(Path path, Live.Picture picture, Map<String, Object> details) throws IOException {
        this(path, Files.createTempFile(Files.createDirectories(path.getParent()), WORKING_PREFIX, WORKING_SUFFIX), picture, details);
    }

    private Mp4Writer(Path path, Path data, Live.Picture picture, Map<String, Object> details) throws IOException {
        this.path = path;
        this.data = data;
        this.picture = picture;
        this.details = details;
        this.index = new RecordingIndex(data);
        this.out = Files.newOutputStream(data, StandardOpenOption.WRITE);
    }

    /** Opens a recording that a killed server left behind, with every picture that was written whole, or returns null when the file is not one. */
    public static Mp4Writer recover(Path working) throws IOException {
        String name = working.getFileName().toString();
        if (!name.startsWith(WORKING_PREFIX) || RecordingIndex.isIndex(working) || !RecordingIndex.existsFor(working)) {
            return null;
        }
        RecordingIndex.Contents found = RecordingIndex.read(working);
        Mp4Writer writer = new Mp4Writer(working.resolveSibling(found.fileName()), working, found.picture(), found.details());
        long left = Files.size(working) - HEAD_BYTES;
        for (long[] sample : found.pictures()) {
            left -= sample[0];
            if (left < 0) {
                break;
            }
            writer.count(sample);
        }
        return writer;
    }

    /** The file that the recording is saved in. */
    public Path path() {
        return path;
    }

    /** When the last picture was written, for a recording that is not saved yet. */
    public Instant lastWritten() throws IOException {
        return Files.getLastModifiedTime(data).toInstant();
    }

    /** Whether this unfinished recording is kept in the given file. */
    public boolean uses(Path file) {
        return file.equals(data) || file.equals(index.file());
    }

    /** What was known about the recording when it started. */
    public Map<String, Object> details() {
        return details;
    }

    public long bytes() {
        return bytes;
    }

    /** Seconds of video written so far. */
    public double duration() {
        return (double) total / Live.TIMESCALE;
    }

    interface BoxFn {
        void accept(String type, byte[] b, int from, int to) throws IOException;
    }

    static void boxes(byte[] b, int from, int to, BoxFn fn) throws IOException {
        int p = from;
        while (to - p >= 8) {
            long size = ByteBuffer.wrap(b, p, 4).getInt() & 0xffffffffL;
            String type = new String(b, p + 4, 4, StandardCharsets.US_ASCII);
            int hdr = 8;
            if (size == 1) {
                if (to - p < 16) {
                    throw new IOException("bad box");
                }
                size = ByteBuffer.wrap(b, p + 8, 8).getLong();
                hdr = 16;
            }
            if (size < hdr || size > to - p) {
                throw new IOException("bad box size");
            }
            fn.accept(type, b, p + hdr, p + (int) size);
            p += (int) size;
        }
    }

    /** Adds one fragment's samples and media data, checking that its sizes match. */
    public void writeFragment(byte[] frag) throws IOException {
        List<long[]> entries = new ArrayList<>();
        int[] mdat = {-1, -1};
        boxes(frag, 0, frag.length, (type, b, from, to) -> {
            if (type.equals("mdat")) {
                mdat[0] = from;
                mdat[1] = to;
            } else if (type.equals("moof")) {
                boxes(b, from, to, (t1, b1, f1, e1) -> {
                    if (!t1.equals("traf")) {
                        return;
                    }
                    boxes(b1, f1, e1, (t2, b2, f2, e2) -> {
                        if (!t2.equals("trun") || e2 - f2 < 8) {
                            return;
                        }
                        ByteBuffer bb = ByteBuffer.wrap(b2, f2, e2 - f2);
                        int flags = bb.getInt() & 0xffffff;
                        int count = bb.getInt();
                        if ((flags & 0x1) != 0) {
                            bb.getInt();
                        }
                        if ((flags & 0x4) != 0) {
                            bb.getInt();
                        }
                        for (int i = 0; i < count; i++) {
                            long dur = (flags & 0x100) != 0 ? bb.getInt() & 0xffffffffL : 0;
                            long size = (flags & 0x200) != 0 ? bb.getInt() & 0xffffffffL : 0;
                            boolean key = (flags & 0x400) != 0 && (bb.getInt() & 0x00010000) == 0;
                            if ((flags & 0x800) != 0) {
                                bb.getInt();
                            }
                            entries.add(new long[] {size, dur, key ? 1 : 0});
                        }
                    });
                });
            }
        });
        long need = 0;
        for (long[] e : entries) {
            need += e[0];
        }
        if (mdat[0] < 0 || need != mdat[1] - mdat[0]) {
            throw new IOException("fragment sizes do not match its data");
        }
        if (entries.isEmpty()) {
            return;
        }
        if (samples.isEmpty()) {
            out.write(new byte[HEAD_BYTES]);
            index.begin(path.getFileName().toString(), picture, details);
        }
        out.write(frag, mdat[0], mdat[1] - mdat[0]);
        entries.forEach(this::count);
        index.add(entries);
    }

    private void count(long[] sample) {
        samples.add(sample);
        bytes += sample[0];
        total += sample[1];
    }

    private byte[] moov(long dataOffset) {
        H264.SpsInfo info = picture.info();
        int ts = Live.TIMESCALE;
        long durMs = total * 1000 / ts;
        byte[] mvhd =
                fullBox(
                        "mvhd",
                        0,
                        0,
                        u32(0),
                        u32(0),
                        u32(1000),
                        u32(durMs),
                        u32(0x00010000),
                        u16(0x0100),
                        new byte[10],
                        Fmp4.UNITY,
                        new byte[24],
                        u32(2));
        byte[] tkhd =
                fullBox(
                        "tkhd",
                        0,
                        3,
                        u32(0),
                        u32(0),
                        u32(1),
                        u32(0),
                        u32(durMs),
                        new byte[8],
                        u16(0),
                        u16(0),
                        u16(0),
                        u16(0),
                        Fmp4.UNITY,
                        u32((long) info.width() << 16),
                        u32((long) info.height() << 16));
        byte[] mdhd = fullBox("mdhd", 1, 0, u64(0), u64(0), u32(ts), u64(total), u16(0x55c4), u16(0));
        byte[] hdlr = fullBox("hdlr", 0, 0, u32(0), "vide".getBytes(StandardCharsets.US_ASCII), new byte[HDLR_RESERVED_BYTES],
                "VideoHandler\0".getBytes(StandardCharsets.US_ASCII));
        byte[] vmhd = fullBox("vmhd", 0, 1, new byte[8]);
        byte[] dinf = box("dinf", fullBox("dref", 0, 0, u32(1), fullBox("url ", 0, 1)));
        byte[] avc1 = box("avc1", new byte[6], u16(1), new byte[16], u16(info.width()), u16(info.height()), u32(0x00480000),
                u32(0x00480000), u32(0), u16(1), new byte[32], u16(0x18), u16(0xffff), Fmp4.avcC(picture.sps(), picture.pps()));
        java.io.ByteArrayOutputStream stts = new java.io.ByteArrayOutputStream();
        int runs = 0;
        for (int i = 0; i < samples.size(); ) {
            int j = i;
            while (j < samples.size() && samples.get(j)[1] == samples.get(i)[1]) {
                j++;
            }
            stts.writeBytes(cat(u32(j - i), u32(samples.get(i)[1])));
            runs++;
            i = j;
        }
        java.io.ByteArrayOutputStream stss = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream sizes = new java.io.ByteArrayOutputStream();
        int keys = 0;
        for (int i = 0; i < samples.size(); i++) {
            if (samples.get(i)[2] == 1) {
                stss.writeBytes(u32(i + 1));
                keys++;
            }
            sizes.writeBytes(u32(samples.get(i)[0]));
        }
        byte[] stbl = box("stbl", fullBox("stsd", 0, 0, u32(1), avc1),
                fullBox("stts", 0, 0, u32(runs), stts.toByteArray()),
                fullBox("stss", 0, 0, u32(keys), stss.toByteArray()),
                fullBox("stsc", 0, 0, u32(1), u32(1), u32(samples.size()), u32(1)),
                fullBox("stsz", 0, 0, u32(0), u32(samples.size()), sizes.toByteArray()),
                fullBox("co64", 0, 0, u32(1), u64(dataOffset)));
        byte[] trak = box("trak", tkhd, box("mdia", mdhd, hdlr, box("minf", vmhd, dinf, stbl)));
        return box("moov", mvhd, trak);
    }

    /** Finishes the file in place of a temporary one, or deletes everything when nothing was recorded. */
    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try (index) {
            out.close();
            if (samples.isEmpty()) {
                throw new NothingRecordedException();
            }
            try {
                saveWithIndexInFront();
            } catch (IOException e) {
                saveWithIndexAtEnd(e);
            }
        } finally {
            Files.deleteIfExists(data);
        }
    }

    private void saveWithIndexInFront() throws IOException {
        dropPartialFrame();
        byte[] moov = moov(0);
        moov = moov(HEAD_BYTES + moov.length);
        Path whole = Files.createTempFile(path.getParent(), COPY_PREFIX, WORKING_SUFFIX);
        try {
            try (InputStream recorded = Files.newInputStream(data); OutputStream to = Files.newOutputStream(whole)) {
                to.write(cat(FTYP, moov, mediaHeader()));
                recorded.skipNBytes(HEAD_BYTES);
                recorded.transferTo(to);
            }
            Files.move(whole, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(whole);
        }
    }

    // A full disk has no room for a copy, so the last frames make room for the index in the file that is already there.
    private void saveWithIndexAtEnd(IOException reason) throws IOException {
        try (FileChannel file = FileChannel.open(data, StandardOpenOption.WRITE)) {
            byte[] moov = moov(HEAD_BYTES);
            while (HEAD_BYTES + bytes + moov.length + DETAILS_ROOM_BYTES > file.size()) {
                if (samples.size() == 1) {
                    throw reason;
                }
                long[] last = samples.removeLast();
                bytes -= last[0];
                total -= last[1];
                moov = moov(HEAD_BYTES);
            }
            write(file, cat(FTYP, mediaHeader()), 0);
            write(file, moov, HEAD_BYTES + bytes);
            file.truncate(HEAD_BYTES + bytes + moov.length);
        }
        Files.move(data, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void write(FileChannel file, byte[] content, long position) throws IOException {
        ByteBuffer left = ByteBuffer.wrap(content);
        while (left.hasRemaining()) {
            file.write(left, position + left.position());
        }
    }

    // The header of the box with the video, whose size has the 64-bit form.
    private byte[] mediaHeader() {
        return cat(u32(1), "mdat".getBytes(StandardCharsets.US_ASCII), u64(bytes + MEDIA_HEADER_BYTES));
    }

    /** Cuts off what a failed write left after the last whole frame. */
    private void dropPartialFrame() throws IOException {
        try (FileChannel file = FileChannel.open(data, StandardOpenOption.WRITE)) {
            file.truncate(HEAD_BYTES + bytes);
        }
    }

    /** Thrown when a recording ends before its first frame. */
    public static final class NothingRecordedException extends IOException {
        private static final long serialVersionUID = 1L;

        NothingRecordedException() {
            super("nothing was recorded");
        }
    }

    /** True for the files that a recording needs until it is saved. */
    public static boolean isWorkingFile(Path p) {
        String name = p.getFileName().toString();
        return (name.startsWith(WORKING_PREFIX) || name.startsWith(COPY_PREFIX)) && name.endsWith(WORKING_SUFFIX);
    }
}
