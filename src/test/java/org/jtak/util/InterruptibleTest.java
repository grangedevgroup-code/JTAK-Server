package org.jtak.util;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InterruptibleTest {
    private static final long LONG_MS = 60_000;

    @Test
    void anInterruptedWaitFailsAndTheThreadStaysMarked() {
        Thread.currentThread().interrupt();
        IOException failed = assertThrows(IOException.class, () -> Interruptible.call(() -> {
            new CountDownLatch(1).await();
            return "";
        }));
        assertEquals("interrupted", failed.getMessage());
        assertTrue(Thread.interrupted(), "the thread was no longer marked as interrupted");
    }

    @Test
    void answersAndOtherFailuresPassThrough() throws IOException {
        assertEquals("answer", Interruptible.call(() -> "answer"));
        assertEquals("no route", assertThrows(IOException.class, () -> Interruptible.call(() -> {
            throw new IOException("no route");
        })).getMessage());
    }

    @Test
    void everyKindOfWaitEndsWhenTheThreadIsInterrupted() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        List<BooleanSupplier> waits = List.of(
                () -> Interruptible.finished(never::await),
                () -> Interruptible.succeeded(() -> never.await(1, TimeUnit.MINUTES)),
                () -> Interruptible.pause(LONG_MS),
                () -> Interruptible.finished(() -> Interruptible.pauseUntil(Duration.ofMinutes(1), () -> false)));
        for (BooleanSupplier wait : waits) {
            Thread.currentThread().interrupt();
            assertFalse(wait.getAsBoolean());
            assertTrue(Thread.interrupted(), "the thread was no longer marked as interrupted");
        }
        Thread.currentThread().interrupt();
        assertEquals("interrupted", assertThrows(IOException.class, () -> Interruptible.answer(new CompletableFuture<>())).getMessage());
        assertEquals("interrupted", assertThrows(IOException.class, () -> Interruptible.answer(new CompletableFuture<>(), 1, TimeUnit.MINUTES)).getMessage());
        assertTrue(Thread.interrupted(), "the thread was no longer marked as interrupted");
        Thread loop = Thread.ofVirtual().start(Interruptible.loop(never::await));
        loop.interrupt();
        assertTrue(loop.join(Duration.ofMillis(LONG_MS)), "the loop went on");
    }

    @Test
    void waitsThatAreNotInterruptedSayHowTheyEnded() throws Exception {
        assertTrue(Interruptible.finished(() -> Thread.sleep(1)));
        assertTrue(Interruptible.succeeded(() -> true));
        assertFalse(Interruptible.succeeded(() -> false));
        assertTrue(Interruptible.finished(() -> Interruptible.pauseUntil(Duration.ofMillis(1), () -> false)));
        assertTrue(Interruptible.finished(() -> Interruptible.pauseUntil(Duration.ofDays(1), () -> true)));
        assertThrows(IOException.class, () -> Interruptible.finished(() -> {
            throw new IOException("no route");
        }));
        assertEquals("answer", Interruptible.answer(CompletableFuture.completedFuture("answer")));
        assertEquals("answer", Interruptible.answer(CompletableFuture.completedFuture("answer"), 1, TimeUnit.SECONDS));
        assertEquals("no route", assertThrows(IOException.class, () -> Interruptible.answer(CompletableFuture.failedFuture(new IOException("no route")))).getMessage());
        IOException wrapped = assertThrows(IOException.class, () -> Interruptible.answer(CompletableFuture.failedFuture(new IllegalStateException("odd")), 1, TimeUnit.SECONDS));
        assertEquals("odd", wrapped.getCause().getMessage());
        assertThrows(TimeoutException.class, () -> Interruptible.answer(new CompletableFuture<>(), 1, TimeUnit.MILLISECONDS));
    }

    @Test
    void aFailureIsExplainedWithItsMessageOrItsKind() {
        assertEquals("no route", Failures.reason(new IOException("no route")));
        assertEquals("EOFException", Failures.reason(new java.io.EOFException()));
    }
}
