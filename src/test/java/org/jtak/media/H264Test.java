package org.jtak.media;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Picture sizes from parameter sets, and pictures joined from packets that were lost or damaged. */
class H264Test {
    private static final int HIGH = 100;
    private static final int BASELINE = 66;
    private static final int FRAGMENT = 28;
    private static final int FRAGMENT_START = 0x80;
    private static final int FRAGMENT_END = 0x40;

    /** Writes a parameter set bit by bit. */
    private static final class Bits {
        private final StringBuilder bits = new StringBuilder();

        Bits bit(int... values) {
            for (int v : values) {
                bits.append(v);
            }
            return this;
        }

        Bits unsigned(long... values) {
            for (long v : values) {
                String binary = Long.toBinaryString(v + 1);
                bits.append("0".repeat(binary.length() - 1)).append(binary);
            }
            return this;
        }

        Bits signed(long... values) {
            for (long v : values) {
                unsigned(v > 0 ? 2 * v - 1 : -2 * v);
            }
            return this;
        }

        byte[] sps(int profile) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.writeBytes(new byte[] {0x67, (byte) profile, 0, 30});
            bits.append('1').append("0".repeat((8 - bits.length() % 8) % 8));
            int zeros = 0;
            for (int i = 0; i < bits.length(); i += 8) {
                int b = bits.substring(i, i + 8).chars().reduce(0, (read, bit) -> read * 2 + bit - '0');
                if (zeros == 2 && b <= 3) {
                    out.write(3);
                    zeros = 0;
                }
                zeros = b == 0 ? zeros + 1 : 0;
                out.write(b);
            }
            return out.toByteArray();
        }
    }

    private static Bits plainStart() {
        return new Bits().unsigned(0, 0, 2, 1).bit(0);
    }

    private static void assertSize(int width, int height, byte[] sps) {
        H264.SpsInfo info = H264.parseSps(sps);
        assertEquals(width + "x" + height, info.width() + "x" + info.height());
    }

    @Test
    void scalingListsAndOrderCountsAreSkipped() {
        for (int chroma : new int[] {1, 3}) {
            Bits b = new Bits().unsigned(0, chroma);
            if (chroma == 3) {
                b.bit(0);
            }
            b.unsigned(0, 0).bit(0, 1);
            int lists = chroma == 3 ? 12 : 8;
            for (int i = 0; i < lists; i++) {
                switch (i % 3) {
                    case 0 -> b.bit(0);
                    case 1 -> b.bit(1).signed(-8);
                    default -> b.bit(1).signed(new long[i < 6 ? 16 : 64]);
                }
            }
            b.unsigned(0, 1).bit(0).signed(-1, 2).unsigned(2).signed(3, -3).unsigned(1).bit(0);
            assertSize(1920, 1088, b.unsigned(119, 67).bit(1, 1, 0).sps(HIGH));
        }
    }

    @Test
    void croppingDependsOnTheColorFormat() {
        byte[] gray = new Bits().unsigned(0, 0, 0, 0).bit(0, 0).unsigned(0, 0, 0, 1).bit(0).unsigned(39, 29).bit(1, 1, 1).unsigned(3, 4, 5, 6).sps(HIGH);
        assertSize(640 - 7, 480 - 11, gray);
        assertSize(640 - 14, 480 - 44, plainStart().unsigned(39, 14).bit(0, 1, 1, 1).unsigned(3, 4, 5, 6).sps(BASELINE));
    }

    @Test
    void brokenParameterSetsAreRefused() {
        List<byte[]> broken = List.of(
                new byte[] {0x67, BASELINE, 0},
                new byte[] {0x67, BASELINE, 0, 30, -1},
                new byte[] {0x67, BASELINE, 0, 30, 0, 0, 0, 0, 0, 1},
                new Bits().unsigned(0, 0, 1).bit(0).signed(0, 0).unsigned(256).sps(BASELINE),
                plainStart().unsigned(5000, 10).bit(1, 1, 0).sps(BASELINE),
                plainStart().unsigned(0, 0).bit(1, 1, 1).unsigned(8, 8, 0, 0).sps(BASELINE));
        for (byte[] sps : broken) {
            assertThrows(IllegalArgumentException.class, () -> H264.parseSps(sps));
        }
    }

    /** Collects the pictures joined from packets with rising sequence numbers. */
    private static final class Joined {
        final List<H264.AccessUnit> pictures = new ArrayList<>();
        final H264.Depacketizer from = new H264.Depacketizer(pictures::add);
        int seq = 0xfffe;

        void push(long time, boolean isLast, int... payload) {
            byte[] b = new byte[payload.length];
            for (int i = 0; i < b.length; i++) {
                b[i] = (byte) payload[i];
            }
            push(time, isLast, b);
        }

        void push(long time, boolean isLast, byte[] payload) {
            from.push(new Rtp.Header(isLast, 96, seq, time, 1), payload);
            seq = (seq + 1) & 0xffff;
        }
    }

    @Test
    void aPictureEndsWhenTheNextOneStarts() {
        Joined j = new Joined();
        j.push(1, false, 1, 10);
        j.push(1, false);
        j.push(2, false, 5, 20);
        j.push(3, true, 9, 30);
        assertEquals(2, j.pictures.size(), "a picture with only a delimiter is nothing to show");
        assertArrayEquals(new byte[] {1, 10}, j.pictures.getFirst().nalus().getFirst());
        assertEquals(true, j.pictures.get(1).key());
    }

    @Test
    void aPictureWithALostPieceIsDropped() {
        Joined j = new Joined();
        j.push(1, false, FRAGMENT, FRAGMENT_START | 5, 1);
        j.seq++;
        j.push(1, true, FRAGMENT, FRAGMENT_END | 5, 3);
        j.push(2, false, FRAGMENT, FRAGMENT_START | 5, 1);
        j.push(2, true, FRAGMENT, FRAGMENT_END | 5, 2);
        assertEquals(1, j.pictures.size());
        assertArrayEquals(new byte[] {5, 1, 2}, j.pictures.getFirst().nalus().getFirst());
    }

    @Test
    void piecesPackedTogetherAreReadUntilOneIsCut() {
        Joined j = new Joined();
        int packed = 24;
        j.push(1, true, packed, 0, 2, 5, 1, 0, 0, 0, 1, 1, 0, 9, 1);
        assertEquals(1, j.pictures.size());
        assertEquals(List.of("[5, 1]", "[1]"), j.pictures.getFirst().nalus().stream().map(java.util.Arrays::toString).toList());
        assertTrue(j.pictures.getFirst().key());
    }

    @Test
    void aPictureKeepsOnlyWhatFits() {
        Joined j = new Joined();
        byte[] large = new byte[H264.MAX_AU_BYTES];
        large[0] = 1;
        j.push(1, false, large);
        j.push(1, true, 1, 2);
        assertEquals(1, j.pictures.getFirst().nalus().size());
    }

    @Test
    void packetsOfNoUseAreSkipped() {
        Joined j = new Joined();
        j.push(1, false, 0, 1);
        j.push(1, false, 30, 1);
        j.push(1, false, FRAGMENT);
        j.push(1, true, 5, 1);
        assertEquals(List.of("[5, 1]"), j.pictures.getFirst().nalus().stream().map(java.util.Arrays::toString).toList());
    }

    @Test
    void aPictureThatNeverEndsIsDropped() {
        Joined j = new Joined();
        byte[] piece = new byte[1 << 16];
        piece[0] = FRAGMENT;
        piece[1] = (byte) (FRAGMENT_START | 5);
        j.push(1, false, piece);
        piece[1] = 5;
        for (int sent = 0; sent <= H264.MAX_AU_BYTES; sent += piece.length) {
            j.push(1, false, piece);
        }
        j.push(1, true, FRAGMENT, FRAGMENT_END | 5, 1);
        assertEquals(0, j.pictures.size());
    }
}
