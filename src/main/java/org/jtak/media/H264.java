package org.jtak.media;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/** H.264 over RTP (RFC 6184) and the parts of the sequence parameter set a player needs. */
public final class H264 {
    static final int IDR = 5;
    static final int SPS = 7;
    static final int PPS = 8;
    static final int AUD = 9;
    static final int STAP_A = 24;
    // NAL unit types 1 to 23 each carry one whole unit.
    static final int LAST_SINGLE_NAL_TYPE = 23;
    private static final int MAX_EXP_GOLOMB_ZEROS = 31;
    private static final int MAX_PICTURE_SIZE_PX = 16384;
    // Profiles whose parameter set adds chroma format, bit depth and scaling list fields.
    private static final Set<Integer> HIGH_PROFILES =
            Set.of(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135);
    static final int FU_A = 28;
    static final int MAX_AU_BYTES = 8 << 20;

    private H264() {
    }

    /** The NAL units of one picture with its RTP timestamp. */
    public record AccessUnit(long timestamp, List<byte[]> nalus, boolean key) {
    }

    /** Joins RTP packets back into access units, dropping fragments that lost a packet. */
    public static final class Depacketizer {
        public final Consumer<AccessUnit> onAu;
        public volatile byte[] sps;
        public volatile byte[] pps;
        private ByteArrayOutputStream fu;
        private final List<byte[]> nalus = new ArrayList<>();
        private int size;
        private long ts;
        private boolean have;
        private int lastSeq = -1;

        public Depacketizer(Consumer<AccessUnit> onAu) {
            this.onAu = onAu;
        }

        /** The bytes of the picture that is not complete yet. */
        public long waitingBytes() {
            return size + (fu == null ? 0 : fu.size());
        }

        /** Forgets the picture that is not complete yet. */
        public void clear() {
            fu = null;
            nalus.clear();
            size = 0;
            have = false;
        }

        private void flush() {
            if (nalus.isEmpty()) {
                have = false;
                return;
            }
            List<byte[]> out = new ArrayList<>();
            boolean key = false;
            for (byte[] n : nalus) {
                switch (n[0] & 0x1f) {
                    case SPS -> sps = n;
                    case PPS -> pps = n;
                    case IDR -> key = true;
                    case AUD -> {
                        continue;
                    }
                    default -> {
                    }
                }
                out.add(n);
            }
            nalus.clear();
            size = 0;
            have = false;
            if (!out.isEmpty()) {
                onAu.accept(new AccessUnit(ts, out, key));
            }
        }

        private void add(byte[] n) {
            if (n.length == 0 || size + n.length > MAX_AU_BYTES) {
                return;
            }
            nalus.add(n);
            size += n.length;
        }

        public void push(Rtp.Header h, byte[] payload) {
            if (lastSeq >= 0 && h.seq() != ((lastSeq + 1) & 0xffff)) {
                fu = null;
            }
            lastSeq = h.seq();
            if (have && h.timestamp() != ts) {
                flush();
            }
            if (payload.length == 0) {
                return;
            }
            ts = h.timestamp();
            have = true;
            int t = payload[0] & 0x1f;
            if (t >= 1 && t <= LAST_SINGLE_NAL_TYPE) {
                add(payload.clone());
            } else if (t == STAP_A) {
                int p = 1;
                while (p + 2 <= payload.length) {
                    int n = (payload[p] & 0xff) << 8 | payload[p + 1] & 0xff;
                    p += 2;
                    if (n > payload.length - p) {
                        break;
                    }
                    add(Arrays.copyOfRange(payload, p, p + n));
                    p += n;
                }
            } else if (t == FU_A && payload.length >= 2) {
                int ind = payload[0] & 0xff;
                int hdr = payload[1] & 0xff;
                if ((hdr & 0x80) != 0) {
                    fu = new ByteArrayOutputStream();
                    fu.write(ind & 0xe0 | hdr & 0x1f);
                    fu.write(payload, 2, payload.length - 2);
                } else if (fu != null) {
                    if (fu.size() + payload.length > MAX_AU_BYTES) {
                        fu = null;
                        return;
                    }
                    fu.write(payload, 2, payload.length - 2);
                }
                if ((hdr & 0x40) != 0 && fu != null) {
                    add(fu.toByteArray());
                    fu = null;
                }
            }
            if (h.marker()) {
                flush();
            }
        }
    }

    /** The profile, level and picture size from a sequence parameter set. */
    public record SpsInfo(int profile, int compat, int level, int width, int height) {
        public String codec() {
            return String.format("avc1.%02X%02X%02X", profile, compat, level);
        }
    }

    static final class Bits {
        private final byte[] b;
        private int pos;

        Bits(byte[] b) {
            this.b = b;
        }

        int bit() {
            if (pos >= b.length * 8) {
                throw new IllegalArgumentException("sps too short");
            }
            int v = (b[pos / 8] >> (7 - pos % 8)) & 1;
            pos++;
            return v;
        }

        long bits(int n) {
            long v = 0;
            for (int i = 0; i < n; i++) {
                v = v << 1 | bit();
            }
            return v;
        }

        long ue() {
            int zeros = 0;
            while (bit() == 0) {
                if (++zeros > MAX_EXP_GOLOMB_ZEROS) {
                    throw new IllegalArgumentException("bad exp-golomb value");
                }
            }
            return (1L << zeros) - 1 + bits(zeros);
        }

        long se() {
            long v = ue();
            return v % 2 == 1 ? (v + 1) / 2 : -(v / 2);
        }
    }

    static byte[] unescape(byte[] b, int from) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(b.length);
        int zeros = 0;
        for (int i = from; i < b.length; i++) {
            int c = b[i] & 0xff;
            if (zeros >= 2 && c == 3) {
                zeros = 0;
                continue;
            }
            zeros = c == 0 ? zeros + 1 : 0;
            out.write(c);
        }
        return out.toByteArray();
    }

    // Reads the parameter set field by field in the order the H.264 standard defines, so its
    // numbers are the standard's.
    @SuppressWarnings("checkstyle:magicnumber")
    public static SpsInfo parseSps(byte[] sps) {
        if (sps.length < 4) {
            throw new IllegalArgumentException("sps too short");
        }
        int profile = sps[1] & 0xff;
        int compat = sps[2] & 0xff;
        int level = sps[3] & 0xff;
        Bits r = new Bits(unescape(sps, 4));
        r.ue();
        long chroma = 1;
        if (HIGH_PROFILES.contains(profile)) {
            chroma = r.ue();
            if (chroma == 3) {
                r.bit();
            }
            r.ue();
            r.ue();
            r.bit();
            if (r.bit() == 1) {
                int n = chroma == 3 ? 12 : 8;
                for (int i = 0; i < n; i++) {
                    if (r.bit() == 1) {
                        int size = i >= 6 ? 64 : 16;
                        long last = 8;
                        long next = 8;
                        for (int j = 0; j < size; j++) {
                            if (next != 0) {
                                next = (last + r.se() + 256) % 256;
                            }
                            if (next != 0) {
                                last = next;
                            }
                        }
                    }
                }
            }
        }
        r.ue();
        long poc = r.ue();
        if (poc == 0) {
            r.ue();
        } else if (poc == 1) {
            r.bit();
            r.se();
            r.se();
            long n = r.ue();
            if (n > 255) {
                throw new IllegalArgumentException("bad sps");
            }
            for (long i = 0; i < n; i++) {
                r.se();
            }
        }
        r.ue();
        r.bit();
        long wmbs = r.ue();
        long hmbs = r.ue();
        int frameOnly = r.bit();
        if (frameOnly == 0) {
            r.bit();
        }
        r.bit();
        long width = (wmbs + 1) * 16;
        long height = (2 - frameOnly) * (hmbs + 1) * 16;
        if (r.bit() == 1) {
            long l = r.ue();
            long rr = r.ue();
            long t = r.ue();
            long b = r.ue();
            long cx = 2;
            long cy = 2L * (2 - frameOnly);
            if (chroma == 0) {
                cx = 1;
                cy = 2 - frameOnly;
            } else if (chroma == 3) {
                cx = 1;
                cy = 2 - frameOnly;
            } else if (chroma == 2) {
                cy = 2 - frameOnly;
            }
            width -= (l + rr) * cx;
            height -= (t + b) * cy;
        }
        if (width <= 0 || height <= 0 || width > MAX_PICTURE_SIZE_PX || height > MAX_PICTURE_SIZE_PX) {
            throw new IllegalArgumentException("bad picture size");
        }
        return new SpsInfo(profile, compat, level, (int) width, (int) height);
    }

    /** Splits an access unit into RTP packets no larger than the MTU, using FU-A for big NAL units. */
    public static List<byte[]> packetize(AccessUnit au, int pt, long ssrc, int[] seq, int mtu) {
        List<byte[]> out = new ArrayList<>();
        for (int i = 0; i < au.nalus().size(); i++) {
            byte[] n = au.nalus().get(i);
            boolean last = i == au.nalus().size() - 1;
            if (n.length <= mtu) {
                out.add(Rtp.marshal(new Rtp.Header(last, pt, seq[0], au.timestamp(), ssrc), n));
                seq[0] = (seq[0] + 1) & 0xffff;
                continue;
            }
            int ind = n[0] & 0xe0 | FU_A;
            int typ = n[0] & 0x1f;
            int off = 1;
            boolean first = true;
            while (off < n.length) {
                int chunk = Math.min(n.length - off, mtu - 2);
                boolean end = off + chunk == n.length;
                byte[] p = new byte[2 + chunk];
                p[0] = (byte) ind;
                p[1] = (byte) (typ | (first ? 0x80 : 0) | (end ? 0x40 : 0));
                System.arraycopy(n, off, p, 2, chunk);
                out.add(Rtp.marshal(new Rtp.Header(last && end, pt, seq[0], au.timestamp(), ssrc), p));
                seq[0] = (seq[0] + 1) & 0xffff;
                off += chunk;
                first = false;
            }
        }
        return out;
    }
}
