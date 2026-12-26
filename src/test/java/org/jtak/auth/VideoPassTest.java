package org.jtak.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jtak.auth.VideoPass.Holder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What fits in a pass to watch a stream, and what is refused. */
class VideoPassTest {
    private static final Duration DAY = Duration.ofDays(1);

    private final Map<String, String> passwords = new HashMap<>(Map.of("ann", "first"));

    @TempDir
    Path dir;

    @Test
    void aPassNamesItsHolderAndFitsInAnAddress() throws Exception {
        VideoPass passes = new VideoPass(dir.resolve("key"), passwords::get);
        String longPath = "team/".repeat(30) + "cam";
        for (Holder h : List.of(new Holder("ann", ""), new Holder("Zoë O'Neil", ""), new Holder("n".repeat(64), ""), new Holder("", "7"),
                new Holder("", "492b1d45b857679fe01f7b30d004a29f"), new Holder("", "f".repeat(40)))) {
            String pass = passes.issue(h, longPath, DAY);
            assertTrue((VideoPass.LOGIN + ":" + pass).length() <= VideoPass.MAX_SIGN_IN_CHARS, pass);
            assertEquals(h, passes.check(pass, longPath));
            assertNull(passes.check(pass, longPath + "2"));
            assertNull(passes.check(pass.substring(0, pass.length() - 2), longPath), "a pass that was cut off works");
        }
        assertNull(passes.issue(new Holder("n".repeat(90), ""), "cam", DAY), "a pass that a player would cut off was given out");
    }

    @Test
    void otherPassesAreRefused() throws Exception {
        VideoPass passes = new VideoPass(dir.resolve("key"), passwords::get);
        Holder ann = new Holder("ann", "");
        assertNull(passes.check(passes.issue(ann, "cam", Duration.ofSeconds(-1)), "cam"));
        assertNull(passes.check(new VideoPass(dir.resolve("other"), passwords::get).issue(ann, "cam", DAY), "cam"));
        for (String wrong : List.of("", "AAAA", "not base64!", "A".repeat(60))) {
            assertNull(passes.check(wrong, "cam"));
        }
        assertEquals(ann, new VideoPass(dir.resolve("key"), passwords::get).check(passes.issue(ann, "cam", DAY), "cam"), "a restart ended a pass");
    }

    @Test
    void aNewPasswordEndsThePassesOfAUserAndNotOfACertificate() throws Exception {
        VideoPass passes = new VideoPass(dir.resolve("key"), passwords::get);
        Holder ann = new Holder("ann", "");
        Holder certificate = new Holder("", "7f");
        String before = passes.issue(ann, "cam", DAY);
        String byCertificate = passes.issue(certificate, "cam", DAY);
        passwords.put("ann", "second");
        assertNull(passes.check(before, "cam"));
        assertEquals(certificate, passes.check(byCertificate, "cam"));
        assertEquals(ann, passes.check(passes.issue(ann, "cam", DAY), "cam"));
    }

    @Test
    void aPassIsTakenOutOfAnAddress() {
        assertEquals("rtsp://10.0.0.1/cam", VideoPass.removeFrom("rtsp://videopass:abc-_9@10.0.0.1/cam"));
        assertEquals("10.0.0.1", VideoPass.removeFrom("videopass:abc@10.0.0.1"));
        assertEquals("rtsp://ann:pw@10.0.0.1/cam", VideoPass.removeFrom("rtsp://ann:pw@10.0.0.1/cam"));
    }
}
