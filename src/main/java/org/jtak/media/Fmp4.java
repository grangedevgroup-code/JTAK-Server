package org.jtak.media;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Fragmented MP4 (ISO BMFF) boxes for H.264, which browsers play through Media Source Extensions or HLS. */
public final class Fmp4 {
    // The iso5 brand version and the reserved bytes of a handler box, as the MP4 format writes them.
    private static final int FTYP_MINOR_VERSION = 512;
    private static final int HDLR_RESERVED_BYTES = 12;
    private Fmp4() {
    }

    /** One coded picture in length-prefixed form with its duration in timescale units. */
    public record Sample(byte[] data, int duration, boolean key) {
    }

    static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    static byte[] box(String type, byte[]... parts) {
        byte[] body = cat(parts);
        return cat(u32(8 + body.length), type.getBytes(StandardCharsets.US_ASCII), body);
    }

    static byte[] fullBox(String type, int version, int flags, byte[]... parts) {
        return box(
                type,
                cat(
                        new byte[] {
                            (byte) version, (byte) (flags >> 16), (byte) (flags >> 8), (byte) flags
                        },
                        cat(parts)));
    }

    static byte[] u16(int v) {
        return new byte[] {(byte) (v >> 8), (byte) v};
    }

    static byte[] u32(long v) {
        return ByteBuffer.allocate(4).putInt((int) v).array();
    }

    static byte[] u64(long v) {
        return ByteBuffer.allocate(8).putLong(v).array();
    }

    static final byte[] UNITY =
            cat(
                    u32(0x00010000),
                    u32(0),
                    u32(0),
                    u32(0),
                    u32(0x00010000),
                    u32(0),
                    u32(0),
                    u32(0),
                    u32(0x40000000));

    static byte[] avcC(byte[] sps, byte[] pps) {
        return box("avcC", new byte[] {1, sps[1], sps[2], sps[3], (byte) 0xff, (byte) 0xe1}, u16(sps.length), sps,
                new byte[] {1}, u16(pps.length), pps);
    }

    /** The movie header a player needs before any fragment. */
    public static byte[] init(byte[] sps, byte[] pps, H264.SpsInfo info, int timescale) {
        int w = info.width();
        int h = info.height();
        byte[] ftyp =
                box(
                        "ftyp",
                        "iso5".getBytes(StandardCharsets.US_ASCII),
                        u32(FTYP_MINOR_VERSION),
                        "iso5iso6mp41avc1".getBytes(StandardCharsets.US_ASCII));
        byte[] mvhd =
                fullBox(
                        "mvhd",
                        0,
                        0,
                        u32(0),
                        u32(0),
                        u32(1000),
                        u32(0),
                        u32(0x00010000),
                        u16(0x0100),
                        new byte[10],
                        UNITY,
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
                        u32(0),
                        new byte[8],
                        u16(0),
                        u16(0),
                        u16(0),
                        u16(0),
                        UNITY,
                        u32((long) w << 16),
                        u32((long) h << 16));
        byte[] mdhd = fullBox("mdhd", 0, 0, u32(0), u32(0), u32(timescale), u32(0), u16(0x55c4), u16(0));
        byte[] hdlr = fullBox("hdlr", 0, 0, u32(0), "vide".getBytes(StandardCharsets.US_ASCII), new byte[HDLR_RESERVED_BYTES],
                "VideoHandler\0".getBytes(StandardCharsets.US_ASCII));
        byte[] vmhd = fullBox("vmhd", 0, 1, new byte[8]);
        byte[] dinf = box("dinf", fullBox("dref", 0, 0, u32(1), fullBox("url ", 0, 1)));
        byte[] avc1 =
                box(
                        "avc1",
                        new byte[6],
                        u16(1),
                        new byte[16],
                        u16(w),
                        u16(h),
                        u32(0x00480000),
                        u32(0x00480000),
                        u32(0),
                        u16(1),
                        new byte[32],
                        u16(0x18),
                        u16(0xffff),
                        avcC(sps, pps));
        byte[] stbl = box("stbl", fullBox("stsd", 0, 0, u32(1), avc1), fullBox("stts", 0, 0, u32(0)), fullBox("stsc", 0, 0, u32(0)),
                fullBox("stsz", 0, 0, u32(0), u32(0)), fullBox("stco", 0, 0, u32(0)));
        byte[] trak = box("trak", tkhd, box("mdia", mdhd, hdlr, box("minf", vmhd, dinf, stbl)));
        byte[] mvex = box("mvex", fullBox("trex", 0, 0, u32(1), u32(1), u32(0), u32(0), u32(0)));
        return cat(ftyp, box("moov", mvhd, trak, mvex));
    }

    /** One movie fragment holding these samples, starting at the given decode time. */
    public static byte[] fragment(long seq, long baseTime, List<Sample> samples) {
        ByteArrayOutputStream entries = new ByteArrayOutputStream();
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (Sample s : samples) {
            entries.writeBytes(u32(s.duration() & 0xffffffffL));
            entries.writeBytes(u32(s.data().length));
            entries.writeBytes(u32(s.key() ? 0x02000000 : 0x01010000));
            data.writeBytes(s.data());
        }
        byte[] moof = moof(seq, baseTime, samples.size(), 0, entries.toByteArray());
        moof = moof(seq, baseTime, samples.size(), moof.length + 8, entries.toByteArray());
        byte[] payload = data.toByteArray();
        return cat(moof, u32(8 + payload.length), "mdat".getBytes(StandardCharsets.US_ASCII), payload);
    }

    private static byte[] moof(long seq, long baseTime, int count, int offset, byte[] entries) {
        int trunFlags = 0x000001 | 0x000100 | 0x000200 | 0x000400;
        byte[] mfhd = fullBox("mfhd", 0, 0, u32(seq));
        byte[] tfhd = fullBox("tfhd", 0, 0x020000, u32(1));
        byte[] tfdt = fullBox("tfdt", 1, 0, u64(baseTime));
        byte[] trun = fullBox("trun", 0, trunFlags, u32(count), u32(offset), entries);
        return box("moof", mfhd, box("traf", tfhd, tfdt, trun));
    }

    /** NAL units joined with four-byte length prefixes, as MP4 stores them. */
    public static byte[] avcc(List<byte[]> nalus) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] n : nalus) {
            out.writeBytes(u32(n.length));
            out.writeBytes(n);
        }
        return out.toByteArray();
    }
}
