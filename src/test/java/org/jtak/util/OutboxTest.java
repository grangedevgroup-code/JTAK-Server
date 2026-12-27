package org.jtak.util;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What waits for receivers that read slowly, not at all, or leave. */
class OutboxTest {
    private static final long MEMORY = 20_000_000;
    private static final int LARGE = 1_000_000;
    private static final int SMALL = 5_000;
    private static final int MANY = 1000;
    private static final int ROUNDS = 2000;
    private static final Duration NO_TIME = Duration.ZERO;
    private static final Duration LONG = Duration.ofSeconds(20);
    private final Outbox.Memory memory = new Outbox.Memory(MEMORY);

    private Outbox<Outbox.Sized<String>> outbox() {
        return new Outbox<>(MANY, memory);
    }

    private static int offered(Outbox<Outbox.Sized<String>> to, List<Outbox.Sized<String>> all) {
        return (int) all.stream().filter(to::offer).count();
    }

    private static List<Outbox.Sized<String>> items(int count, long bytes) {
        return IntStream.range(0, count).mapToObj(number -> new Outbox.Sized<>("item " + number, bytes)).toList();
    }

    @Test
    void aReceiverThatDoesNotReadKeepsOnlyAPartOfTheMemory() {
        Outbox<Outbox.Sized<String>> stuck = outbox();
        List<Outbox.Sized<String>> large = items(100, LARGE);
        int kept = offered(stuck, large);
        assertTrue(kept > 3 && kept < 7, kept + " of 20 million bytes were kept for one receiver");
        assertEquals((long) kept * LARGE, memory.used());
        assertSame(large.getFirst(), stuck.poll());
        assertFalse(stuck.offer(large.getLast()), "an item counts as read while it is being written");
        assertSame(large.get(1), stuck.poll());
        assertTrue(stuck.offer(large.getLast()));
        stuck.close();
        assertEquals(0, memory.used());
    }

    /** Chats and positions must not get lost because somebody sends large files at the same time. */
    @Test
    void largeItemsLeaveRoomForSmallOnes() {
        Outbox<Outbox.Sized<String>> slow = outbox();
        assertTrue(offered(slow, items(100, LARGE)) < 100);
        assertEquals(300, offered(slow, items(300, SMALL)));
        assertTrue(offered(slow, items(MANY, SMALL)) < MANY);
        slow.close();
        assertEquals(0, memory.used());
    }

    /** One large message on its way must not cost its receiver the positions and alerts that come after it. */
    @Test
    void smallItemsFitBehindALargeOneWhenMemoryIsShort() {
        Outbox<Outbox.Sized<String>> reading = outbox();
        assertTrue(reading.offer(new Outbox.Sized<>("huge", MEMORY)));
        int fits = (int) (Outbox.ALWAYS_BYTES / SMALL);
        assertEquals(fits, offered(reading, items(MANY, SMALL)));
        assertEquals("huge", reading.poll().value);
        assertEquals("item 0", reading.poll().value);
        assertTrue(offered(reading, items(1, SMALL)) > 0, "nothing fits after the large item was written");
        reading.close();
        assertEquals(0, memory.used());
    }

    /** A receiver that is behind with large messages still gets the small ones while memory is free. */
    @Test
    void largeItemsTakeNoRoomFromSmallOnes() {
        Outbox<Outbox.Sized<String>> behind = outbox();
        assertTrue(behind.offer(new Outbox.Sized<>("a third", MEMORY / 3)));
        int positions = 500;
        assertEquals(positions, offered(behind, items(positions, SMALL)));
    }

    @Test
    void oneItemOfAnySizeReachesAReceiverThatReads() {
        Outbox<Outbox.Sized<String>> idle = outbox();
        assertTrue(idle.offer(new Outbox.Sized<>("huge", MEMORY - LARGE)));
        assertFalse(idle.offer(new Outbox.Sized<>("next", LARGE)), "more was kept for a receiver that is over its share");
        assertEquals("huge", idle.poll().value);
        assertNull(idle.poll());
        assertEquals(0, memory.used());
    }

    @Test
    void anItemThatWaitsForManyCountsOnce() {
        List<Outbox.Sized<String>> all = items(5, LARGE);
        List<Outbox<Outbox.Sized<String>>> stuck = IntStream.range(0, 50).mapToObj(i -> outbox()).toList();
        stuck.forEach(one -> assertEquals(5, offered(one, all)));
        assertEquals(5L * LARGE, memory.used());
        stuck.subList(1, 50).forEach(Outbox::close);
        assertEquals(5L * LARGE, memory.used());
        stuck.getFirst().close();
        assertEquals(0, memory.used());
    }

    /** Phones that lost their coverage at different times wait for different messages. */
    @Test
    void whenAFewStoppedReadingTheOthersStillGetTheirs() {
        List<Outbox<Outbox.Sized<String>>> stuck = IntStream.range(0, 4).mapToObj(i -> outbox()).toList();
        stuck.forEach(one -> offered(one, items(MANY, SMALL)));
        assertTrue(memory.used() < MEMORY, "they take " + memory.used());
        Outbox<Outbox.Sized<String>> joining = outbox();
        assertEquals(50, offered(joining, items(50, SMALL)), "a device that just joined missed something");
        joining.close();
        Outbox<Outbox.Sized<String>> reading = outbox();
        for (Outbox.Sized<String> next : items(MANY, LARGE)) {
            assertTrue(reading.offer(next), "a receiver that reads missed something");
            assertSame(next, reading.poll());
            assertNull(reading.poll());
        }
        reading.close();
        stuck.forEach(Outbox::close);
        assertEquals(0, memory.used());
    }

    @Test
    void whenAllMemoryIsUsedUpReceiversThatReadStillGetSmallItems() {
        List<Outbox<Outbox.Sized<String>>> stuck = IntStream.range(0, 100).mapToObj(i -> outbox()).toList();
        stuck.forEach(one -> offered(one, items(MANY, SMALL)));
        assertTrue(memory.used() < MEMORY * 1.4, "they take " + memory.used());
        Outbox<Outbox.Sized<String>> reading = outbox();
        assertFalse(reading.offer(new Outbox.Sized<>("large", LARGE)));
        for (int round = 0; round < MANY; round++) {
            assertEquals(10, offered(reading, items(10, SMALL)), "a receiver that reads missed something");
            IntStream.range(0, 10).forEach(i -> reading.poll());
        }
        reading.close();
        stuck.forEach(Outbox::close);
        assertEquals(0, memory.used());
    }

    @Test
    void aFullOrClosedOutboxTakesNothing() throws Exception {
        Outbox<Outbox.Sized<String>> two = new Outbox<>(2, memory);
        assertEquals(2, offered(two, items(3, SMALL)));
        assertFalse(two.offer(new Outbox.Sized<>("late", SMALL), Duration.ofMillis(1)));
        assertEquals(2, two.size());
        two.close();
        assertEquals(0, two.size());
        assertFalse(two.offer(new Outbox.Sized<>("late", SMALL)) || two.offer(new Outbox.Sized<>("late", SMALL), LONG));
        assertNull(two.poll(LONG));
        assertNull(two.poll());
        assertEquals(0, memory.used());
    }

    @Test
    void whoeverWaitsGoesOnAsSoonAsThereIsSomethingToDo() throws Exception {
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Outbox<Outbox.Sized<String>> one = new Outbox<>(1, memory);
            Future<Outbox.Sized<String>> reader = pool.submit(() -> one.poll(LONG));
            Outbox.Sized<String> first = new Outbox.Sized<>("first", SMALL);
            one.offer(first);
            assertSame(first, reader.get());
            assertTrue(one.offer(new Outbox.Sized<>("second", SMALL)));
            Future<Boolean> writer = pool.submit(() -> one.offer(new Outbox.Sized<>("third", SMALL), LONG));
            assertEquals("second", one.poll(NO_TIME).value);
            assertTrue(writer.get());
            Future<Boolean> refused = pool.submit(() -> one.offer(new Outbox.Sized<>("fourth", SMALL), LONG));
            one.close();
            assertFalse(refused.get());
        }
    }

    @Test
    void aReceiverThatWaitsIsToldAboutTheEnd() throws Exception {
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Outbox<Outbox.Sized<String>> one = new Outbox<>(1, memory);
            assertEquals(0, pool.submit(one::size).get());
            Future<Outbox.Sized<String>> reader = pool.submit(() -> one.poll(LONG));
            Interruptible.pauseUntil(Duration.ofMillis(50), reader::isDone);
            one.poll();
            one.size();
            one.close();
            assertNull(reader.get(LONG.toSeconds() / 2, TimeUnit.SECONDS));
        }
    }

    /** Room may also come from another receiver, which does not wake up this one. */
    @Test
    void roomThatAnotherReceiverMadeIsFound() throws Exception {
        Outbox<Outbox.Sized<String>> other = outbox();
        assertTrue(other.offer(new Outbox.Sized<>("huge", MEMORY - SMALL)));
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Outbox<Outbox.Sized<String>> waiting = outbox();
            assertFalse(waiting.offer(new Outbox.Sized<>("large", LARGE), NO_TIME));
            Future<Boolean> writer = pool.submit(() -> waiting.offer(new Outbox.Sized<>("large", LARGE), LONG));
            other.close();
            assertTrue(writer.get());
            waiting.close();
        }
        assertEquals(0, memory.used());
    }

    /** Something offered at the moment the receiver leaves must not count for ever. */
    @Test
    void leavingAtAnyMomentLetsEverythingGo() throws Exception {
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < ROUNDS; round++) {
                Outbox<Outbox.Sized<String>> leaving = new Outbox<>(4, memory);
                CountDownLatch go = new CountDownLatch(1);
                List<Callable<?>> all = List.of(() -> offered(leaving, items(3, SMALL)), () -> leaving.poll(NO_TIME), () -> {
                    leaving.close();
                    return null;
                });
                List<Future<?>> running = new ArrayList<>();
                for (Callable<?> each : all) {
                    running.add(pool.submit(() -> {
                        go.await();
                        return each.call();
                    }));
                }
                go.countDown();
                for (Future<?> one : running) {
                    one.get();
                }
                assertEquals(0, memory.used(), "something still counts after round " + round);
            }
        }
    }
}
