package org.jtak.media;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/** An H.264 stream whose frames a test sends one at a time. */
public final class FakeCamera {
    public static final byte KEY_FRAME = 0x65;
    public static final byte OTHER_FRAME = 0x41;
    private static final byte[] SPS = HexFormat.of().parseHex("6764001eacd940a02ff97011000003000100000300320f162d96");
    private static final byte[] PPS = HexFormat.of().parseHex("68ebe3cb22c0");
    private static final int CLOCK_HZ = 90_000;
    private static final int FRAME_TICKS = 3600;
    private static final int FRAME_BYTES = 100;
    // The largest slice that fits in one RTP packet of a TCP camera.
    private static final int BIG_FRAME_BYTES = 60_000;
    private static final int PARTS_OF_HUGE_FRAME = 20;
    private static final int H264_PAYLOAD = 96;
    private static final int NUMBER_AT = 8;
    // The letters mdat, which mark the video in an MP4 file.
    private static final int VIDEO_BOX = 0x6d646174;

    public final Registry.Stream stream;
    private int sequence;
    private long time;

    public FakeCamera(Registry registry, String path) {
        this(registry.publish(path, video(), "", "test"));
    }

    private FakeCamera(Registry.Stream stream) {
        this.stream = stream;
    }

    /** A camera whose stream has a name that the registry would refuse. */
    public static FakeCamera unlisted(String name) {
        return new FakeCamera(new Registry.Stream(name, video(), "", "test", null));
    }

    private static Sdp.Description video() {
        Sdp.Track track = new Sdp.Track();
        track.media = "video";
        track.codec = "H264";
        Sdp.Description description = new Sdp.Description();
        description.tracks.add(track);
        return description;
    }

    private void unit(byte[] nalu, boolean isLast) {
        stream.write(new Packet(0, false, Rtp.marshal(new Rtp.Header(isLast, H264_PAYLOAD, sequence++, time, 1), nalu)));
    }

    public void frame(byte kind) {
        picture(kind, FRAME_BYTES);
    }

    public void bigFrame(byte kind) {
        picture(kind, BIG_FRAME_BYTES);
    }

    /** Sends a picture of more than a megabyte in many packets. */
    public void hugeFrame(byte kind) {
        for (int part = 1; part <= PARTS_OF_HUGE_FRAME; part++) {
            unit(slice(kind, BIG_FRAME_BYTES), part == PARTS_OF_HUGE_FRAME);
        }
        time += FRAME_TICKS;
    }

    /** Sends a key frame whose picture settings cannot be read. */
    public void unreadableKeyFrame() {
        unit(new byte[] {SPS[0], 1}, false);
        unit(PPS, false);
        unit(new byte[] {KEY_FRAME, 1, 1}, true);
        time += FRAME_TICKS;
    }

    /** Sends a key frame with only one of its two picture settings. */
    public void halfKeyFrame(boolean hasFirst) {
        unit(hasFirst ? SPS : PPS, false);
        bareKeyFrame();
    }

    /** Sends a key frame without picture settings. */
    public void bareKeyFrame() {
        unit(slice(KEY_FRAME, FRAME_BYTES), true);
        time += FRAME_TICKS;
    }

    /** Lets this much time of the camera's clock pass before the next frame. */
    public void pass(int seconds) {
        time += (long) seconds * CLOCK_HZ - FRAME_TICKS;
    }

    /** Ends the view that viewers and recordings share, as an unexpected error would. */
    public void breakView() {
        Live.of(stream).stopped = true;
    }

    /** Ends the view for its viewers while the camera goes on. */
    public void endView() {
        Live.of(stream).leave();
    }

    /** How many people and recordings watch this camera. */
    public int viewers() {
        return Live.of(stream).viewers();
    }

    /** Sends a packet that is too short to be video. */
    public void brokenPacket() {
        stream.write(new Packet(0, false, new byte[] {1, 2}));
    }

    /** Sends a picture that carries its number, where every tenth is a key frame. */
    public void numberedFrame(int number, boolean isBig) {
        byte[] slice = slice(number % 10 == 0 ? KEY_FRAME : OTHER_FRAME, isBig ? BIG_FRAME_BYTES : FRAME_BYTES);
        ByteBuffer.wrap(slice).putInt(NUMBER_AT, number);
        picture(slice);
    }

    /** The numbers of the pictures in a saved recording. */
    public static List<Integer> numbersIn(Path recording) throws IOException {
        List<Integer> numbers = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(recording)))) {
            int boxBytes = in.readInt();
            while (in.readInt() != VIDEO_BOX) {
                in.skipNBytes(boxBytes - 2L * Integer.BYTES);
                boxBytes = in.readInt();
            }
            long left = in.readLong() - 2L * Integer.BYTES - Long.BYTES;
            while (left > 0) {
                int unitBytes = in.readInt();
                byte[] unit = in.readNBytes(unitBytes);
                left -= Integer.BYTES + unitBytes;
                if (unit[0] == KEY_FRAME || unit[0] == OTHER_FRAME) {
                    numbers.add(ByteBuffer.wrap(unit).getInt(NUMBER_AT));
                }
            }
        }
        return numbers;
    }

    private void picture(byte kind, int bytes) {
        picture(slice(kind, bytes));
    }

    private static byte[] slice(byte kind, int bytes) {
        byte[] slice = new byte[bytes];
        Arrays.fill(slice, (byte) 1);
        slice[0] = kind;
        return slice;
    }

    private void picture(byte[] slice) {
        if (slice[0] == KEY_FRAME) {
            unit(SPS, false);
            unit(PPS, false);
        }
        unit(slice, true);
        time += FRAME_TICKS;
    }
}
