package org.jtak.util;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class TurnsTest {
    private static final Duration WAIT = Duration.ofSeconds(20);

    /** Without turns the last thread would only start once one of the others has ended. */
    @Test
    void longWorkOnEveryProcessorLetsOthersGoOn() throws Exception {
        AtomicBoolean isReached = new AtomicBoolean();
        AtomicBoolean isOver = new AtomicBoolean();
        List<Thread> busy = new ArrayList<>();
        for (int thread = 0; thread < 2 * Runtime.getRuntime().availableProcessors(); thread++) {
            busy.add(Thread.ofVirtual().start(() -> {
                Turns turns = new Turns();
                while (!isReached.get() && !isOver.get()) {
                    turns.next();
                }
            }));
        }
        Thread.ofVirtual().start(() -> isReached.set(true)).join(WAIT);
        isOver.set(true);
        for (Thread thread : busy) {
            thread.join(WAIT);
        }
        assertTrue(isReached.get(), "a thread had to wait for the end of long work");
    }
}
