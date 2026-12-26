package org.jtak.api;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import org.jtak.media.FakeCamera;
import org.jtak.media.Live;
import org.jtak.media.Registry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveFragmentsTest {
    /** A camera that sends nothing for a while must not end the picture for whoever is watching. */
    @Test
    @Timeout(20)
    void aQuietCameraKeepsItsWatchers() throws Exception {
        Live live = Live.of(new FakeCamera(new Registry(), "quiet").stream);
        Live.Viewer viewer = live.watch();
        ByteArrayOutputStream shown = new ByteArrayOutputStream();
        Duration briefly = Duration.ofMillis(5);
        Thread page = Thread.ofVirtual().start(org.jtak.util.Interruptible.loop(() -> {
            try {
                DashApiRoutes.sendFragments(viewer, shown, briefly);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }));
        assertTrue(!page.join(briefly.multipliedBy(20)), "the picture ended while the camera was quiet");
        viewer.queue.offer(new org.jtak.util.Outbox.Sized<>(new byte[] {1, 2}, 2));
        while (shown.size() < 2) {
            Thread.onSpinWait();
        }
        live.unwatch(viewer);
        assertTrue(page.join(Duration.ofSeconds(10)), "a page went on after its view was over");
        assertArrayEquals(new byte[] {1, 2}, shown.toByteArray());
    }
}
