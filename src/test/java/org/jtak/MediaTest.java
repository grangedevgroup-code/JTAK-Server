package org.jtak;

import org.jtak.media.Registry;
import org.jtak.media.RtspServer;
import org.jtak.media.Rtp;
import org.jtak.media.Sdp;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The live video server, checked with ffmpeg as publisher and ffprobe as reader when they are installed. */
class MediaTest {
    static boolean has(String tool) {
        try {
            return new ProcessBuilder(tool, "-version").redirectErrorStream(true).start().waitFor(10, TimeUnit.SECONDS);
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    @Test
    void sdpAndRtpRoundTrip() {
        Sdp.Description d = Sdp.parse(("v=0\r\ns=Cam\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\n"
                + "a=fmtp:96 packetization-mode=1; sprop-parameter-sets=Z0IACpZTBYmI,aMljiA==\r\na=control:streamid=0\r\n"
                + "m=application 0 RTP/AVP 97\r\na=rtpmap:97 smpte336m/1000\r\n").getBytes(StandardCharsets.UTF_8));
        assertEquals(2, d.tracks.size());
        assertEquals("H264", d.tracks.get(0).codec);
        assertEquals(90000, d.tracks.get(0).clockRate);
        assertEquals("streamid=0", d.tracks.get(0).control);
        assertNotNull(d.tracks.get(0).h264Params()[0]);
        String out = new String(d.marshal("Cam"), StandardCharsets.UTF_8);
        assertTrue(out.contains("a=control:trackID=1") && !out.contains("streamid"), out);
        byte[] pkt = Rtp.marshal(new Rtp.Header(true, 96, 65535, 4_000_000_000L, 0xDEADBEEFL), new byte[] {1, 2, 3});
        Rtp.Parsed p = Rtp.parse(pkt);
        assertEquals(65535, p.header().seq());
        assertEquals(4_000_000_000L, p.header().timestamp());
        assertEquals(0xDEADBEEFL, p.header().ssrc());
        assertTrue(p.header().marker());
        assertNull(Rtp.parse(new byte[] {(byte) 0x80, 1}));
        assertNull(Registry.cleanPath("../etc"));
        assertNull(Registry.cleanPath("a//b"));
        assertEquals("live/cam1", Registry.cleanPath("/live/cam1/"));
    }

    static Process ffmpegPublish(String url, String transport) throws IOException {
        return new ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-re", "-f", "lavfi", "-i",
                "testsrc=size=320x240:rate=15", "-t", "6", "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
                "-g", "15", "-f", "rtsp", "-rtsp_transport", transport, url).redirectErrorStream(true).start();
    }

    static int probeFrames(String url, String transport) throws Exception {
        Process p = new ProcessBuilder("ffprobe", "-hide_banner", "-loglevel", "error", "-rtsp_transport", transport,
                "-select_streams", "v:0", "-count_packets", "-read_intervals", "%+2", "-show_entries", "stream=codec_name,width,nb_read_packets",
                "-of", "csv=p=0", url).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        p.waitFor(30, TimeUnit.SECONDS);
        String[] f = out.split(",");
        if (f.length < 3 || !f[0].equals("h264") || !f[1].equals("320")) {
            throw new AssertionError("ffprobe read: " + out);
        }
        return Integer.parseInt(f[2].strip());
    }

    @Test
    void ffmpegPublishesAndFfprobeReadsOverTcpAndUdp() throws Exception {
        assumeTrue(has("ffmpeg") && has("ffprobe"), "ffmpeg and ffprobe are needed for this test");
        Registry reg = new Registry();
        List<String> started = new java.util.concurrent.CopyOnWriteArrayList<>();
        reg.onPublish = s -> started.add(s.name);
        try (RtspServer rtsp = new RtspServer(reg)) {
            int port = rtsp.listen("127.0.0.1", 0);
            int rtp = FederationTest.freePort() & ~1;
            rtsp.listenUdp("127.0.0.1", rtp);
            rtsp.auth = (user, pass, publish, path, remote) -> {
                if (publish && !("cam".equals(user) && "secret".equals(pass))) {
                    throw new RtspServer.Unauthorized();
                }
                return user;
            };
            Process denied = ffmpegPublish("rtsp://127.0.0.1:" + port + "/live/nope", "tcp");
            assertTrue(denied.waitFor(20, TimeUnit.SECONDS));
            assertTrue(denied.exitValue() != 0, "publishing without a password worked");
            assertNull(reg.get("live/nope"));

            Process pub = ffmpegPublish("rtsp://cam:secret@127.0.0.1:" + port + "/live/cam1", "tcp");
            try {
                long end = System.currentTimeMillis() + 15_000;
                while (reg.get("live/cam1") == null && System.currentTimeMillis() < end) {
                    Thread.sleep(100);
                }
                Registry.Stream st = reg.get("live/cam1");
                assertNotNull(st, "the published stream never appeared");
                assertEquals("cam", st.publisher);
                assertTrue(probeFrames("rtsp://127.0.0.1:" + port + "/live/cam1", "tcp") > 5, "too few frames over TCP");
                assertTrue(probeFrames("rtsp://127.0.0.1:" + port + "/live/cam1", "udp") > 5, "too few frames over UDP");
                assertTrue(st.packetsIn.get() > 20);
            } finally {
                pub.waitFor(20, TimeUnit.SECONDS);
                pub.destroyForcibly();
            }
            long end = System.currentTimeMillis() + 10_000;
            while (reg.get("live/cam1") != null && System.currentTimeMillis() < end) {
                Thread.sleep(100);
            }
            assertNull(reg.get("live/cam1"), "the stream stayed after the publisher left");

            Process udp = ffmpegPublish("rtsp://cam:secret@127.0.0.1:" + port + "/live/cam2", "udp");
            try {
                long until = System.currentTimeMillis() + 15_000;
                while (reg.get("live/cam2") == null && System.currentTimeMillis() < until) {
                    Thread.sleep(100);
                }
                assertNotNull(reg.get("live/cam2"), "the UDP publisher never appeared");
                assertTrue(probeFrames("rtsp://127.0.0.1:" + port + "/live/cam2", "tcp") > 5, "too few frames from a UDP publisher");
            } finally {
                udp.waitFor(20, TimeUnit.SECONDS);
                udp.destroyForcibly();
            }
            assertTrue(started.containsAll(List.of("live/cam1", "live/cam2")), started.toString());
        }
    }

    @Test
    void serverListsLiveStreamsAsVideoFeedsAndAdminsCanStopThem() throws Exception {
        assumeTrue(has("ffmpeg") && has("ffprobe"), "ffmpeg and ffprobe are needed for this test");
        System.setProperty("jtak.localAgent", "false");
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("jtak-video");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = 0;
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = FederationTest.freePort();
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.multicastEnabled = false;
        int rtspPort = FederationTest.freePort();
        c.video = new java.util.LinkedHashMap<>(org.jtak.util.Json.map("enabled", true, "rtspPort", rtspPort, "rtpPort", 0,
                "anonymousRead", false));
        c.save(dir.resolve("config.json"));
        Server s = new Server(dir, "test");
        s.directory.putUser("pilot", "pilotpass1", false, List.of("Blue"), List.of("Blue"));
        s.directory.putUser("redguy", "redpass123", false, List.of("Red"), List.of("Red"));
        s.directory.putUser("boss", "bosspass12", true, List.of("Blue"), List.of("Blue"));
        try {
            s.start();
            Process pub = ffmpegPublish("rtsp://pilot:pilotpass1@127.0.0.1:" + rtspPort + "/live/uav1", "tcp");
            try {
                long end = System.currentTimeMillis() + 15_000;
                while (s.liveVideo.registry.get("live/uav1") == null && System.currentTimeMillis() < end) {
                    Thread.sleep(100);
                }
                assertNotNull(s.liveVideo.registry.get("live/uav1"));
                String pilot = ServerTest.basic("pilot", "pilotpass1");
                java.net.http.HttpClient hc = java.net.http.HttpClient.newHttpClient();
                java.util.function.BiFunction<String, String, String> get = (path, auth) -> {
                    try {
                        return hc.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + c.httpPort + path))
                                .header("Authorization", auth).build(), java.net.http.HttpResponse.BodyHandlers.ofString()).body();
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                };
                String streams = get.apply("/api/video/streams", pilot);
                assertTrue(streams.contains("\"path\":\"live/uav1\"") && streams.contains("H264"), streams);
                assertTrue(!get.apply("/api/video/streams", ServerTest.basic("redguy", "redpass123")).contains("uav1"), "another group saw the stream");
                assertTrue(get.apply("/Marti/api/video", pilot).contains("rtsp://"), "the stream is not listed as a video feed");
                assertTrue(probeFrames("rtsp://pilot:pilotpass1@127.0.0.1:" + rtspPort + "/live/uav1", "tcp") > 5);
                Process anon = new ProcessBuilder("ffprobe", "-hide_banner", "-loglevel", "error", "-rtsp_transport", "tcp",
                        "rtsp://127.0.0.1:" + rtspPort + "/live/uav1").redirectErrorStream(true).start();
                assertTrue(anon.waitFor(20, TimeUnit.SECONDS) && anon.exitValue() != 0, "an anonymous reader got in");
                Process red = new ProcessBuilder("ffprobe", "-hide_banner", "-loglevel", "error", "-rtsp_transport", "tcp",
                        "rtsp://redguy:redpass123@127.0.0.1:" + rtspPort + "/live/uav1").redirectErrorStream(true).start();
                assertTrue(red.waitFor(20, TimeUnit.SECONDS) && red.exitValue() != 0, "a reader outside the stream's groups got in");
                int code = hc.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + c.httpPort
                        + "/api/video/streams/live/uav1")).header("Authorization", ServerTest.basic("boss", "bosspass12")).DELETE().build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode();
                assertEquals(204, code);
                assertNull(s.liveVideo.registry.get("live/uav1"));
                assertTrue(pub.waitFor(20, TimeUnit.SECONDS), "the publisher was not disconnected");
                assertTrue(!get.apply("/Marti/api/video", pilot).contains("live/uav1"), "the stopped stream is still listed");
            } finally {
                pub.destroyForcibly();
            }
        } finally {
            s.close();
        }
    }
}
