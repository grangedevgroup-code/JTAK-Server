package org.jtak.media;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.jtak.media.Sdp.Description;
import org.jtak.media.Sdp.Track;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Descriptions from cameras that leave things out or get them wrong. */
class SdpTest {
    private static Description parse(String... lines) {
        return Sdp.parse(String.join("\r\n", lines).getBytes(StandardCharsets.UTF_8));
    }

    private static Track track(String... lines) {
        return parse(lines).tracks.getFirst();
    }

    private static String shown(Description d, String name) {
        return new String(d.marshal(name), StandardCharsets.UTF_8);
    }

    @Test
    void missingDetailsComeFromThePayloadType() {
        Track phone = track("m=audio 0 RTP/AVP 0");
        assertEquals("PCMU", phone.codec);
        Track broadcast = track("m=video 0 RTP/AVP 33");
        assertEquals("MP2T", broadcast.codec);
        assertEquals("H264", track("m=video 0 RTP/AVP 96", "a=rtpmap:96 h264/fast").codec);
        assertEquals("MP2T", track("m=video 0 RTP/AVP 33", "a=rtpmap:33 /").codec, "a codec without a name");
        assertEquals("", track("m=video 0 RTP/AVP 97", "a=rtpmap:97").codec);
        assertEquals("MPEG4-GENERIC", track("m=audio 0 RTP/AVP 96", "a=rtpmap:96 MPEG4-GENERIC/44100/2").codec);
    }

    @Test
    void brokenMediaLinesAreRefused() {
        for (String line : List.of("m=video 0 RTP/AVP", "m=video 0 RTP/AVP h264", "m=video 0 RTP/AVP -1", "m=video 0 RTP/AVP 128")) {
            assertThrows(IllegalArgumentException.class, () -> parse(line), line);
        }
        assertEquals("the description has no media", assertThrows(IllegalArgumentException.class, () -> parse("v=0", "s=empty")).getMessage());
    }

    @Test
    void unreadableLinesAreSkipped() {
        Track t = track("v=0", "x", "no equals sign", "c=IN IP4 1.2.3.4", "m=video 0 RTP/AVP 96", "c=IN IP4 1.2.3.4", "a=fmtp:96", "a=fmtp:96 ;flag;Mode=1", "a=control:track7");
        assertEquals("track7", t.control);
        assertEquals("1", t.fmtp.get("mode"));
        assertEquals("", t.fmtp.get("flag"));
        assertEquals(2, t.fmtp.size());
        assertEquals(List.of("a=fmtp:96", "a=fmtp:96 ;flag;Mode=1"), t.lines);
    }

    @Test
    void parameterSetsThatAreNotBase64AreSkipped() {
        byte[][] found = track("m=video 0 RTP/AVP 96", "a=fmtp:96 sprop-parameter-sets=Zw==,*,aA==,Bg==").h264Params();
        assertArrayEquals(new byte[] {0x67}, found[0]);
        assertArrayEquals(new byte[] {0x68}, found[1]);
        byte[][] none = track("m=video 0 RTP/AVP 96").h264Params();
        assertNull(none[0]);
        assertNull(none[1]);
    }

    @Test
    void playersSeeTheChosenNameOrTheCamerasOwn() {
        Description d = parse("s=Front gate", "m=video 0 RTP/AVP 96", "a=range:npt=0-", "a=control:rtsp://camera/1", "a=recvonly");
        assertTrue(shown(d, "gate").contains("\r\ns=gate\r\n"));
        assertTrue(shown(d, "").contains("\r\ns=Front gate\r\n"));
        assertTrue(shown(d, "a\r\nm=audio").contains("\r\ns=a  m=audio\r\n"), "a name could add lines of its own");
        assertTrue(shown(parse("m=video 0 RTP/AVP 96"), null).contains("\r\ns=Stream\r\n"));
        assertTrue(shown(d, "").endsWith("a=recvonly\r\na=control:trackID=0\r\n"));
        assertFalse(shown(d, "").contains("camera"));
    }
}
