package org.jtak.util;

import java.time.Instant;

/** Moments worked out from numbers that come from outside. */
public final class Times {
    private Times() {
    }

    /** The moment a number of seconds before another, which is never earlier than 1970. */
    public static Instant secondsBefore(Instant end, long seconds) {
        return seconds >= end.getEpochSecond() ? Instant.EPOCH : end.minusSeconds(Math.max(0, seconds));
    }
}
