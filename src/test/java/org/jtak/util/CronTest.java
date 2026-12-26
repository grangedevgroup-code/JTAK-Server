package org.jtak.util;

import java.time.ZonedDateTime;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Schedules, checked against times whose weekday is known. */
class CronTest {
    private static final ZonedDateTime SUNDAY_NOON = ZonedDateTime.parse("2026-11-01T12:00:00Z");
    private static final ZonedDateTime MONDAY_NOON = SUNDAY_NOON.plusDays(1);

    private static void fires(String schedule, ZonedDateTime time) {
        assertTrue(Cron.due(schedule, time), schedule + " did not fire at " + time);
    }

    private static void waits(String schedule, ZonedDateTime time) {
        assertFalse(Cron.due(schedule, time), schedule + " fired at " + time);
    }

    @Test
    void everyFieldMustMatch() {
        fires("* * * * *", SUNDAY_NOON);
        fires("0 12 1 11 *", SUNDAY_NOON);
        waits("1 12 1 11 *", SUNDAY_NOON);
        waits("0 13 1 11 *", SUNDAY_NOON);
        waits("0 12 2 11 *", SUNDAY_NOON);
        waits("0 12 1 10 *", SUNDAY_NOON);
        fires("0 12 ? NOV SUN", SUNDAY_NOON);
        waits("0 12 ? nov mon", SUNDAY_NOON);
    }

    @Test
    void aDayAndAWeekdayTogetherFireOnEither() {
        fires("0 12 1 * MON", SUNDAY_NOON);
        fires("0 12 1 * MON", MONDAY_NOON);
        waits("0 12 1 * MON", SUNDAY_NOON.plusDays(2));
    }

    @Test
    void sundayIsBothZeroAndSeven() {
        for (String sunday : new String[] {"0", "7", "SUN", "5-7", "FRI-SUN", "SAT,SUN"}) {
            fires("0 12 * * " + sunday, SUNDAY_NOON);
            waits("0 12 * * " + sunday, MONDAY_NOON);
        }
    }

    @Test
    void stepsAndListsCountFromTheirStart() {
        fires("*/15 * * * *", SUNDAY_NOON.plusMinutes(45));
        waits("*/15 * * * *", SUNDAY_NOON.plusMinutes(50));
        fires("10/20 * * * *", SUNDAY_NOON.plusMinutes(50));
        waits("10/20 * * * *", SUNDAY_NOON.plusMinutes(40));
        fires("5,10-12 * * * *", SUNDAY_NOON.plusMinutes(11));
        waits("5,10-12 * * * *", SUNDAY_NOON.plusMinutes(6));
        fires("10-30/10 * * * *", SUNDAY_NOON.plusMinutes(20));
        waits("10-30/10 * * * *", SUNDAY_NOON.plusMinutes(40));
        fires("0 0 ?/2 * *", SUNDAY_NOON.withDayOfMonth(3).withHour(0));
        waits("0 0 ?/2 * *", SUNDAY_NOON.withDayOfMonth(4).withHour(0));
    }

    @Test
    void aSecondsFieldInFrontIsAccepted() {
        fires("0 0 12 * * *", SUNDAY_NOON);
        waits("0 0 13 * * *", SUNDAY_NOON);
    }

    @Test
    void anEmptyScheduleOrADashIsOff() {
        for (String off : new String[] {null, "", "  ", "-", " - "}) {
            assertTrue(Cron.off(off));
            waits(off, SUNDAY_NOON);
            assertDoesNotThrow(() -> Cron.validate(off));
        }
        assertDoesNotThrow(() -> Cron.validate("0 3 * * *"));
    }

    @Test
    void schedulesThatMakeNoSenseSayWhy() {
        refused("* * * *", "a schedule has 5 fields (minute hour day month weekday) or 6 with seconds first");
        refused("60 * * * *", "60 is out of range 0-59");
        refused("* * 0 * *", "0 is out of range 1-31");
        refused("30-10 * * * *", "30-10 is out of range 0-59");
        refused("* * * * 8", "8 is out of range 0-6");
        refused("soon * * * *", "bad value soon");
        refused("*/0 * * * *", "bad step in */0");
        refused("*/x * * * *", "bad step in */x");
        for (String seconds : new String[] {"\"0", "60", "soon"}) {
            assertThrows(IllegalArgumentException.class, () -> Cron.validate(seconds + " 30 2 * * *"), seconds);
        }
    }

    private static void refused(String schedule, String reason) {
        assertEquals(reason, assertThrows(IllegalArgumentException.class, () -> Cron.validate(schedule)).getMessage());
        waits(schedule, SUNDAY_NOON);
    }
}
