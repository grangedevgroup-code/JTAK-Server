package org.jtak.media;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

import static org.jtak.media.Fmp4.box;
import static org.jtak.media.Fmp4.cat;
import static org.jtak.media.Fmp4.fullBox;
import static org.jtak.media.Fmp4.u16;
import static org.jtak.media.Fmp4.u32;
import static org.jtak.media.Fmp4.u64;

/** Writes live fragments into an ordinary MP4 file with its index at the front, so any player can open and seek it. */
public final class Mp4Writer implements AutoCloseable {
    private static final String WORKING_PREFIX = ".recording-";
    private static final String WORKING_SUFFIX = ".tmp";
    // The iso5 brand version and the reserved bytes of a handler box, as the MP4 format writes them.
    private static final int FTYP_MINOR_VERSION = 512;
    private static final int HDLR_RESERVED_BYTES = 12;
    private final Path path;
    private final Path data;
    private final OutputStream out;
    private final byte[] sps;
    private final byte[] pps;
    private final H264.SpsInfo info;
    private final List<long[]> samples = new ArrayList<>();
    private long bytes;
    private long total;
    private boolean closed;

    public Mp4Writer(Path path, byte[] sps, byte[] pps, H264.SpsInfo info) throws IOException {
        Files.createDirectories(path.getParent());
        this.path = path;
        this.data = Files.createTempFile(path.getParent(), WORKING_PREFIX, WORKING_SUFFIX);
        this.out = Files.newOutputStream(data);
        this.sps = sps;
        this.pps = pps;
        this.info = info;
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
        out.write(frag, mdat[0], mdat[1] - mdat[0]);
        for (long[] e : entries) {
            samples.add(e);
            bytes += e[0];
            total += e[1];
        }
    }

    private byte[] moov(long dataOffset) {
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
                u32(0x00480000), u32(0), u16(1), new byte[32], u16(0x18), u16(0xffff), Fmp4.avcC(sps, pps));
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
        try {
            out.close();
            if (samples.isEmpty()) {
                throw new NothingRecordedException();
            }
            dropPartialFrame();
            byte[] ftyp =
                    box(
                            "ftyp",
                            "isom".getBytes(StandardCharsets.US_ASCII),
                            u32(FTYP_MINOR_VERSION),
                            "isomiso2avc1mp41".getBytes(StandardCharsets.US_ASCII));
            byte[] mdatHdr = cat(u32(1), "mdat".getBytes(StandardCharsets.US_ASCII), u64(bytes + 16));
            byte[] moov = moov(0);
            moov = moov(ftyp.length + moov.length + mdatHdr.length);
            Path fin = Files.createTempFile(path.getParent(), ".final-", ".tmp");
            try {
                try (OutputStream o = Files.newOutputStream(fin)) {
                    o.write(cat(ftyp, moov, mdatHdr));
                    Files.copy(data, o);
                }
                Files.move(fin, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(fin);
            }
        } finally {
            Files.deleteIfExists(data);
        }
    }

    /** Cuts off what a failed write left after the last whole frame. */
    private void dropPartialFrame() throws IOException {
        try (FileChannel file = FileChannel.open(data, StandardOpenOption.WRITE)) {
            file.truncate(bytes);
        }
    }

    /** Thrown when a recording ends before its first frame. */
    public static final class NothingRecordedException extends IOException {
        private static final long serialVersionUID = 1L;

        NothingRecordedException() {
            super("nothing was recorded");
        }
    }

    /** True for the file that holds a recording's data until the recording ends. */
    public static boolean isWorkingFile(Path p) {
        String name = p.getFileName().toString();
        return name.startsWith(WORKING_PREFIX) && name.endsWith(WORKING_SUFFIX);
    }
}
