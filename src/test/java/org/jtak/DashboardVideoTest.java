package org.jtak;

import java.io.IOException;
import java.util.List;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The video page with a camera that sends pictures a browser can really show. */
class DashboardVideoTest extends BrowserTest {
    private static final String PLAYS = "(() => { const v = document.querySelector('video.live-video'); return !!v && v.videoWidth === 64 && v.currentTime > 0.2; })()";

    @Override
    void configure(Config c) throws IOException {
        c.video.putAll(Json.map("rtspPort", TestPorts.free(), "rtpPort", 0, "rtmpPort", TestPorts.free()));
    }

    private void watched(String path, long viewers) throws Exception {
        Browser.until(() -> viewers(path) == viewers, path + " does not have " + viewers + " viewers");
    }

    private long viewers(String path) throws Exception {
        return Json.objects(Json.parseObject(live.get(ADMIN, "/api/video/streams")), "streams").stream()
                .filter(stream -> path.equals(stream.get("path"))).mapToLong(stream -> Json.num(stream, "readers", -1)).findFirst().orElseThrow();
    }

    private void page() throws Exception {
        signIn(ADMIN);
        open("video");
    }

    @Test
    void aStreamIsWatchedRecordedAndStopped() throws Exception {
        try (TestCamera camera = new TestCamera(live, BLUE, "yard/wall", "H264")) {
            camera.filmWall();
            live.until(ADMIN, "/api/video/streams", "yard/wall");
            page();
            browser.clickInRow("yard/wall", "Copy RTSP link");
            shows("rtsp://");
            browser.clickInRow("yard/wall", "Record");
            browser.untilTrue("!!test.button('Stop recording', test.row('yard/wall'))");
            browser.clickInRow("yard/wall", "Watch");
            browser.untilTrue(PLAYS);
            watched("yard/wall", 1);
            Thread.sleep(1500);
            browser.clickInRow("yard/wall", "Stop recording");
            browser.untilTrue("!!test.button('Record', test.row('yard/wall'))");
            browser.clickInRow("yard/wall", "Watch");
            browser.untilTrue(PLAYS);
            watched("yard/wall", 1);
            browser.click("Play");
            browser.untilTrue(PLAYS);
            watched("yard/wall", 0);
            assertEquals("yard/wall", browser.run("document.querySelector('.live-title').innerText.split(' ')[0]"));
            browser.saysYes = false;
            browser.click("Delete");
            browser.clickInRow("yard/wall", "Stop");
            live.get(ADMIN, "/api/video/streams", "yard/wall");
            browser.saysYes = true;
            browser.click("Delete");
            shows("No recordings.");
            browser.clickInRow("yard/wall", "Stop");
            shows("No stream is live.");
            assertTrue(browser.questions.stream().anyMatch(q -> q.contains("disconnect its camera")), browser.questions.toString());
        }
    }

    /** A browser keeps few connections to a server, so videos nobody sees would soon keep the whole dashboard from loading. */
    @Test
    void aVideoStopsWhenItsPageIsLeft() throws Exception {
        try (TestCamera camera = new TestCamera(live, BLUE, "gate/wall", "H264")) {
            camera.filmWall();
            live.until(ADMIN, "/api/video/streams", "gate/wall");
            page();
            for (int visit = 0; visit < 7; visit++) {
                browser.clickInRow("gate/wall", "Watch");
                browser.untilTrue(PLAYS);
                open("chat");
                open("video");
            }
            watched("gate/wall", 0);
            browser.run("for (let i = 0; i < 3; i++) test.button('Watch', test.row('gate/wall')).click()");
            browser.untilTrue(PLAYS);
            watched("gate/wall", 1);
        }
    }

    @Test
    void aStreamThatCannotBeShownSaysWhy() throws Exception {
        try (TestCamera camera = new TestCamera(live, BLUE, "dark/cam", "H264"); TestCamera other = new TestCamera(live, BLUE, "odd/cam", "H265")) {
            assertTrue(camera != other);
            live.until(ADMIN, "/api/video/streams", "dark/cam");
            live.until(ADMIN, "/api/video/streams", "odd/cam");
            page();
            assertEquals(false, browser.run("!!test.button('Watch', test.row('odd/cam'))"));
            browser.clickInRow("dark/cam", "Watch");
            shows("Waiting for a key frame from dark/cam...");
            shows("No picture yet. The stream needs H.264 video and a key frame.");
            browser.problems.removeIf(problem -> problem.contains("/live.mp4"));
            browser.run("window.MediaSource = undefined");
            camera.filmWall();
            browser.clickInRow("dark/cam", "Watch");
            shows("Open the RTSP link in VLC instead.");
        }
    }

    @Test
    void theAddressIsShownWhenItCannotBeCopied() throws Exception {
        try (TestCamera camera = new TestCamera(live, BLUE, "copy/cam", "H264")) {
            camera.filmWall();
            live.until(ADMIN, "/api/video/streams", "copy/cam");
            page();
            browser.run("navigator.clipboard.writeText = () => Promise.reject(new Error('blocked'))");
            browser.clickInRow("copy/cam", "Copy RTSP link");
            browser.shows(".notice", "/copy/cam");
            live.server.liveVideo.stop("copy/cam");
            browser.clickInRow("copy/cam", "Record");
            refused("404", "/api/video-record/copy/cam", "");
            assertEquals(List.of(), List.copyOf(browser.problems));
        }
    }

    @Test
    void aVideoThatCannotBeOpenedSaysWhy() throws Exception {
        try (TestCamera camera = new TestCamera(live, BLUE, "shut/cam", "H264")) {
            camera.filmWall();
            live.until(ADMIN, "/api/video/streams", "shut/cam");
            page();
            answers("GET /api/video/live/shut/cam/live.mp4", 503, Json.map("error", "too many people are watching"));
            browser.clickInRow("shut/cam", "Watch");
            refusedVideo("too many people are watching");
            answers("GET /api/video/live/shut/cam/live.mp4", 502, "<html>gateway</html>");
            browser.clickInRow("shut/cam", "Watch");
            refusedVideo("request failed (502)");
            theServerAnswers();
            browser.clickInRow("shut/cam", "Watch");
            browser.untilTrue(PLAYS);
            browser.run("{ const real = window.fetch; window.fetch = (address, options) => options?.method === 'HEAD' ? Promise.reject(new Error('offline')) : real(address, options); }");
            browser.clickInRow("shut/cam", "Watch");
            refusedVideo("No picture yet. The stream needs H.264 video and a key frame.");
        }
    }

    /** The browser may report the last update of a buffer after the video was stopped, which must not end in a script error. */
    @Test
    void aStoppedVideoIgnoresWhatItsBufferStillReports() throws Exception {
        try (TestCamera camera = new TestCamera(live, BLUE, "late/cam", "H264")) {
            camera.filmWall();
            live.until(ADMIN, "/api/video/streams", "late/cam");
            page();
            browser.run("""
                    {
                      const real = MediaSource.prototype.addSourceBuffer;
                      window.buffers = [];
                      MediaSource.prototype.addSourceBuffer = function (type) {
                        const made = real.call(this, type);
                        buffers.push(made);
                        return made;
                      };
                    }
                    """);
            browser.clickInRow("late/cam", "Watch");
            browser.untilTrue("buffers.length === 1 && " + PLAYS);
            browser.clickInRow("late/cam", "Watch");
            browser.untilTrue("buffers.length === 2 && " + PLAYS);
            browser.run("buffers[0].dispatchEvent(new Event('updateend')); null");
        }
    }

    private void refusedVideo(String reason) throws Exception {
        browser.shows("#main .error", reason);
    }

    /** A video that is watched for hours must not fill the browser's memory, and one piece it cannot take must not end it. */
    @Test
    void aLongVideoIsTrimmedAndGoesOnAfterABadPiece() throws Exception {
        try (TestCamera camera = new TestCamera(live, BLUE, "long/cam", "H264")) {
            camera.filmWall();
            live.until(ADMIN, "/api/video/streams", "long/cam");
            page();
            browser.run("""
                    {
                      const buffered = Object.getOwnPropertyDescriptor(SourceBuffer.prototype, "buffered").get;
                      const remove = SourceBuffer.prototype.remove;
                      const append = SourceBuffer.prototype.appendBuffer;
                      window.isLong = false;
                      window.failures = 0;
                      Object.defineProperty(SourceBuffer.prototype, "buffered", { get() { return isLong ? { length: 1, start: () => 0, end: () => 45 } : buffered.call(this); } });
                      SourceBuffer.prototype.remove = function (from, to) { window.removed = [from, to]; isLong = false; remove.call(this, from, to); };
                      SourceBuffer.prototype.appendBuffer = function (data) { if (failures > 0) { failures--; throw new DOMException("full", "QuotaExceededError"); } append.call(this, data); };
                    }
                    """);
            browser.clickInRow("long/cam", "Watch");
            browser.untilTrue(PLAYS);
            browser.run("isLong = true; null");
            browser.untilTrue("window.removed?.join() === '0,35'");
            browser.run("failures = 1; null");
            browser.untilTrue("failures === 0");
            browser.run("window.reached = document.querySelector('video.live-video').currentTime; null");
            browser.untilTrue("document.querySelector('video.live-video').currentTime > reached + 0.5");
        }
    }

    @Test
    void aBrowserWithoutVideoSupportCanAskAgain() throws Exception {
        try (TestCamera camera = new TestCamera(live, BLUE, "old/cam", "H264")) {
            camera.filmWall();
            live.until(ADMIN, "/api/video/streams", "old/cam");
            page();
            browser.run("window.MediaSource = undefined");
            browser.clickInRow("old/cam", "Watch");
            refusedVideo("Open the RTSP link in VLC instead.");
            browser.clickInRow("old/cam", "Watch");
            refusedVideo("Open the RTSP link in VLC instead.");
        }
    }
}
