package org.jtak.auth;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Counts wrong passwords per account and locks an account for longer with each one past the free tries. */
final class Lockouts {
    static final int MAX_TRACKED = 100_000;
    private static final int FREE_ATTEMPTS = 5;
    private static final long STEP_MS = 60_000L;
    private static final int MAX_STEPS = 15;

    private final Map<String, Lockout> all = new ConcurrentHashMap<>();

    /** How many wrong passwords in a row an account got and until when it is locked, which is 0 when it is not. */
    record Lockout(int failures, long until) {
        private boolean isLocked() {
            return until > System.currentTimeMillis();
        }
    }

    boolean isLocked(String account) {
        Lockout lock = all.get(account);
        return lock != null && lock.isLocked();
    }

    /** Counts a wrong password and returns the state of the account after it. */
    Lockout failed(String account) {
        Lockout counted = all.compute(account, (key, old) -> {
            int failures = old == null ? 1 : old.failures + 1;
            int steps = Math.min(MAX_STEPS, failures - FREE_ATTEMPTS + 1);
            return new Lockout(failures, steps > 0 ? System.currentTimeMillis() + STEP_MS * steps : 0);
        });
        if (all.size() > MAX_TRACKED) {
            all.entrySet().removeIf(e -> e.getValue().failures == 1 && !e.getKey().equals(account));
        }
        if (all.size() > MAX_TRACKED) {
            all.entrySet().removeIf(e -> !e.getValue().isLocked() && !e.getKey().equals(account));
        }
        return counted;
    }

    void clear(String account) {
        all.remove(account);
    }
}
