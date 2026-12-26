package org.jtak.util;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checks whether the memory for unfinished messages counts for clients that have signed in or for the others. */
public final class HeldMemory {
    private static final Duration LONGEST_WAIT = Duration.ofSeconds(10);
    private static final int LOOK_EVERY_MS = 20;

    private HeldMemory() {
    }

    public static long mostBytes() {
        return MemoryShare.bytes(MemoryShare.REQUESTS_PERCENT);
    }

    /** Waits until this many connections hold so much, and makes it look as if they had held it for a minute, so that they may be cut off. */
    public static void makeOlder(int connections, long bytes) throws ReflectiveOperationException, InterruptedException {
        Field all = opened(MemoryBudget.class, "holders");
        Field held = opened(MemoryBudget.Holding.class, "bytes");
        Field since = opened(MemoryBudget.Holding.class, "since");
        List<Object> large = new ArrayList<>();
        long end = System.nanoTime() + LONGEST_WAIT.toNanos();
        while (large.size() < connections && System.nanoTime() < end) {
            Thread.sleep(LOOK_EVERY_MS);
            large.clear();
            for (Object holding : ((Set<?>) all.get(MemoryBudget.SERVER)).toArray()) {
                if (held.getLong(holding) >= bytes) {
                    large.add(holding);
                }
            }
        }
        assertEquals(connections, large.size(), "connections that hold " + bytes + " bytes");
        for (Object holding : large) {
            since.setLong(holding, since.getLong(holding) - Duration.ofMinutes(1).toNanos());
        }
    }

    private static Field opened(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    public static void assertHeldByStrangers(long bytes) throws InterruptedException {
        assertHeld(bytes, MemoryBudget.SERVER::usedByStrangers, "clients without a sign-in");
    }

    public static void assertHeldBySignedIn(long bytes) throws InterruptedException {
        assertHeld(bytes, () -> MemoryBudget.SERVER.used() - MemoryBudget.SERVER.usedByStrangers(), "clients that have signed in");
        // The server needs a moment to notice that an earlier client has left.
        Interruptible.pauseUntil(LONGEST_WAIT, () -> MemoryBudget.SERVER.usedByStrangers() < bytes);
        assertTrue(MemoryBudget.SERVER.usedByStrangers() < bytes, "it also counts for clients without a sign-in");
    }

    private static void assertHeld(long bytes, LongSupplier held, String who) throws InterruptedException {
        Interruptible.pauseUntil(LONGEST_WAIT, () -> held.getAsLong() >= bytes);
        assertTrue(held.getAsLong() >= bytes, who + " hold only " + held.getAsLong() + " bytes");
    }
}
