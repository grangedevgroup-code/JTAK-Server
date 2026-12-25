package org.jtak.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.jtak.Config;
import org.jtak.auth.Identity;
import org.jtak.media.FakeCamera;
import org.jtak.media.Registry;
import org.jtak.media.RtspServer;
import org.jtak.media.Sdp;
import org.jtak.net.ConnectionGuard;
import org.jtak.store.Collection;
import org.jtak.util.Json;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Saved recordings, the ports of the video server and streams that cannot be recorded. */
class RecordingsTest {
    private static final String OLD = "20200101-000000.mp4";
    private static final String FRESH = "20260101-000000-123.mp4";

    @TempDir
    Path dir;
    private final Config config = new Config();
    private LiveVideo video;

    @BeforeEach
    void open() throws Exception {
        config.bind = "127.0.0.1";
        saved("yard/cam", OLD, Instant.now().minus(Duration.ofDays(30)).toString());
        saved("yard/cam", FRESH, Instant.now().toString());
        Files.writeString(recordings().resolve("yard/cam/20200102-000000.mp4.json"), "broken");
        Files.writeString(recordings().resolve("yard/cam/.recording-1.tmp"), "unfinished");
        video = video();
    }

    private LiveVideo video() throws Exception {
        return new LiveVideo(() -> config, null, new Collection(Files.createTempDirectory(dir, "store").resolve("videos.jsonl")), () -> "127.0.0.1", recordings(), ConnectionGuard.uncapped());
    }

    private Path recordings() {
        return dir.resolve("recordings");
    }

    private void saved(String path, String file, String end) throws Exception {
        Path folder = Files.createDirectories(recordings().resolve(path));
        Files.writeString(folder.resolve(file), "video");
        Files.writeString(folder.resolve(file + ".json"), Json.write(Json.map("path", path, "file", file, "start", end, "end", end, "groups", List.of("Blue"))));
    }

    @Test
    void oldRecordingsAreDeletedAfterTheConfiguredDays() throws Exception {
        saved("yard/cam", "20200103-000000.mp4", "no time");
        config.video.put("recordDays", 0);
        assertEquals(0, video.pruneRecordings());
        config.video.put("recordDays", 7);
        assertEquals(1, video.pruneRecordings());
        assertNull(video.findRecording("yard/cam/" + OLD));
        assertNotNull(video.findRecording("/yard/cam/" + FRESH));
        assertEquals(2, video.recordings().size());
    }

    @Test
    void recordingsInDeepFoldersAreListedAndDeletedToo() throws Exception {
        String deep = "a/".repeat(60) + "cam";
        saved(deep, OLD, Instant.now().minus(Duration.ofDays(30)).toString());
        assertEquals(3, video.recordings().size());
        assertEquals(2, video.pruneRecordings());
        assertNull(video.findRecording(deep + "/" + OLD));
    }

    @Test
    void detailsWithoutTheirVideoAreNotListed() throws Exception {
        Files.delete(recordings().resolve("yard/cam").resolve(OLD));
        assertEquals(1, video.recordings().size());
    }

    @Test
    void onlyRecordingsCanBeFound() throws Exception {
        Files.writeString(dir.resolve(OLD), "outside");
        for (String bad : List.of(OLD, "../" + OLD, "yard/../../" + OLD, "yard/cam/notes.txt", "yard/cam/" + OLD + ".json", "yard/cam/20200102-000000.mp4", "yard/none/" + OLD)) {
            assertNull(video.findRecording(bad), bad);
        }
        Path full = recordings().resolve("yard/cam/full.mp4");
        Files.createDirectories(full.resolve("inside"));
        assertFalse(video.deleteRecording(full), "a file that could not be deleted was reported as deleted");
    }

    @Test
    void recordingsAreSeenByTheirGroups() {
        var saved = video.recordings().getFirst();
        assertFalse(LiveVideo.recordingVisible(null, saved));
        assertTrue(LiveVideo.recordingVisible(person(false, "Blue"), saved));
        assertFalse(LiveVideo.recordingVisible(person(false, "Red"), saved));
        assertTrue(LiveVideo.recordingVisible(person(true, "Red"), saved));
        assertTrue(LiveVideo.recordingVisible(person(false, "Red"), Json.map("groups", List.of())));
    }

    @Test
    void aStreamIsHiddenUntilItsGroupsAreKnown() {
        Registry.Stream stream = new FakeCamera(video.registry, "gate").stream;
        stream.removeMeta("groups", stream.meta("groups"));
        assertFalse(LiveVideo.visible(null, stream) || LiveVideo.visible(person(false, "Blue"), stream));
        assertTrue(LiveVideo.visible(person(true, "Red"), stream));
        stream.setMeta("groups", List.of());
        assertTrue(LiveVideo.visible(null, stream) && LiveVideo.visible(person(false, "Blue"), stream));
        stream.setMeta("groups", List.of("Blue"));
        assertTrue(LiveVideo.visible(person(false, "Blue"), stream) && LiveVideo.visible(person(true, "Red"), stream));
        assertFalse(LiveVideo.visible(null, stream) || LiveVideo.visible(person(false, "Red"), stream));
    }

    private static Identity person(boolean admin, String group) {
        return new Identity("pat", admin, Set.of(group), Set.of(group), "basic");
    }

    @Test
    void streamsAreRecordedByPath() {
        assertFalse(video.shouldRecord("yard/cam"));
        config.video.put("recordPaths", List.of(" /yard/ ", "", "gate"));
        assertTrue(video.shouldRecord("yard/cam") && video.shouldRecord("gate"));
        assertFalse(video.shouldRecord("yardstick") || video.shouldRecord("gates/1"));
        config.video.put("record", true);
        assertTrue(video.shouldRecord("anything"));
    }

    @Test
    void aStreamWithoutVideoEndsItsRecording() throws Exception {
        config.video.put("record", true);
        Sdp.Description sound = new Sdp.Description();
        Sdp.Track track = new Sdp.Track();
        track.media = "audio";
        sound.tracks.add(track);
        Registry.Stream stream = video.registry.publish("radio", sound, "", "test");
        waitUntil(() -> !video.isRecording("radio"));
        assertFalse(video.stopRecording("radio") || video.stopRecording(null) || video.stop("none"));
        boolean[] kicked = new boolean[1];
        stream.setMeta("kick", (Runnable) () -> kicked[0] = true);
        assertTrue(video.stop("radio") && kicked[0] && stream.isClosed());
    }

    @Test
    void aStreamIsRecordedUntilItEnds() throws Exception {
        config.video.put("record", true);
        FakeCamera camera = new FakeCamera(video.registry, "roof");
        waitUntil(() -> camera.stream.readers() == 1);
        camera.frame(FakeCamera.KEY_FRAME);
        for (int i = 0; i < 50; i++) {
            camera.frame(FakeCamera.OTHER_FRAME);
        }
        assertFalse(video.startRecording(camera.stream), "a stream was recorded twice");
        Path folder = recordings().resolve("roof");
        waitUntil(() -> Files.isDirectory(folder));
        Thread.sleep(200);
        video.registry.unpublish(camera.stream);
        waitUntil(() -> !video.isRecording("roof"));
        var saved = video.recordings().getFirst();
        assertEquals("roof", saved.get("path"));
        assertNotNull(video.findRecording("roof/" + saved.get("file")));
    }

    @Test
    void aFolderThatCannotBeWrittenEndsTheRecordingAndNotTheStream() throws Exception {
        config.video.put("record", true);
        Files.writeString(recordings().resolve("roof"), "a file where the folder should be");
        FakeCamera camera = new FakeCamera(video.registry, "roof");
        waitUntil(() -> camera.stream.readers() == 1);
        camera.frame(FakeCamera.KEY_FRAME);
        camera.frame(FakeCamera.OTHER_FRAME);
        waitUntil(() -> !video.isRecording("roof"));
        assertFalse(video.isRecording("roof") || camera.stream.isClosed());
    }

    @Test
    void aRecordingWhoseFolderDisappearsIsNotListed() throws Exception {
        config.video.put("record", true);
        FakeCamera camera = new FakeCamera(video.registry, "gone");
        waitUntil(() -> camera.stream.readers() == 1);
        camera.frame(FakeCamera.KEY_FRAME);
        camera.frame(FakeCamera.OTHER_FRAME);
        Path folder = recordings().resolve("gone");
        waitUntil(() -> Files.isDirectory(folder));
        try (var files = Files.list(folder)) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
        }
        Files.delete(folder);
        assertTrue(video.stopRecording("gone"));
        waitUntil(() -> !video.isRecording("gone"));
        assertFalse(camera.stream.isClosed());
        assertTrue(video.recordings().stream().noneMatch(r -> "gone".equals(r.get("path"))));
    }

    @Test
    void aCameraThatLeavesBeforeItsFirstPictureIsNotRecorded() throws Exception {
        config.video.put("record", true);
        FakeCamera camera = new FakeCamera(video.registry, "dark");
        waitUntil(() -> camera.stream.readers() == 1);
        video.registry.unpublish(camera.stream);
        waitUntil(() -> !video.isRecording("dark"));
        assertFalse(Files.exists(recordings().resolve("dark")));
        Files.writeString(recordings().resolve("yard/cam/20200102-000000.mp4"), "video without readable details");
        assertEquals(2, video.recordings().size());
        for (String wrong : List.of("20200102-000000.mp4", "yard/cam/other.txt", "yard/cam/20200102-000000.mp4")) {
            assertNull(video.findRecording(wrong), wrong);
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier done) throws InterruptedException {
        Instant end = Instant.now().plusSeconds(10);
        while (!done.getAsBoolean() && Instant.now().isBefore(end)) {
            Thread.sleep(20);
        }
        assertTrue(done.getAsBoolean(), "nothing happened in time");
    }

    @Test
    void signingInCanBeLeftOutOnlyWhenTheSettingsAllowIt() throws Exception {
        assertThrows(RtspServer.Unauthorized.class, () -> video.check("", "", false, "cam", "test"));
        config.video.put("anonymousRead", true);
        assertEquals("", video.check(null, null, false, "cam", "test"));
        assertThrows(RtspServer.Unauthorized.class, () -> video.check(null, null, true, "cam", "test"));
        config.video.put("anonymousPublish", true);
        assertEquals("", video.check(null, null, true, "cam", "test"));
    }

    @Test
    void busyPortsLeaveTheRestOfTheServerWorking() throws Exception {
        InetAddress local = InetAddress.getLoopbackAddress();
        try (ServerSocket tcp = new ServerSocket(0, 1, local); ServerSocket rtmp = new ServerSocket(0, 1, local); DatagramSocket udp = new DatagramSocket(new InetSocketAddress(local, 0))) {
            config.video.putAll(Json.map("rtspPort", tcp.getLocalPort(), "rtpPort", 0, "rtmpPort", 0));
            video.start();
            assertFalse(video.running(), "the server says it runs without its port");
            config.video.putAll(Json.map("rtspPort", 0));
            video.start();
            assertFalse(video.running());
            ServerSocket free = new ServerSocket(0, 1, local);
            free.close();
            config.video.putAll(Json.map("rtspPort", free.getLocalPort(), "rtpPort", udp.getLocalPort(), "rtmpPort", rtmp.getLocalPort()));
            video.start();
            assertTrue(video.running());
            assertEquals(List.of(free.getLocalPort(), 0), List.of(video.rtspPort(), video.rtmpPort()));
            video.close();
            assertFalse(video.running());
        }
        config.video.put("enabled", false);
        LiveVideo off = video();
        off.start();
        assertFalse(off.running());
    }

    @Test
    void aBrokenPieceOfAListIsSkipped() {
        assertArrayEquals(new String[] {FRESH, OLD}, video.recordings().stream().map(m -> Json.str(m, "file", "")).toArray(String[]::new));
    }
}
