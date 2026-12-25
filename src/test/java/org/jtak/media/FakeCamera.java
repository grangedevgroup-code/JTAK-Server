package org.jtak.media;

import java.util.Arrays;
import java.util.HexFormat;

/** An H.264 stream whose frames a test sends one at a time. */
public final class FakeCamera {
    public static final byte KEY_FRAME = 0x65;
    public static final byte OTHER_FRAME = 0x41;
    private static final byte[] SPS = HexFormat.of().parseHex("6764001eacd940a02ff97011000003000100000300320f162d96");
    private static final byte[] PPS = HexFormat.of().parseHex("68ebe3cb22c0");
    private static final int FRAME_TICKS = 3600;
    private static final int FRAME_BYTES = 100;
    private static final int H264_PAYLOAD = 96;

    public final Registry.Stream stream;
    private int sequence;
    private long time;

    public FakeCamera(Registry registry, String path) {
        Sdp.Track track = new Sdp.Track();
        track.media = "video";
        track.codec = "H264";
        Sdp.Description description = new Sdp.Description();
        description.tracks.add(track);
        stream = registry.publish(path, description, "", "test");
    }

    private void unit(byte[] nalu, boolean isLast) {
        stream.write(new Packet(0, false, Rtp.marshal(new Rtp.Header(isLast, H264_PAYLOAD, sequence++, time, 1), nalu)));
    }

    public void frame(byte kind) {
        if (kind == KEY_FRAME) {
            unit(SPS, false);
            unit(PPS, false);
        }
        byte[] slice = new byte[FRAME_BYTES];
        Arrays.fill(slice, (byte) 1);
        slice[0] = kind;
        unit(slice, true);
        time += FRAME_TICKS;
    }
}
