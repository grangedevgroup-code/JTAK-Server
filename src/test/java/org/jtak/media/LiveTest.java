package org.jtak.media;

import java.time.Duration;
import java.time.Instant;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One stream shared by its viewers, from before its first picture until it ends. */
class LiveTest {
    private static final Duration SOON = Duration.ofSeconds(10);
    private static final byte KEY_FRAME = FakeCamera.KEY_FRAME;
    private static final byte OTHER_FRAME = FakeCamera.OTHER_FRAME;

    private final Registry registry = new Registry();
    private final FakeCamera camera = new FakeCamera(registry, "cam");
    private final Registry.Stream stream = camera.stream;

    private void frame(byte kind) {
        camera.frame(kind);
    }

    private static void await(BooleanSupplier done, String what) throws InterruptedException {
        Instant end = Instant.now().plus(SOON);
        while (!done.getAsBoolean()) {
            assertTrue(Instant.now().isBefore(end), what);
            Thread.sleep(10);
        }
    }

    @Test
    void aViewerWaitsForTheFirstKeyFrame() throws Exception {
        Live live = Live.of(stream);
        assertEquals("no video arrived from the stream yet", live.await(Duration.ofMillis(1)));
        assertNull(live.params());
        Live.Viewer early = live.watch();
        frame(OTHER_FRAME);
        frame(KEY_FRAME);
        frame(OTHER_FRAME);
        frame(OTHER_FRAME);
        assertEquals("", live.await(SOON));
        await(() -> early.queue.size() == 2, "the key frame and the frame after it did not arrive");
        assertEquals(live, Live.of(stream), "each viewer started its own reader");
        Live.Viewer late = live.watch();
        assertEquals(2, late.queue.size(), "a later viewer did not start at the last key frame");
        live.unwatch(late);
    }

    @Test
    void aViewerThatIsTooSlowIsLetGo() throws Exception {
        Live live = Live.of(stream);
        frame(KEY_FRAME);
        assertEquals("", live.await(SOON));
        Live.Viewer slow = live.watch();
        int room = slow.queue.remainingCapacity();
        for (int i = 0; i < room + 2; i++) {
            frame(OTHER_FRAME);
            if (i % 100 == 0) {
                Thread.sleep(5);
            }
        }
        await(slow::isDone, "a viewer whose queue was full was kept");
        assertFalse(stream.isClosed());
    }

    @Test
    void viewersAreToldWhenTheStreamEnds() throws Exception {
        Live live = Live.of(stream);
        Live.Viewer viewer = live.watch();
        registry.unpublish(stream);
        assertEquals("the stream ended", live.await(SOON));
        await(viewer::isDone, "the viewer was not told");
        await(() -> live.watch().isDone(), "an ended stream took a new viewer");
        assertEquals(Registry.NO_STREAM, assertThrows(IllegalArgumentException.class, () -> Live.of(stream)).getMessage());
    }
}
