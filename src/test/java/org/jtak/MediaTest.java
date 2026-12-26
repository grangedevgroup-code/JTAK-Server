package org.jtak;

import org.jtak.auth.SignIn;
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

    @Test
    void hostilePathsAndRangesAreHandledQuickly() {
        String slashes = "/".repeat(60_000) + "x" + "/".repeat(60_000);
        long t0 = System.nanoTime();
        assertEquals("x", Registry.cleanPath(slashes));
        assertNull(Registry.cleanPath("a" + "/".repeat(60_000) + "x"));
        assertEquals("a" + "/".repeat(60_000) + "x", Registry.trimSlashes("a" + "/".repeat(60_000) + "x"));
        assertTrue(System.nanoTime() - t0 < 500_000_000L, "trimming slashes took too long");
        assertEquals("a/b", Registry.trimSlashes("//a/b//"));
        assertEquals("", Registry.trimSlashes("////"));
    }

    @Test
    void spsSizesAreCroppedForEveryChromaFormat() {
        java.util.HexFormat hex = java.util.HexFormat.of();
        org.jtak.media.H264.SpsInfo yuv444 = org.jtak.media.H264.parseSps(hex.parseHex("67f4001e919680a02ff89c0440000003004000000ca3c58ba800"));
        assertEquals(640, yuv444.width());
        assertEquals(360, yuv444.height());
        org.jtak.media.H264.SpsInfo yuv420 = org.jtak.media.H264.parseSps(hex.parseHex("6742c01eda0280bfe5c044000003000400000300c83c58ba8000"));
        assertEquals(640, yuv420.width());
        assertEquals(360, yuv420.height());
        org.jtak.media.H264.SpsInfo yuv422 = org.jtak.media.H264.parseSps(hex.parseHex("677a0028bcb403c0113f1380880000030008000003019078c19500"));
        assertEquals(1920, yuv422.width());
        assertEquals(1080, yuv422.height());
        assertEquals("avc1.42C01E", yuv420.codec());
    }

    static Process ffmpegPublish(String url, String transport) throws IOException {
        return ffmpegPublish(url, transport, 6);
    }

    static Process ffmpegPublish(String url, String transport, int seconds) throws IOException {
        return new ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-re", "-f", "lavfi", "-i",
                "testsrc=size=320x240:rate=15", "-t", Integer.toString(seconds), "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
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
                return new SignIn(user, () -> true);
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
        c.video = new java.util.LinkedHashMap<>(org.jtak.util.Json.map("enabled", true, "rtspPort", rtspPort, "rtpPort", 0));
        c.handshakeTimeoutSec = 1;
        c.save(dir.resolve("config.json"));
        Server s = new Server(dir, "test");
        s.directory.putUser("pilot", "pilotpass1", false, List.of("Blue"), List.of("Blue"));
        s.directory.putUser("redguy", "redpass123", false, List.of("Red"), List.of("Red"));
        s.directory.putUser("boss", "bosspass12", true, List.of("Blue"), List.of("Blue"));
        try {
            s.start();
            Process pub = ffmpegPublish("rtsp://pilot:pilotpass1@127.0.0.1:" + rtspPort + "/live/uav1", "tcp", 40);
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
                AssertionError refused = org.junit.jupiter.api.Assertions.assertThrows(AssertionError.class,
                        () -> probeFrames("rtsp://127.0.0.1:" + rtspPort + "/live/uav1", "tcp"), "video played without signing in");
                assertTrue(refused.getMessage().contains("401"), refused.getMessage());
                String base = "http://127.0.0.1:" + c.httpPort + "/api/video/live/live/uav1/";
                Process hls = new ProcessBuilder("ffprobe", "-hide_banner", "-loglevel", "error", "-headers", "Authorization: " + pilot + "\r\n",
                        "-select_streams", "v:0", "-show_entries", "stream=codec_name,width,height", "-of", "csv=p=0", base + "index.m3u8")
                        .redirectErrorStream(true).start();
                String hlsOut = new String(hls.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
                assertTrue(hls.waitFor(30, TimeUnit.SECONDS));
                assertEquals("h264,320,240", hlsOut, "ffprobe could not read the HLS view");
                java.net.http.HttpResponse<java.io.InputStream> mp4 = hc.send(java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create(base + "live.mp4")).header("Authorization", pilot).build(),
                        java.net.http.HttpResponse.BodyHandlers.ofInputStream());
                assertEquals(200, mp4.statusCode());
                assertTrue(mp4.headers().firstValue("content-type").orElse("").startsWith("video/mp4; codecs=\"avc1."),
                        mp4.headers().toString());
                byte[] head;
                try (java.io.InputStream in = mp4.body()) {
                    head = in.readNBytes(64 << 10);
                }
                String box = new String(head, StandardCharsets.ISO_8859_1);
                assertEquals("ftyp", box.substring(4, 8));
                assertTrue(box.contains("moov") && box.contains("moof") && box.contains("mdat"), "the endless MP4 has no fragments");
                assertEquals(404, hc.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "index.m3u8"))
                        .header("Authorization", ServerTest.basic("redguy", "redpass123")).build(),
                        java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode(), "another group could watch in the browser");
                Process anon = new ProcessBuilder("ffprobe", "-hide_banner", "-loglevel", "error", "-rtsp_transport", "tcp",
                        "rtsp://127.0.0.1:" + rtspPort + "/live/uav1").redirectErrorStream(true).start();
                assertTrue(anon.waitFor(20, TimeUnit.SECONDS) && anon.exitValue() != 0, "an anonymous reader got in");
                Process red = new ProcessBuilder("ffprobe", "-hide_banner", "-loglevel", "error", "-rtsp_transport", "tcp",
                        "rtsp://redguy:redpass123@127.0.0.1:" + rtspPort + "/live/uav1").redirectErrorStream(true).start();
                assertTrue(red.waitFor(20, TimeUnit.SECONDS) && red.exitValue() != 0, "a reader outside the stream's groups got in");
                String boss = ServerTest.basic("boss", "bosspass12");
                java.util.function.BiFunction<String, String, Integer> call =
                        (method, path) -> {
                            try {
                                return hc.send(
                                                java.net.http.HttpRequest.newBuilder(
                                                                java.net.URI.create(
                                                                        "http://127.0.0.1:"
                                                                                + c.httpPort
                                                                                + path))
                                                        .header("Authorization", boss)
                                                        .method(
                                                                method,
                                                                java.net.http.HttpRequest
                                                                        .BodyPublishers.noBody())
                                                        .build(),
                                                java.net.http.HttpResponse.BodyHandlers
                                                        .discarding())
                                        .statusCode();
                            } catch (Exception e) {
                                throw new AssertionError(e);
                            }
                        };
                assertEquals(200, call.apply("POST", "/api/video-record/live/uav1"));
                assertEquals(409, call.apply("POST", "/api/video-record/live/uav1"));
                assertTrue(get.apply("/api/video/streams", pilot).contains("\"recording\":true"));
                Thread.sleep(6000);
                assertEquals(200, call.apply("DELETE", "/api/video-record/live/uav1"));
                long until = System.currentTimeMillis() + 10_000;
                String recs = get.apply("/api/video/recordings", pilot);
                while (!recs.contains(".mp4") && System.currentTimeMillis() < until) {
                    Thread.sleep(200);
                    recs = get.apply("/api/video/recordings", pilot);
                }
                assertTrue(recs.contains("\"path\":\"live/uav1\"") && recs.contains("\"width\":320"), recs);
                assertEquals("[]", get.apply("/api/video/recordings", ServerTest.basic("redguy", "redpass123")), "another group saw the recording");
                String file = recs.replaceFirst(".*\"file\":\"([^\"]+)\".*", "$1");
                java.nio.file.Path saved = java.nio.file.Files.createTempFile("jtak-rec", ".mp4");
                hc.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + c.httpPort
                        + "/api/video/recordings/live/uav1/" + file)).header("Authorization", pilot).build(),
                        java.net.http.HttpResponse.BodyHandlers.ofFile(saved));
                Process probe = new ProcessBuilder("ffprobe", "-hide_banner", "-loglevel", "error", "-select_streams", "v:0",
                        "-count_frames", "-show_entries", "stream=codec_name,width,nb_read_frames:format=duration", "-of", "default=nw=1",
                        saved.toString()).redirectErrorStream(true).start();
                String info = new String(probe.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(probe.waitFor(30, TimeUnit.SECONDS));
                assertTrue(info.contains("codec_name=h264") && info.contains("width=320"), info);
                double secs = Double.parseDouble(info.replaceFirst("(?s).*duration=([0-9.]+).*", "$1"));
                int frames = Integer.parseInt(info.replaceFirst("(?s).*nb_read_frames=([0-9]+).*", "$1"));
                assertTrue(secs > 3 && frames > 40, "the recording is too short: " + info);
                java.net.http.HttpResponse<byte[]> part =
                        hc.send(
                                java.net.http.HttpRequest.newBuilder(
                                                java.net.URI.create(
                                                        "http://127.0.0.1:"
                                                                + c.httpPort
                                                                + "/api/video/recordings/live/uav1/"
                                                                + file))
                                        .header("Authorization", pilot)
                                        .header("Range", "bytes=4-11")
                                        .build(),
                                java.net.http.HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(206, part.statusCode());
                assertEquals("ftypisom", new String(part.body(), StandardCharsets.ISO_8859_1));
                assertTrue(part.headers().firstValue("content-range").orElse("").startsWith("bytes 4-11/"));
                java.nio.file.Files.deleteIfExists(saved);
                int code = call.apply("DELETE", "/api/video/streams/live/uav1");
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

    @Test
    void rtmpPublishersCanBeReadOverRtsp() throws Exception {
        assumeTrue(has("ffmpeg") && has("ffprobe"), "ffmpeg and ffprobe are needed for this test");
        Registry reg = new Registry();
        RtspServer.Auth auth = (user, pass, publish, path, remote) -> {
            if (publish && !("cam".equals(user) && "secret".equals(pass))) {
                throw new RtspServer.Unauthorized();
            }
            return new SignIn(user, () -> true);
        };
        try (RtspServer rtsp = new RtspServer(reg);
                org.jtak.media.RtmpServer rtmp = new org.jtak.media.RtmpServer(reg)) {
            rtsp.auth = auth;
            rtmp.auth = auth;
            rtsp.guard = new org.jtak.net.ConnectionGuard(() -> 0, () -> -1, () -> 1);
            rtmp.guard = rtsp.guard;
            int port = rtsp.listen("127.0.0.1", 0);
            int rport = rtmp.listen("127.0.0.1", 0);
            java.util.function.Function<String, Process> obs = url -> {
                try {
                    return new ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-re", "-f", "lavfi", "-i",
                            "testsrc=size=320x240:rate=15", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "20",
                            "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-g", "15", "-c:a", "aac", "-b:a", "64k",
                            "-f", "flv", url).redirectErrorStream(true).start();
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
            };
            Process denied = obs.apply("rtmp://127.0.0.1:" + rport + "/live/bad?user=cam&pass=wrong");
            assertTrue(denied.waitFor(20, TimeUnit.SECONDS) && denied.exitValue() != 0, "a wrong RTMP password was accepted");
            assertNull(reg.get("live/bad"));
            Process pub = obs.apply("rtmp://127.0.0.1:" + rport + "/live/obs1?user=cam&pass=secret");
            try {
                long end = System.currentTimeMillis() + 15_000;
                while (reg.get("live/obs1") == null && System.currentTimeMillis() < end) {
                    Thread.sleep(100);
                }
                Registry.Stream st = reg.get("live/obs1");
                assertNotNull(st, "the RTMP stream never appeared");
                assertEquals("cam", st.publisher);
                assertEquals(2, st.desc.tracks.size(), "the AAC audio track is missing");
                assertTrue(probeFrames("rtsp://127.0.0.1:" + port + "/live/obs1", "tcp") > 5, "too few frames from RTMP");
                Process audio = new ProcessBuilder("ffprobe", "-hide_banner", "-loglevel", "error", "-rtsp_transport", "tcp",
                        "-select_streams", "a:0", "-show_entries", "stream=codec_name,sample_rate", "-of", "csv=p=0",
                        "rtsp://127.0.0.1:" + port + "/live/obs1").redirectErrorStream(true).start();
                String a = new String(audio.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
                assertTrue(audio.waitFor(30, TimeUnit.SECONDS));
                assertEquals("aac,48000", a, "the audio did not come through");
            } finally {
                pub.destroyForcibly();
                pub.waitFor(10, TimeUnit.SECONDS);
            }
            long end = System.currentTimeMillis() + 10_000;
            while (reg.get("live/obs1") != null && System.currentTimeMillis() < end) {
                Thread.sleep(100);
            }
            assertNull(reg.get("live/obs1"), "the RTMP stream stayed after the publisher left");
        }
    }
}
