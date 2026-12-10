package org.jtak.media;

import java.util.Arrays;

/** Reads and writes RTP packet headers (RFC 3550). */
public final class Rtp {
    // An RTP header is 12 bytes plus 4 for each contributing source, and the version field is always 2.
    private static final int HEADER_BYTES = 12;
    private static final int CSRC_BYTES = 4;
    private static final int VERSION = 2;
    private Rtp() {
    }

    /** The fixed header fields and the payload of one RTP packet. */
    public record Header(boolean marker, int payloadType, int seq, long timestamp, long ssrc) {
    }

    /** A parsed packet, or null when it is too short or not RTP version 2. */
    public record Parsed(Header header, byte[] payload) {
    }

    public static Parsed parse(byte[] pkt) {
        if (pkt.length < HEADER_BYTES || (pkt[0] & 0xff) >> 6 != VERSION) {
            return null;
        }
        int cc = pkt[0] & 0x0f;
        boolean marker = (pkt[1] & 0x80) != 0;
        int pt = pkt[1] & 0x7f;
        int seq = (pkt[2] & 0xff) << 8 | pkt[3] & 0xff;
        long ts = u32(pkt, 4);
        long ssrc = u32(pkt, 8);
        int off = HEADER_BYTES + cc * CSRC_BYTES;
        if (pkt.length < off) {
            return null;
        }
        if ((pkt[0] & 0x10) != 0) {
            if (pkt.length < off + 4) {
                return null;
            }
            off += 4 + ((pkt[off + 2] & 0xff) << 8 | pkt[off + 3] & 0xff) * 4;
            if (pkt.length < off) {
                return null;
            }
        }
        int end = pkt.length;
        if ((pkt[0] & 0x20) != 0) {
            int pad = pkt[end - 1] & 0xff;
            if (pad == 0 || end - pad < off) {
                return null;
            }
            end -= pad;
        }
        return new Parsed(new Header(marker, pt, seq, ts, ssrc), Arrays.copyOfRange(pkt, off, end));
    }

    static long u32(byte[] b, int o) {
        return (long) (b[o] & 0xff) << 24 | (b[o + 1] & 0xff) << 16 | (b[o + 2] & 0xff) << 8 | b[o + 3] & 0xff;
    }

    public static byte[] marshal(Header h, byte[] payload) {
        byte[] out = new byte[HEADER_BYTES + payload.length];
        out[0] = (byte) 0x80;
        out[1] = (byte) (h.payloadType() & 0x7f | (h.marker() ? 0x80 : 0));
        out[2] = (byte) (h.seq() >> 8);
        out[3] = (byte) h.seq();
        for (int i = 0; i < 4; i++) {
            out[4 + i] = (byte) (h.timestamp() >> (24 - 8 * i));
            out[8 + i] = (byte) (h.ssrc() >> (24 - 8 * i));
        }
        System.arraycopy(payload, 0, out, HEADER_BYTES, payload.length);
        return out;
    }
}
