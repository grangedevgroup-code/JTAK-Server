package org.jtak.core;

import java.util.concurrent.CountDownLatch;
import java.io.File;
import java.io.IOException;
import java.net.BindException;
import java.net.ConnectException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.jtak.Config;
import org.jtak.TestPorts;
import org.jtak.auth.Identity;
import org.jtak.auth.SignIn;
import org.jtak.media.FakeCamera;
import org.jtak.media.Registry;
import org.jtak.media.RtspServer;
import org.jtak.media.Sdp;
import org.jtak.net.ConnectionGuard;
import org.jtak.store.Collection;
import org.jtak.util.Json;
import org.jtak.util.KeptLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    // Waits for recordings that are still being saved before their folder is deleted.
    @AfterEach
    void close() {
        video.finishTime = Duration.ofSeconds(10);
        video.close();
    }

    private LiveVideo video() throws Exception {
        return new LiveVideo(() -> config, null, null, new Collection(Files.createTempDirectory(dir, "store").resolve("videos.jsonl")), () -> "127.0.0.1", recordings(), ConnectionGuard.uncapped());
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

    /** A disk of its own holds a lost+found folder that only the system may open. */
    @Test
    void aFolderThatCannotBeOpenedHidesNoOtherRecordings() throws Exception {
        Path closed = Files.createDirectories(recordings().resolve("lost+found"));
        Path unfinished = Files.writeString(recordings().resolve("yard/cam/.recording-2.tmp"), "unfinished");
        assertTrue(closed.toFile().setReadable(false) || Files.isReadable(closed));
        try {
            video = video();
            assertFalse(Files.exists(unfinished), "an unfinished recording was left behind");
            assertEquals(2, video.recordings().size());
            assertEquals(1, video.pruneRecordings());
        } finally {
            assertTrue(closed.toFile().setReadable(true));
        }
    }

    @Test
    void detailsWithoutTheirVideoAreNotListed() throws Exception {
        Files.delete(recordings().resolve("yard/cam").resolve(OLD));
        assertEquals(1, video.recordings().size());
        assertNull(video.findRecording("yard/cam/" + OLD));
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
        assertTrue(LiveVideo.recordingVisible(new Identity("pat", false, Set.of("Red"), Set.of("Blue"), "basic"), saved));
        assertTrue(LiveVideo.recordingVisible(new Identity("pat", false, Set.of("Blue"), Set.of("Red"), "basic"), saved));
    }

    @Test
    void aStreamIsHiddenUntilItsGroupsAreKnown() {
        Registry.Stream stream = new FakeCamera(video.registry, "gate").stream;
        stream.removeMeta("groups", stream.meta("groups"));
        assertEquals(List.of(), LiveVideo.groups(stream));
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
    void twoRecordingsOfOneSecondAreBothKept() throws Exception {
        config.video.put("record", true);
        for (int millis : new int[] {100, 900}) {
            video.clock = () -> Instant.parse("2026-12-24T12:00:00Z").plusMillis(millis);
            FakeCamera camera = new FakeCamera(video.registry, "roof");
            waitUntil(() -> camera.stream.readers() == 1);
            waitUntil(() -> {
                camera.frame(FakeCamera.KEY_FRAME);
                return workingBytes("roof") > 0;
            });
            video.registry.unpublish(camera.stream);
            waitUntil(() -> !video.isRecording("roof"));
        }
        assertEquals(2, recorded("roof"));
    }

    @Test
    void aLongRecordingGoesOnInANewFile() throws Exception {
        config.video.putAll(Json.map("record", true, "recordMinutes", 0));
        FakeCamera camera = new FakeCamera(video.registry, "roof");
        waitUntil(() -> camera.stream.readers() == 1);
        camera.frame(FakeCamera.KEY_FRAME);
        camera.frame(FakeCamera.OTHER_FRAME);
        waitUntil(() -> Files.isDirectory(recordings().resolve("roof")));
        video.clock = () -> Instant.now().plus(Duration.ofSeconds(90));
        waitUntil(() -> recorded("roof") == 1);
        camera.frame(FakeCamera.KEY_FRAME);
        camera.frame(FakeCamera.OTHER_FRAME);
        assertTrue(video.isRecording("roof"), "the recording ended with its first file");
        video.close();
        assertEquals(2, recorded("roof"), "closing the server lost the file being written");
    }

    private long workingBytes(String path) {
        File[] files = recordings().resolve(path).toFile().listFiles((folder, name) -> name.startsWith(".recording-"));
        return files == null ? 0 : Stream.of(files).mapToLong(File::length).sum();
    }

    /** A finished file is copied as a whole, and the camera goes on filming in the meantime. */
    @Test
    void noPictureIsMissingBetweenTwoFilesOfARecording() throws Exception {
        config.video.putAll(Json.map("record", true, "recordMinutes", 0));
        FakeCamera camera = new FakeCamera(video.registry, "roof");
        waitUntil(() -> camera.stream.readers() == 1);
        int sent = 0;
        while (sent < 2000) {
            camera.numberedFrame(sent++, true);
            long most = (sent - 100L) * 60_000;
            waitUntil(() -> workingBytes("roof") >= most);
        }
        video.clock = () -> Instant.now().plus(Duration.ofSeconds(90));
        while (recorded("roof") == 0 && sent < 60_000) {
            camera.numberedFrame(sent++, false);
            Thread.sleep(1);
        }
        for (int more = 0; more < 100; more++) {
            camera.numberedFrame(sent++, false);
            Thread.sleep(1);
        }
        Thread.sleep(200);
        video.close();
        SortedSet<Integer> saved = new TreeSet<>();
        for (Map<String, Object> file : video.recordings().stream().filter(r -> "roof".equals(r.get("path"))).toList()) {
            saved.addAll(FakeCamera.numbersIn(recordings().resolve("roof").resolve(Json.str(file, "file", ""))));
        }
        SortedSet<Integer> missing = new TreeSet<>();
        // The recording starts a moment after the camera, with the newest key frame.
        assertTrue(saved.first() < 1000, "the recording started with picture " + saved.first());
        for (int number = saved.first(); number < sent - 1; number++) {
            missing.add(number);
        }
        missing.removeAll(saved);
        assertEquals(2, recorded("roof"));
        assertEquals(new TreeSet<>(), missing, "pictures are missing");
    }

    private long recorded(String path) {
        return video.recordings().stream().filter(r -> path.equals(r.get("path"))).count();
    }

    @Test
    void aRecordingWithoutAWholePictureLeavesNoFile() throws Exception {
        FakeCamera camera = new FakeCamera(video.registry, "roof");
        assertTrue(video.startRecording(camera.stream));
        waitUntil(() -> camera.stream.readers() == 1);
        camera.frame(FakeCamera.KEY_FRAME);
        waitUntil(() -> Files.isDirectory(recordings().resolve("roof")));
        assertTrue(video.stopRecording("roof"));
        assertFalse(video.isRecording("roof"));
        try (var left = Files.list(recordings().resolve("roof"))) {
            assertEquals(List.of(), left.toList());
        }
    }

    @Test
    void aStreamCannotBeRecordedOutsideTheFolder() throws Exception {
        FakeCamera camera = FakeCamera.unlisted("../outside");
        assertTrue(video.startRecording(camera.stream));
        waitUntil(() -> camera.stream.readers() == 1);
        camera.frame(FakeCamera.KEY_FRAME);
        waitUntil(() -> !video.isRecording("../outside"));
        assertFalse(Files.exists(dir.resolve("outside")));
    }

    @Test
    void detailsThatCannotBeSavedAreReported() throws Exception {
        Path file = recordings().resolve("yard/cam").resolve(OLD);
        assertTrue(LiveVideo.saveDetails(file, Json.map("path", "yard/cam")));
        Files.delete(recordings().resolve("yard/cam").resolve(OLD + ".json"));
        Files.createDirectory(recordings().resolve("yard/cam").resolve(OLD + ".json"));
        assertFalse(LiveVideo.saveDetails(file, Json.map("path", "yard/cam")));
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
        assertFalse(video.isRecording("gone"));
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
        assertEquals(SignIn.NOBODY, video.check(null, null, false, "cam", "test"));
        assertThrows(RtspServer.Unauthorized.class, () -> video.check(null, null, true, "cam", "test"));
        config.video.put("anonymousPublish", true);
        assertEquals(SignIn.NOBODY, video.check(null, null, true, "cam", "test"));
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

    // The system frees a port a moment after the thread that read from it has ended.
    private static boolean isFree(InetSocketAddress address) {
        try (DatagramSocket socket = new DatagramSocket(address)) {
            return socket.isBound();
        } catch (IOException e) {
            return false;
        }
    }

    @Test
    void everyVideoPortOpensAndClosesAgain() throws Exception {
        int rtsp = TestPorts.free();
        int rtmp = TestPorts.free();
        int rtp = TestPorts.free();
        while (rtp % 2 != 0) {
            rtp = TestPorts.free();
        }
        config.video.putAll(Json.map("rtspPort", rtsp, "rtpPort", rtp, "rtmpPort", rtmp));
        video.start();
        assertEquals(List.of(rtsp, rtmp), List.of(video.rtspPort(), video.rtmpPort()));
        InetSocketAddress packets = new InetSocketAddress(InetAddress.getLoopbackAddress(), rtp);
        assertThrows(BindException.class, () -> new DatagramSocket(packets).close(), "the port for video packets stayed closed");
        for (int port : List.of(rtsp, rtmp)) {
            new Socket(InetAddress.getLoopbackAddress(), port).close();
        }
        video.close();
        waitUntil(() -> isFree(packets));
        for (int port : List.of(rtsp, rtmp)) {
            assertThrows(ConnectException.class, () -> new Socket(InetAddress.getLoopbackAddress(), port).close(), port + " stayed open");
        }
    }

    @Test
    void aBrokenPieceOfAListIsSkipped() {
        assertArrayEquals(new String[] {FRESH, OLD}, video.recordings().stream().map(m -> Json.str(m, "file", "")).toArray(String[]::new));
    }

    @Test
    void aRecordingsFolderThatCannotBeOpenedIsReported() throws Exception {
        try (org.jtak.util.KeptLog log = new org.jtak.util.KeptLog(LiveVideo.class); org.jtak.LockedFolder closed = org.jtak.LockedFolder.closed(recordings())) {
            assertNotNull(closed);
            assertEquals(List.of(), video().recordings());
            assertTrue(log.has("could not save unfinished recordings in ") && log.has("could not list the recordings in "), log.lines.toString());
        }
        assertEquals(2, video.recordings().size());
    }

    @Test
    void aRecordingWhoseVideoCanNoLongerBeReadEndsAndIsKept() throws Exception {
        config.video.putAll(Json.map("record", true, "recordMinutes", 0));
        FakeCamera camera = new FakeCamera(video.registry, "roof");
        waitUntil(() -> camera.stream.readers() == 1);
        for (int number = 0; number < 5; number++) {
            camera.numberedFrame(number, false);
        }
        waitUntil(() -> Files.isDirectory(recordings().resolve("roof")));
        camera.breakView();
        try (KeptLog log = new KeptLog(LiveVideo.class)) {
            video.clock = () -> Instant.now().plus(Duration.ofSeconds(90));
            waitUntil(() -> !video.isRecording("roof"));
            assertTrue(log.has("its video could no longer be read"), log.lines.toString());
        }
        assertEquals(1, recorded("roof"));
        video.registry.unpublish(camera.stream);
    }

    @Test
    void oldRecordingsThatCannotBeDeletedAreNotCounted() throws Exception {
        Files.writeString(recordings().resolve("yard/cam").resolve(OLD + ".json"), Json.write(Json.map("path", "elsewhere", "file", OLD, "end", Instant.EPOCH.toString())));
        assertEquals(0, video.pruneRecordings(), "a recording that is not where its details say was counted");
        saved("yard/cam", OLD, Instant.EPOCH.toString());
        try (org.jtak.LockedFolder locked = org.jtak.LockedFolder.readOnly(recordings().resolve("yard/cam"))) {
            assertNotNull(locked);
            assertEquals(0, video.pruneRecordings());
        }
        assertEquals(1, video.pruneRecordings());
    }

    @Test
    void aRecordingEndsWithItsView() throws Exception {
        config.video.put("record", true);
        FakeCamera camera = new FakeCamera(video.registry, "roof");
        waitUntil(() -> camera.stream.readers() == 1);
        for (int number = 0; number < 5; number++) {
            camera.numberedFrame(number, false);
        }
        waitUntil(() -> Files.isDirectory(recordings().resolve("roof")));
        try (KeptLog log = new KeptLog(LiveVideo.class)) {
            camera.endView();
            waitUntil(() -> !video.isRecording("roof"));
            assertTrue(log.has("its video could no longer be read"), log.lines.toString());
        }
        assertEquals(1, recorded("roof"));
        assertTrue(video.stop("roof") && camera.stream.isClosed(), "a camera without a connection of its own was not stopped");
    }

    /** The video that waits when a file ends is written last, so a disk that fails then must end the whole recording. */
    @Test
    void aRecordingThatCannotWriteTheEndOfItsFileStops() throws Exception {
        config.video.putAll(Json.map("record", true, "recordMinutes", 0));
        java.util.concurrent.atomic.AtomicBoolean isBroken = new java.util.concurrent.atomic.AtomicBoolean();
        video.writers = (file, picture, details) -> new org.jtak.media.Mp4Writer(file, picture, details) {
            @Override
            public void writeFragment(byte[] fragment) throws java.io.IOException {
                if (isBroken.get()) {
                    throw new java.io.IOException("No space left on device");
                }
                super.writeFragment(fragment);
            }
        };
        FakeCamera camera = new FakeCamera(video.registry, "roof");
        waitUntil(() -> camera.stream.readers() == 1);
        camera.numberedFrame(0, false);
        camera.numberedFrame(1, false);
        waitUntil(() -> recordings().resolve("roof").toFile().list() instanceof String[] files && files.length > 0);
        try (KeptLog log = new KeptLog(LiveVideo.class)) {
            video.clock = () -> {
                if (Thread.currentThread().getName().equals("record-roof") && isBroken.compareAndSet(false, true)) {
                    for (int number = 2; number < 6; number++) {
                        camera.numberedFrame(number, false);
                    }
                    java.util.concurrent.locks.LockSupport.parkNanos(Duration.ofMillis(300).toNanos());
                }
                return Instant.now().plus(Duration.ofSeconds(90));
            };
            waitUntil(() -> !video.isRecording("roof"));
            assertTrue(log.has("stopped because it could not be written"), log.lines.toString());
        }
        assertEquals(0, camera.viewers(), "a recording that stopped went on watching");
    }

    @Test
    void aRecordingThatAKilledServerLeftIsSavedAtTheNextStart() throws Exception {
        config.video.put("record", true);
        FakeCamera camera = new FakeCamera(video.registry, "roof");
        waitUntil(() -> camera.stream.readers() == 1);
        for (int number = 0; number < 5; number++) {
            camera.numberedFrame(number, false);
        }
        Path roof = recordings().resolve("roof");
        waitUntil(() -> roof.toFile().list() instanceof String[] files && files.length == 2);
        waitUntil(() -> size(roof) > 500);
        Path killed = Files.createDirectories(dir.resolve("killed/recordings/roof"));
        try (var files = Files.list(roof)) {
            for (Path file : files.toList()) {
                Files.copy(file, killed.resolve(file.getFileName()), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
        Files.writeString(killed.resolve(".final-1.tmp"), "half a copy");
        Files.writeString(killed.resolve(".recording-9.tmp"), "broken");
        Files.writeString(killed.resolve(".recording-9.index.tmp"), "broken\n");
        try (KeptLog log = new KeptLog(LiveVideo.class)) {
            LiveVideo next = new LiveVideo(() -> config, null, null, new Collection(dir.resolve("next.jsonl")), () -> "127.0.0.1", killed.getParent(), ConnectionGuard.uncapped());
            next.finishTime = Duration.ofSeconds(10);
            next.close();
            assertEquals(1, next.recordings().size(), "the unfinished recording was lost");
            java.util.Map<String, Object> saved = next.recordings().getFirst();
            assertEquals("roof", saved.get("path"));
            assertTrue(Json.num(saved, "size", 0) > 1000 && Math.abs(Duration.between(Instant.parse(Json.str(saved, "start", "")), Instant.parse(Json.str(saved, "end", ""))).toSeconds()) < 10, saved.toString());
            assertNotNull(next.findRecording("roof/" + saved.get("file")));
            assertTrue(log.has("could not save the unfinished recording") && log.has("stopped without warning"), log.lines.toString());
        }
        assertEquals(2, killed.toFile().list().length, "working files stayed behind: " + List.of(killed.toFile().list()));
    }

    private static long size(Path folder) {
        java.io.File[] files = folder.toFile().listFiles();
        return java.util.Arrays.stream(files).mapToLong(java.io.File::length).sum();
    }

    @Test
    void aRecordingThatTakesLongToSaveIsReported() throws Exception {
        config.video.put("record", true);
        FakeCamera first = new FakeCamera(video.registry, "roof");
        waitUntil(() -> first.stream.readers() == 1);
        for (Duration wait : List.of(Duration.ofMillis(-1), Duration.ofMillis(20))) {
            video.saveWait = wait;
            video.finishTime = wait;
            try (KeptLog log = new KeptLog(LiveVideo.class)) {
                CountDownLatch goOn = new CountDownLatch(1);
                video.clock = () -> {
                    org.jtak.util.Interruptible.finished(() -> goOn.await(5, java.util.concurrent.TimeUnit.SECONDS));
                    return Instant.now();
                };
                FakeCamera slow = new FakeCamera(video.registry, "slow" + wait.toMillis());
                waitUntil(() -> slow.stream.readers() == 1);
                slow.frame(FakeCamera.KEY_FRAME);
                waitUntil(() -> slow.viewers() == 1);
                assertTrue(video.stopRecording(slow.stream.name));
                assertTrue(log.has("is still being saved"), log.lines.toString());
                video.close();
                assertTrue(log.has("a recording did not finish in time"), log.lines.toString());
                goOn.countDown();
            }
        }
    }

    @Test
    void theListNamesWhatEachStreamCarries() throws Exception {
        Sdp.Description both = new Sdp.Description();
        for (String[] each : new String[][] {{"audio", ""}, {"audio", "H264"}, {"video", "H265"}}) {
            Sdp.Track track = new Sdp.Track();
            track.media = each[0];
            track.codec = each[1];
            both.tracks.add(track);
        }
        video.registry.publish("sound", both, "", "test");
        new FakeCamera(video.registry, "roof");
        Map<String, Map<String, Object>> listed = new java.util.HashMap<>();
        video.streams(person(true, "Blue"), "host").forEach(s -> listed.put(Json.str(s, "path", ""), s));
        assertEquals(List.of("audio", "H264", "H265"), listed.get("sound").get("codecs"));
        assertEquals(List.of(false, true), List.of(listed.get("sound").get("browser"), listed.get("roof").get("browser")));
    }
}
