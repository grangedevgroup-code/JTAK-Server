package org.jtak.media;

/** One RTP or RTCP packet for a track of a stream. */
public record Packet(int track, boolean rtcp, byte[] data) {
}
