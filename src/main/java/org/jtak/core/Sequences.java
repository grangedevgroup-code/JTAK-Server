package org.jtak.core;

import java.util.HashMap;
import java.util.Map;

/** Counters under names that clients choose, of which every user may start a limited number. */
public final class Sequences {
    static final int MAX_PER_USER = 1000;
    public static final int MAX_NAME_CHARS = 256;
    private final Map<String, Long> last = new HashMap<>();
    private final Map<String, Integer> started = new HashMap<>();

    /** Counts a sequence up by one, or returns 0 when this user may not start another one. */
    public synchronized long next(String name, String user) {
        if (!last.containsKey(name)) {
            if (started.getOrDefault(user, 0) >= MAX_PER_USER) {
                return 0;
            }
            started.merge(user, 1, Integer::sum);
        }
        return last.merge(name, 1L, Long::sum);
    }
}
