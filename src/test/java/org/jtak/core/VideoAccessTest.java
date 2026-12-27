package org.jtak.core;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jtak.Config;
import org.jtak.TestPorts;
import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.auth.SignIn;
import org.jtak.auth.VideoPass;
import org.jtak.media.FakeCamera;
import org.jtak.media.RtspServer;
import org.jtak.net.ConnectionGuard;
import org.jtak.pki.CertAuthority;
import org.jtak.store.Collection;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Who may open which stream, decided by the video service without a player around it. */
class VideoAccessTest {
    private static final String PASSWORD = "Viewer-pass-2026";
    private static final Duration LIFE = Duration.ofHours(1);

    @TempDir
    private Path dir;
    private final Config config = new Config();
    private Directory directory;
    private VideoPass passes;
    private LiveVideo video;

    @BeforeEach
    void open() throws Exception {
        config.bind = "127.0.0.1";
        config.video.putAll(Json.map("enabled", true, "rtspPort", TestPorts.free(), "rtpPort", 0, "rtmpPort", 0));
        directory = new Directory(dir, () -> config);
        directory.putUser("blair", PASSWORD, false, List.of("Blue"), List.of("Blue"));
        directory.putUser("remy", PASSWORD, false, List.of("Red"), List.of("Red"));
        passes = new VideoPass(dir.resolve("video.key"), directory::passwordMark);
        video = new LiveVideo(() -> config, directory, passes, new Collection(dir.resolve("videos.jsonl")), () -> "127.0.0.1", dir.resolve("recordings"), ConnectionGuard.uncapped());
        new FakeCamera(video.registry, "roof").stream.setMeta("groups", List.of("Blue"));
    }

    @AfterEach
    void close() throws Exception {
        video.close();
        directory.close();
    }

    @Test
    void anAccountOpensTheStreamsOfItsGroups() throws Exception {
        assertEquals("blair", video.check("blair", PASSWORD, false, "roof", "test").user());
        assertEquals("remy", video.check("remy", PASSWORD, false, "nothing-here", "test").user());
        assertThrows(RtspServer.Forbidden.class, () -> video.check("remy", PASSWORD, false, "roof", "test"));
        assertThrows(RtspServer.Forbidden.class, () -> video.check("remy", "wrong", false, "roof", "test"));
        assertTrue(video.mayWatch("blair", "roof") && video.mayWatch("remy", "nothing-here"));
        assertFalse(video.mayWatch("remy", "roof") || video.mayWatch("nobody", "roof"));
    }

    @Test
    void aPassStopsWorkingWithTheAccountItStandsFor() throws Exception {
        String pass = passes.issue(new VideoPass.Holder("blair", ""), "roof", LIFE);
        SignIn viewer = video.check(VideoPass.LOGIN, pass, false, "roof", "test");
        assertFalse(viewer.isOutdated("blair"));
        assertTrue(directory.deleteUser("blair"));
        assertTrue(viewer.isOutdated("blair"), "a pass outlived its account");
        assertThrows(RtspServer.Forbidden.class, () -> video.check(VideoPass.LOGIN, pass, false, "roof", "test"));
    }

    /** An account that happens to have the name that passes use keeps its own password. */
    @Test
    void anAccountNamedLikeThePassesSignsInWithItsPassword() throws Exception {
        directory.putUser(VideoPass.LOGIN, PASSWORD, false, List.of("Blue"), List.of("Blue"));
        assertEquals(VideoPass.LOGIN, video.check(VideoPass.LOGIN, PASSWORD, false, "roof", "test").user());
    }

    /** Without this, a video that points to another group's stream opens it as soon as an administrator shares that video. */
    @Test
    void aSharedVideoOnlyOpensStreamsItsReadersMayWatch() throws Exception {
        video.start();
        new FakeCamera(video.registry, "square").stream.setMeta("groups", List.of());
        Identity chief = new Identity("chief", true, Set.of(), Set.of(), "basic");
        assertTrue(sharedUrl(chief, "roof", List.of("Blue")).contains(VideoPass.LOGIN), "the camera's own group cannot play it");
        assertTrue(sharedUrl(chief, "square", List.of("Red")).contains(VideoPass.LOGIN), "a camera for everybody does not play for one group");
        assertTrue(sharedUrl(chief, "square", List.of()).contains(VideoPass.LOGIN), "a camera for everybody does not play for everybody");
        for (List<String> readers : List.of(List.of("Red"), List.of("Blue", "Red"), List.<String>of())) {
            assertFalse(sharedUrl(chief, "roof", readers).contains(VideoPass.LOGIN), "the stream was opened to " + readers);
        }
        assertFalse(sharedUrl(chief, "not-live-yet", List.of("Red")).contains(VideoPass.LOGIN), "a stream was opened before it started");
    }

    private String sharedUrl(Identity who, String stream, List<String> readers) {
        String url = "rtsp://127.0.0.1:" + config.video.get("rtspPort") + "/" + stream;
        Map<String, Object> connection = Json.map("groups", readers, "feeds", List.of(Json.map("url", url)));
        return Json.str(Json.objects(video.shared(connection, who, ""), "feeds").getFirst(), "url", "");
    }

    @Test
    void onlyKnownPeopleGetAddressesWithAPass() throws Exception {
        Identity blair = new Identity("blair", false, Set.of("Blue"), Set.of("Blue"), "basic");
        CertAuthority ca = CertAuthority.loadOrCreate(dir.resolve("ca"), "Test CA", "Test", 2048);
        CertAuthority.Issued cert = ca.issueClient("blair", Duration.ofDays(1));
        directory.recordCert(cert.cert(), "blair", "", "test");
        String serial = cert.cert().getSerialNumber().toString(16);
        String plain = "rtsp://127.0.0.1:" + config.video.get("rtspPort") + "/roof";
        Map<String, Object> connection = Json.map("feeds", List.of(Json.map("url", plain)));
        assertSame(connection, video.watchable(connection, blair, ""), "a server without video gave out a pass");
        video.certificateRevoked(serial);
        video.start();
        int port = video.rtspPort();
        video.start();
        assertEquals(port, video.rtspPort(), "starting twice opened another port");
        assertSame(connection, video.watchable(connection, Identity.anonymous("__ANON__"), ""));
        for (String each : List.of("", serial)) {
            String url = Json.str(Json.objects(video.watchable(connection, blair, each), "feeds").getFirst(), "url", "");
            String pass = url.substring(url.indexOf(VideoPass.LOGIN) + VideoPass.LOGIN.length() + 1, url.indexOf('@'));
            assertEquals("blair", video.check(VideoPass.LOGIN, pass, false, "roof", "test").user());
        }
        video.certificateRevoked("0");
        video.certificateRevoked(serial);
        assertTrue(video.running());
    }
}
