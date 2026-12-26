package org.jtak.util;

import java.time.Duration;
import java.util.concurrent.locks.LockSupport;

/** Lets everybody else go on during long work, because virtual threads only take turns when one of them waits. */
public final class Turns {
    private static final long LONGEST_TURN_NANOS = Duration.ofMillis(1).toNanos();
    // Yielding is not enough, because the scheduler may pick the same thread again and again.
    private static final long PAUSE_NANOS = 1000;

    private long began = System.nanoTime();

    /** Has to be called after every small step of the work. */
    public void next() {
        if (System.nanoTime() - began >= LONGEST_TURN_NANOS) {
            LockSupport.parkNanos(PAUSE_NANOS);
            began = System.nanoTime();
        }
    }
}
