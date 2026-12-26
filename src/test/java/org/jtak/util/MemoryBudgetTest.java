package org.jtak.util;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jtak.http.HttpException;
import org.jtak.http.Request;
import org.jtak.http.TestRequests;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The memory that connections share while they receive large messages. */
class MemoryBudgetTest {
    private static final Duration LONG = Duration.ofSeconds(20);
    private static final Duration SHORT = Duration.ofMillis(50);
    private static final Runnable NOTHING = () -> { };

    @Test
    void nobodyGetsMoreThanThereIs() throws Exception {
        MemoryBudget budget = new MemoryBudget(100, LONG, SHORT);
        MemoryBudget.Holding one = budget.holding(NOTHING);
        MemoryBudget.Holding two = budget.holding(NOTHING);
        one.resize(60);
        two.resize(40);
        assertTrue(assertThrows(MemoryBudget.ShortException.class, () -> two.resize(41)).getMessage().contains("for 41 bytes"));
        one.resize(10);
        two.resize(90);
        assertEquals(100, budget.used());
        assertThrows(IOException.class, () -> two.resize(101));
        two.close();
        two.close();
        assertThrows(IOException.class, () -> two.resize(1), "memory nobody will give back was handed out");
        assertEquals(10, budget.used());
        one.close();
        assertEquals(0, budget.used());
    }

    /** Everybody who can sign in may upload, and a body has to be in memory before it is parsed. */
    @Test
    void aRequestThatIsTooLargeForTheMemoryIsAnsweredWithBusy() throws Exception {
        MemoryBudget budget = new MemoryBudget(1 << 20, LONG, SHORT);
        MemoryBudget.Holding one = budget.holding(NOTHING);
        assertEquals(1000, TestRequests.upload(new byte[1000], one).body().length);
        assertEquals(0, budget.used(), "a small request asked for memory");
        Request allowed = TestRequests.upload(new byte[200_000], one);
        assertEquals(200_000, allowed.body().length);
        long body = budget.used();
        assertTrue(body >= 400_000, "a body of 200,000 bytes held only " + body);
        allowed.memory().resize(1000);
        assertEquals(body + 1000, budget.used(), "the body was forgotten when the request needed more");
        one.resize(0);
        assertEquals(503, assertThrows(HttpException.class, () -> TestRequests.upload(new byte[900_000], one).body()).status);
        byte[] manyParts = "{},".repeat(20_000).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(503, assertThrows(HttpException.class, () -> TestRequests.upload(manyParts, one).body()).status);
        one.close();
        assertEquals(0, budget.used());
    }

    @Test
    void aFinishedAnswerGoesOutUnlessOthersNeedTheMemory() throws Exception {
        MemoryBudget budget = new MemoryBudget(100, LONG, LONG);
        MemoryBudget.Holding one = budget.holding(NOTHING);
        MemoryBudget.Holding two = budget.holding(NOTHING);
        assertTrue(one.tryResize(500), "an answer that exists already was refused although nobody else holds memory");
        assertFalse(two.tryResize(1));
        one.resize(60);
        assertTrue(two.tryResize(40));
        assertFalse(two.tryResize(41));
        assertEquals(100, budget.used());
        two.close();
        assertFalse(two.tryResize(1));
    }

    @Test
    void aMessageIsReadWholeAndHoldsOnlyWhatHasArrived() throws Exception {
        List<Long> asked = new ArrayList<>();
        MemoryBudget.Room room = asked::add;
        for (int size : new int[] {0, 1, 65_535, 65_536, 65_537, 200_000}) {
            byte[] sent = new byte[size];
            java.util.Arrays.fill(sent, (byte) 7);
            assertArrayEquals(sent, room.read(new java.io.ByteArrayInputStream(sent), size), "a message of " + size + " bytes");
            assertArrayEquals(sent, room.read(new java.io.ByteArrayInputStream(sent), size + 100_000), "an input that ends after " + size + " bytes");
        }
        asked.clear();
        room.read(new java.io.ByteArrayInputStream(new byte[200_000]), 200_000);
        assertTrue(asked.getLast() >= 3 * 200_000, "a message of 200,000 bytes held only " + asked);
        asked.clear();
        assertEquals(0, room.read(new java.io.ByteArrayInputStream(new byte[0]), 100 << 20).length);
        assertEquals(List.of(), asked, "a message that only announced its length asked for memory");
    }

    @Test
    void whoeverTakesHalfLeavesAsMuchForOthers() {
        MemoryBudget budget = MemoryBudget.of(100);
        MemoryBudget.Holding first = budget.holding(NOTHING);
        MemoryBudget.Holding second = budget.holding(NOTHING);
        assertFalse(first.resizeWithinHalf(51));
        assertTrue(first.resizeWithinHalf(50));
        assertFalse(second.resizeWithinHalf(26));
        assertTrue(second.resizeWithinHalf(25));
        assertTrue(first.resizeWithinHalf(45), "giving memory back was refused");
        assertEquals(70, budget.used());
        first.close();
        assertFalse(first.resizeWithinHalf(1));
        assertEquals(25, budget.used());
    }

    /** What somebody holds already counts once, whichever way more is asked for. */
    @Test
    void askingForMoreCountsOnlyTheDifference() throws Exception {
        MemoryBudget budget = MemoryBudget.of(100);
        MemoryBudget.Holding first = budget.holding(NOTHING);
        MemoryBudget.Holding second = budget.holding(NOTHING);
        first.resize(40);
        second.resize(30);
        assertTrue(first.tryResize(70));
        assertFalse(first.tryResize(71));
        first.resize(10);
        second.resize(20);
        assertTrue(first.resizeWithinHalf(40), "somebody who holds a little already got less than half");
        assertFalse(first.resizeWithinHalf(41));
    }

    @Test
    void aDocumentCountsAsTextAndAsItsParts() throws Exception {
        List<Long> asked = new ArrayList<>();
        MemoryBudget.Room room = asked::add;
        byte[] text = "x".repeat(100_000).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] parts = "<a/>".repeat(1000).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] both = "<a/>".repeat(25_000).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        for (byte[] document : List.of(new byte[2000], text, parts, both)) {
            room.holdDocument(document);
        }
        assertEquals(List.of(0L, 600_000L, ParsedSize.of(parts), 600_000 + ParsedSize.of(both)), asked);
    }

    /** Every other connection would wait for ever. */
    @Test
    void noCallKeepsOthersOut() throws Exception {
        MemoryBudget budget = MemoryBudget.of(100);
        MemoryBudget.Holding one = budget.holdingOfStranger(NOTHING);
        List<Runnable> calls = List.of(budget::used, budget::usedByStrangers, one::signedIn, () -> one.tryResize(1), () -> one.resizeWithinHalf(2), one::close);
        try (ExecutorService others = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Runnable call : calls) {
                call.run();
                assertTrue(others.submit(budget::used).get(LONG.toSeconds(), TimeUnit.SECONDS) <= 2);
            }
        }
    }

    @Test
    void thePartsOfARequestAddUp() throws Exception {
        MemoryBudget budget = new MemoryBudget(1 << 30, LONG, SHORT);
        try (MemoryBudget.Holding request = budget.holding(NOTHING)) {
            MemoryBudget.Room hits = request.part();
            MemoryBudget.Room line = request.part();
            hits.resize(1000);
            line.holdOne(MemoryBudget.SMALL_BYTES);
            assertEquals(1000, budget.used());
            line.holdOne(1 << 20);
            assertTrue(budget.used() > 1000 + (2 << 20), "a large event counts only " + budget.used());
            hits.resize(10);
            line.holdOne(0);
            assertEquals(10, budget.used());
        }
        assertEquals(0, budget.used());
    }

    @Test
    void aPartThatEndsAfterItsRequestGivesNothingBackTwice() throws Exception {
        MemoryBudget budget = new MemoryBudget(1 << 30, LONG, SHORT);
        MemoryBudget.Holding request = budget.holding(NOTHING);
        MemoryBudget.Room late = request.part();
        late.resize(1000);
        request.close();
        late.resize(0);
        assertEquals(0, budget.used());
        assertEquals("the connection has ended", assertThrows(IOException.class, () -> late.resize(1)).getMessage());
    }

    /** One connection may read, answer and end its calls at the same time. */
    @Test
    void partsMayChangeAtTheSameTime() throws Exception {
        MemoryBudget budget = new MemoryBudget(1000, LONG, Duration.ofSeconds(20));
        try (MemoryBudget.Holding connection = budget.holding(NOTHING); ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> all = new ArrayList<>();
            for (int thread = 0; thread < 16; thread++) {
                MemoryBudget.Room part = connection.part();
                all.add(threads.submit(() -> {
                    for (int round = 0; round < 2000; round++) {
                        part.resize(round % 60);
                    }
                    part.resize(0);
                    return null;
                }));
            }
            for (Future<?> one : all) {
                one.get(30, TimeUnit.SECONDS);
            }
            assertEquals(0, budget.used());
        }
    }

    @Test
    void whoeverWaitsGoesOnWhenMemoryIsFreed() throws Exception {
        MemoryBudget budget = new MemoryBudget(100, LONG, LONG);
        MemoryBudget.Holding first = budget.holding(NOTHING);
        MemoryBudget.Holding second = budget.holding(NOTHING);
        first.resize(80);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> waiting = pool.submit(() -> {
                second.resize(50);
                return null;
            });
            first.close();
            waiting.get(LONG.toSeconds(), TimeUnit.SECONDS);
        }
        assertEquals(50, budget.used());
    }

    /** A connection that ends while its message waits must not get memory that nobody would give back. */
    @Test
    void whoeverEndsWhileWaitingGetsNothing() throws Exception {
        MemoryBudget budget = new MemoryBudget(100, LONG, LONG);
        MemoryBudget.Holding first = budget.holding(NOTHING);
        MemoryBudget.Holding second = budget.holding(NOTHING);
        first.resize(80);
        second.resize(10);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Thread[] waiter = new Thread[1];
            Future<?> waiting = pool.submit(() -> {
                waiter[0] = Thread.currentThread();
                second.resize(50);
                return null;
            });
            Interruptible.pauseUntil(LONG, () -> waiter[0] != null && waiter[0].getState() == Thread.State.TIMED_WAITING);
            second.close();
            assertTrue(assertThrows(ExecutionException.class, () -> waiting.get(LONG.toSeconds(), TimeUnit.SECONDS)).getMessage().contains("the connection has ended"));
        }
        assertEquals(80, budget.used());
    }

    @Test
    void clientsWithoutASignInGetAtMostHalfTogether() throws Exception {
        MemoryBudget budget = new MemoryBudget(100, LONG, SHORT);
        MemoryBudget.Holding first = budget.holdingOfStranger(NOTHING);
        MemoryBudget.Holding second = budget.holdingOfStranger(NOTHING);
        first.resize(90);
        assertFalse(second.tryResize(1), "a single large message is allowed, and nothing beside it");
        first.resize(30);
        second.resize(20);
        assertThrows(MemoryBudget.ShortException.class, () -> second.resize(21));
        assertEquals(50, budget.usedByStrangers());
        budget.holding(NOTHING).resize(40);
        second.signedIn();
        assertEquals(30, budget.usedByStrangers());
        second.signedIn();
        assertEquals(30, budget.usedByStrangers());
        second.resize(30);
        first.close();
        first.signedIn();
        assertEquals(0, budget.usedByStrangers());
        assertEquals(70, budget.used());
    }

    @Test
    void aSignInMakesRoomForThoseWhoWait() throws Exception {
        MemoryBudget budget = new MemoryBudget(100, LONG, LONG);
        MemoryBudget.Holding first = budget.holdingOfStranger(NOTHING);
        MemoryBudget.Holding second = budget.holdingOfStranger(NOTHING);
        first.resize(50);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch isAsking = new CountDownLatch(1);
            Future<Long> waiting = threads.submit(() -> {
                isAsking.countDown();
                long start = System.nanoTime();
                second.resize(20);
                return System.nanoTime() - start;
            });
            isAsking.await();
            Interruptible.pauseUntil(SHORT, waiting::isDone);
            first.signedIn();
            assertTrue(waiting.get(LONG.toSeconds(), TimeUnit.SECONDS) < LONG.toNanos() / 2, "it was not told that there is room");
        }
        assertEquals(70, budget.used());
    }

    @Test
    void aClientWithoutASignInGivesWayBeforeOthers() throws Exception {
        MemoryBudget budget = new MemoryBudget(100, Duration.ZERO, SHORT);
        List<String> cut = java.util.Collections.synchronizedList(new ArrayList<>());
        budget.holding(() -> cut.add("signed in")).resize(50);
        MemoryBudget.Holding[] stranger = new MemoryBudget.Holding[1];
        CountDownLatch strangerIsCut = new CountDownLatch(1);
        stranger[0] = budget.holdingOfStranger(() -> {
            cut.add("stranger");
            stranger[0].close();
            strangerIsCut.countDown();
        });
        stranger[0].resize(40);
        assertThrows(MemoryBudget.ShortException.class, () -> stranger[0].part().resize(20));
        assertEquals(List.of(), cut, "a client without a sign-in pushed another one out");
        budget.holding(NOTHING).resize(45);
        assertTrue(strangerIsCut.await(LONG.toSeconds(), TimeUnit.SECONDS));
        assertEquals(List.of("stranger"), cut);
        assertEquals(95, budget.used());
    }

    /** Somebody who begins large messages and never ends them must not keep everybody else out. */
    @Test
    void whoeverHoldsMemoryTheLongestIsCutOff() throws Exception {
        MemoryBudget budget = new MemoryBudget(100, Duration.ZERO, LONG);
        CountDownLatch slowestIsCut = new CountDownLatch(1);
        AtomicInteger others = new AtomicInteger();
        MemoryBudget.Holding[] slowest = new MemoryBudget.Holding[1];
        slowest[0] = budget.holding(() -> {
            slowest[0].close();
            slowestIsCut.countDown();
        });
        slowest[0].resize(20);
        slowest[0].resize(50);
        MemoryBudget.Holding later = budget.holding(others::incrementAndGet);
        later.resize(30);
        budget.holding(NOTHING).resize(40);
        assertTrue(slowestIsCut.await(LONG.toSeconds(), TimeUnit.SECONDS));
        assertEquals(70, budget.used());
        assertEquals(0, others.get(), "more connections were cut off than needed");
    }

    @Test
    void nobodyIsCutOffBeforeTheirTime() throws Exception {
        MemoryBudget budget = new MemoryBudget(100, LONG, SHORT);
        AtomicInteger cut = new AtomicInteger();
        budget.holding(cut::incrementAndGet).resize(100);
        assertThrows(IOException.class, () -> budget.holding(NOTHING).resize(1));
        Thread.sleep(SHORT.toMillis());
        assertEquals(0, cut.get());
    }
}
