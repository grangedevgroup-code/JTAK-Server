package org.jtak.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LockoutsTest {
    private static final long MINUTE_MS = 60_000;
    private final Lockouts lockouts = new Lockouts();

    private Lockouts.Lockout fail(String account, int times) {
        Lockouts.Lockout last = null;
        for (int i = 0; i < times; i++) {
            last = lockouts.failed(account);
        }
        return last;
    }

    @Test
    void everyTryPastTheFreeOnesLocksForLonger() {
        assertEquals(0, fail("ann", 4).until());
        assertFalse(lockouts.isLocked("ann") || lockouts.isLocked("nobody"));
        long now = System.currentTimeMillis();
        assertEquals(1, Math.round((double) (fail("ann", 1).until() - now) / MINUTE_MS));
        assertEquals(3, Math.round((double) (fail("ann", 2).until() - now) / MINUTE_MS));
        assertEquals(15, Math.round((double) (fail("ann", 50).until() - now) / MINUTE_MS));
        assertTrue(lockouts.isLocked("ann"));
        lockouts.clear("ann");
        assertFalse(lockouts.isLocked("ann"));
        assertEquals(1, fail("ann", 1).failures());
    }

    /** Trying many made-up names must not give anyone new free tries for a real one. */
    @Test
    void manyNamesDoNotResetTheCountOfOne() {
        fail("target", 4);
        fail("locked", 5);
        for (int i = 0; i <= Lockouts.MAX_TRACKED; i++) {
            lockouts.failed("made-up-" + i);
        }
        assertEquals(5, fail("target", 1).failures());
        assertTrue(lockouts.isLocked("locked"));
        assertEquals(1, lockouts.failed("made-up-1").failures(), "names tried once are not forgotten");
        for (int i = 0; i <= Lockouts.MAX_TRACKED; i++) {
            fail("twice-" + i, 2);
        }
        assertTrue(lockouts.isLocked("target") && lockouts.isLocked("locked"));
        assertEquals(1, lockouts.failed("twice-1").failures(), "the list of accounts grows without a limit");
    }

    @Test
    void anAccountStillLocksWhenTheListIsFull() {
        for (int i = 0; i < Lockouts.MAX_TRACKED; i++) {
            fail("twice-" + i, 2);
        }
        fail("target", 5);
        assertTrue(lockouts.isLocked("target"));
    }
}
