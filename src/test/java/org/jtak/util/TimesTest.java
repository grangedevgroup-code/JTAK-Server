package org.jtak.util;

import java.time.Instant;
import org.jtak.cot.CotEvent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Times and spans that come from outside never leave the years a calendar can show. */
class TimesTest {
    private static final Instant NOON = Instant.parse("2026-01-01T12:00:00Z");

    @Test
    void aSpanGoesBackNoFurtherThan1970() {
        assertEquals(Instant.parse("2026-01-01T11:59:00Z"), Times.secondsBefore(NOON, 60));
        assertEquals(Instant.EPOCH, Times.secondsBefore(NOON, NOON.getEpochSecond()));
        assertEquals(Instant.EPOCH, Times.secondsBefore(NOON, Long.MAX_VALUE));
        assertEquals(NOON, Times.secondsBefore(NOON, Long.MIN_VALUE));
    }

    @Test
    void yearsWithoutFourDigitsAreNotTimes() {
        for (String odd : new String[] {"+1000000000-01-01T00:00:00Z", "+10000-01-01T00:00:00Z", "-0001-12-31T23:59:59Z", "+99999-01-01T00:00:00+02:00", "2026-13-45T99:99:99Z", "", null}) {
            assertNull(CotEvent.timeOrNull(odd), odd);
            assertEquals(Instant.EPOCH, CotEvent.time(odd), odd);
        }
        for (String fine : new String[] {"9999-12-31T23:59:59Z", "0001-01-01T00:00:00Z", "2026-01-01T12:00:00"}) {
            assertEquals(Instant.parse(fine.endsWith("Z") ? fine : fine + "Z"), CotEvent.timeOrNull(fine), fine);
        }
    }
}
