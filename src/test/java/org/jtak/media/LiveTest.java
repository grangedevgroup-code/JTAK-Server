package org.jtak.media;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.jtak.util.MemoryBudget;
import org.jtak.util.MemoryShare;
import org.jtak.util.Outbox;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One stream shared by its viewers, from before its first picture until it ends. */
class LiveTest {
    private static final Duration SOON = Duration.ofSeconds(10);
    private static final int LONGEST_QUEUE = 856;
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
        assertNull(live.picture());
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
        for (int i = 0; i < LONGEST_QUEUE + 2; i++) {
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
        for (int attempt = 0; attempt < 2; attempt++) {
            assertEquals(Registry.NO_STREAM, assertThrows(IllegalArgumentException.class, () -> Live.of(stream)).getMessage());
        }
    }

    private static List<String> durations(String playlist) {
        return playlist.lines().filter(line -> line.startsWith("#EXTINF:")).map(line -> line.substring(8, line.length() - 1)).toList();
    }

    @Test
    void aCameraWithoutFurtherKeyFramesDoesNotFillTheMemory() throws Exception {
        Live live = Live.of(stream);
        camera.frame(KEY_FRAME);
        assertEquals("", live.await(SOON));
        Live.Viewer viewer = live.watch();
        for (int sent = 0; sent < 2 * Live.MAX_GROUP_BYTES; sent += 60_000) {
            camera.bigFrame(OTHER_FRAME);
            assertNotNull(viewer.queue.poll(SOON), "the viewer got no picture");
        }
        assertTrue(live.heldBytes() <= 2L * Live.MAX_GROUP_BYTES, "the live view holds " + live.heldBytes() + " bytes");
        camera.frame(KEY_FRAME);
        for (int i = 0; i < 100; i++) {
            camera.frame(OTHER_FRAME);
        }
        camera.frame(KEY_FRAME);
        camera.frame(OTHER_FRAME);
        await(() -> live.playlist() != null, "the next group of pictures made no segment");
        assertEquals(List.of("4.040"), durations(live.playlist()), "a segment that was too large was offered");
    }

    /** A camera may run for months, and what an old segment held has to be free again. */
    @Test
    void anOldSegmentHoldsNothingAnyMore() throws Exception {
        MemoryBudget budget = MemoryBudget.of(64 << 20);
        Live live = Live.of(stream, budget);
        Live.Viewer viewer = live.watch();
        for (int group = 0; group < 2 * Live.HLS_KEEP; group++) {
            frame(KEY_FRAME);
            for (int i = 0; i < 60; i++) {
                frame(OTHER_FRAME);
                assertNotNull(viewer.queue.poll(SOON), "the viewer got no picture");
            }
        }
        String newest = "seg" + (2 * Live.HLS_KEEP - 2);
        await(() -> live.playlist() != null && live.playlist().contains(newest), "the newest segment is missing");
        assertEquals(Live.HLS_KEEP, durations(live.playlist()).size());
        long segment = live.segment(2 * Live.HLS_KEEP - 2).length;
        assertTrue(live.heldBytes() >= Live.HLS_KEEP * segment && live.heldBytes() <= (Live.HLS_KEEP + 2) * segment,
                "seven segments of " + segment + " bytes hold " + live.heldBytes());
        assertEquals(live.heldBytes(), budget.used());
    }

    @Test
    void whenMemoryIsShortTheOldestVideoGoesFirst() throws Exception {
        MemoryBudget budget = MemoryBudget.of(4 << 20);
        Live live = Live.of(stream, budget);
        frame(KEY_FRAME);
        assertEquals("", live.await(SOON));
        Live.Viewer viewer = live.watch();
        for (int group = 0; group < 4; group++) {
            for (int i = 0; i < 60; i++) {
                frame(OTHER_FRAME);
                assertNotNull(viewer.queue.poll(SOON), "the viewer got no picture");
            }
            frame(KEY_FRAME);
            assertNotNull(viewer.queue.poll(SOON), "the viewer got no key frame");
        }
        await(() -> live.playlist() != null && live.playlist().contains("seg2.m4s"), "small groups made no segments");
        assertTrue(live.segment(1).length > 60 * 100, "a segment has only " + live.segment(1).length + " bytes");
        for (int sent = 0; sent < 100; sent++) {
            camera.bigFrame(OTHER_FRAME);
            assertNotNull(viewer.queue.poll(SOON), "a viewer that keeps up lost its picture");
            assertTrue(budget.used() <= 2 << 20 && live.heldBytes() <= 2 << 20, "the live view holds " + live.heldBytes() + " bytes");
        }
        assertEquals(List.of(), durations(String.valueOf(live.playlist())), "old segments were kept instead of new pictures");
        Live.Viewer late = live.watch();
        assertEquals(0, late.queue.size(), "a new viewer got a group with a gap");
        frame(KEY_FRAME);
        frame(OTHER_FRAME);
        frame(OTHER_FRAME);
        await(() -> late.queue.size() > 0, "a new viewer never got a picture");
        registry.unpublish(stream);
        await(() -> budget.used() == 0, "a view that ended still holds memory");
        assertEquals(0, live.heldBytes());
    }

    /** Without the whole group the picture would be broken until the next key frame. */
    @Test
    void aNewViewerWaitsForTheNextKeyFrameWhileTooMuchWaitsForOthers() throws Exception {
        Live live = Live.of(stream, MemoryBudget.of(64 << 20));
        frame(KEY_FRAME);
        assertEquals("", live.await(SOON));
        Live.Viewer viewer = live.watch();
        for (int i = 0; i < 4; i++) {
            camera.bigFrame(OTHER_FRAME);
            assertNotNull(viewer.queue.poll(SOON), "the viewer got no picture");
        }
        Outbox<Outbox.Sized<String>> others = new Outbox<>(1);
        long size = MemoryShare.bytes(MemoryShare.ON_ITS_WAY_PERCENT);
        while (!others.offer(new Outbox.Sized<>("for others", size))) {
            size -= MemoryBudget.SMALL_BYTES;
        }
        Live.Viewer late = live.watch();
        assertEquals(0, late.queue.size(), "a new viewer got a part of the group");
        others.close();
        frame(OTHER_FRAME);
        frame(KEY_FRAME);
        frame(OTHER_FRAME);
        await(() -> late.queue.size() > 0, "a new viewer never got a picture");
    }

    @Test
    void aPictureThatDoesNotFitIsLeftOut() throws Exception {
        Live live = Live.of(stream, MemoryBudget.of(1 << 20));
        frame(KEY_FRAME);
        assertEquals("", live.await(SOON));
        Live.Viewer viewer = live.watch();
        camera.hugeFrame(OTHER_FRAME);
        frame(OTHER_FRAME);
        frame(KEY_FRAME);
        frame(OTHER_FRAME);
        frame(OTHER_FRAME);
        List<Integer> sizes = new java.util.ArrayList<>();
        await(() -> viewer.queue.size() > 1, "the pictures after the large one did not arrive");
        for (Outbox.Sized<byte[]> next = viewer.queue.poll(); next != null; next = viewer.queue.poll()) {
            sizes.add(next.value.length);
        }
        assertTrue(sizes.stream().allMatch(size -> size < 1000), "a picture that does not fit was sent: " + sizes);
    }

    @Test
    void picturesWithOddTimesStillPlay() throws Exception {
        Live live = Live.of(stream);
        camera.brokenPacket();
        camera.unreadableKeyFrame();
        assertEquals("no video arrived from the stream yet", live.await(Duration.ofMillis(100)));
        frame(KEY_FRAME);
        assertEquals("", live.await(SOON));
        for (int i = 0; i < 60; i++) {
            frame(OTHER_FRAME);
        }
        camera.pass(3600);
        frame(KEY_FRAME);
        frame(OTHER_FRAME);
        await(() -> live.playlist() != null, "no segment was made");
        assertEquals(List.of("2.433"), durations(live.playlist()), "the hour without pictures became part of the segment");
    }

    @Test
    void aNewViewerNeverGetsAGroupWithAGap() throws Exception {
        Live live = Live.of(stream);
        camera.frame(KEY_FRAME);
        assertEquals("", live.await(SOON));
        Live.Viewer steady = live.watch();
        int bigFrames = 0;
        for (long before = -1; live.heldBytes() != before || bigFrames < 3; bigFrames++) {
            before = live.heldBytes();
            assertTrue(bigFrames * 60_000L < 3L * Live.MAX_GROUP_BYTES, "the group never got full");
            camera.bigFrame(OTHER_FRAME);
            assertNotNull(steady.queue.poll(SOON), "the viewer got no picture");
        }
        int kept = live.watch().queue.size();
        for (int i = 0; i < 5; i++) {
            camera.frame(OTHER_FRAME);
            assertNotNull(steady.queue.poll(SOON), "the viewer got no small picture");
        }
        assertEquals(kept, live.watch().queue.size(), "small frames were kept after a large one was left out");
    }

    @Test
    void aViewerThatJoinsBetweenPicturesStartsAtTheNextKeyFrame() throws Exception {
        Live live = Live.of(stream);
        Live.Viewer first = live.watch();
        frame(KEY_FRAME);
        frame(OTHER_FRAME);
        frame(OTHER_FRAME);
        assertNotNull(first.queue.poll(SOON));
        assertNotNull(first.queue.poll(SOON));
        first.waitKey = true;
        frame(OTHER_FRAME);
        frame(OTHER_FRAME);
        frame(KEY_FRAME);
        frame(OTHER_FRAME);
        await(() -> first.queue.size() == 1, "the key frame did not arrive");
        frame(OTHER_FRAME);
        await(() -> first.queue.size() == 2, "the frame after the key frame did not arrive");
    }

    @Test
    void aReaderThatNobodyUsesEndsAndANewOneTakesOver() throws Exception {
        Live live = Live.of(stream);
        frame(KEY_FRAME);
        frame(OTHER_FRAME);
        assertEquals("", live.await(SOON));
        live.lastUsed = Instant.now().minus(Live.IDLE).minusSeconds(1);
        await(() -> live.stopped, "the reader went on without viewers");
        Live next = Live.of(stream);
        assertNotSame(live, next);
        frame(KEY_FRAME);
        frame(OTHER_FRAME);
        assertEquals("", next.await(SOON), "the new reader shows nothing");
    }

    @Test
    void aPictureNeedsBothPartsOfItsSettings() throws Exception {
        for (boolean hasFirst : new boolean[] {true, false}) {
            FakeCamera half = new FakeCamera(registry, "half-" + hasFirst);
            Live live = Live.of(half.stream);
            half.halfKeyFrame(hasFirst);
            assertEquals("no video arrived from the stream yet", live.await(Duration.ofMillis(100)));
            half.halfKeyFrame(!hasFirst);
            assertEquals("", live.await(SOON));
        }
    }

    @Test
    void twoPicturesWithTheSameTimeEachGetALength() throws Exception {
        Live live = Live.of(stream);
        frame(KEY_FRAME);
        assertEquals("", live.await(SOON));
        for (int i = 0; i < 60; i++) {
            frame(OTHER_FRAME);
        }
        camera.pass(0);
        frame(KEY_FRAME);
        frame(KEY_FRAME);
        await(() -> live.playlist() != null, "no segment was made");
        assertEquals(List.of("2.433"), durations(live.playlist()));
    }

    @Test
    void aKeyFrameThatBringsItsSettingsKeepsThemOnce() throws Exception {
        Live live = Live.of(stream);
        frame(KEY_FRAME);
        assertEquals("", live.await(SOON));
        Live.Viewer viewer = live.watch();
        camera.bareKeyFrame();
        frame(OTHER_FRAME);
        frame(OTHER_FRAME);
        List<Integer> sizes = new java.util.ArrayList<>();
        for (int i = 0; i < 2; i++) {
            sizes.add(viewer.queue.poll(SOON).value.length);
        }
        assertEquals(sizes.get(0), sizes.get(1), "a key frame without settings did not get those of the one before");
    }
}
