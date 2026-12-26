package org.jtak.util;

import java.time.ZonedDateTime;
import java.util.BitSet;
import java.util.Locale;
import java.util.Map;

/** A cron schedule with minute, hour, day, month and weekday fields, and an optional seconds field first. */
public final class Cron {
    private static final int PARTS_WITH_SECONDS = 6;
    private static final int LAST_WEEKDAY = 6;
    private static final int SUNDAY_AS_SEVEN = 7;
    // Allowed values of the five cron fields, minute, hour, day of month, month and day of week.
    private static final int[] SECOND = {0, 59};
    private static final int[] MINUTE = {0, 59};
    private static final int[] HOUR = {0, 23};
    private static final int[] DAY_OF_MONTH = {1, 31};
    private static final int[] MONTH = {1, 12};
    private static final int[] DAY_OF_WEEK = {0, 6};
    private static final Map<String, Integer> NAMES = Map.ofEntries(
            Map.entry("SUN", 0), Map.entry("MON", 1), Map.entry("TUE", 2), Map.entry("WED", 3), Map.entry("THU", 4),
            Map.entry("FRI", 5), Map.entry("SAT", 6), Map.entry("JAN", 1), Map.entry("FEB", 2), Map.entry("MAR", 3),
            Map.entry("APR", 4), Map.entry("MAY", 5), Map.entry("JUN", 6), Map.entry("JUL", 7), Map.entry("AUG", 8),
            Map.entry("SEP", 9), Map.entry("OCT", 10), Map.entry("NOV", 11), Map.entry("DEC", 12));

    private final Field minute;
    private final Field hour;
    private final Field day;
    private final Field month;
    private final Field weekday;

    private record Field(boolean any, BitSet values) {
        boolean has(int v) {
            return any || values.get(v);
        }
    }

    private Cron(Field minute, Field hour, Field day, Field month, Field weekday) {
        this.minute = minute;
        this.hour = hour;
        this.day = day;
        this.month = month;
        this.weekday = weekday;
    }

    /** True when the text is empty or a dash, which both mean the schedule is off. */
    public static boolean off(String expr) {
        String e = expr == null ? "" : expr.strip();
        return e.isEmpty() || e.equals("-");
    }

    public static Cron parse(String expr) {
        String[] f = parts(expr);
        if (f.length == PARTS_WITH_SECONDS) {
            f = java.util.Arrays.copyOfRange(f, 1, 6);
        }
        if (f.length != 5) {
            throw new IllegalArgumentException(
                    "a schedule has 5 fields (minute hour day month weekday) or 6 with seconds first");
        }
        return new Cron(field(f[0], MINUTE[0], MINUTE[1]), field(f[1], HOUR[0], HOUR[1]),
                field(f[2], DAY_OF_MONTH[0], DAY_OF_MONTH[1]), field(f[3], MONTH[0], MONTH[1]),
                field(f[4], DAY_OF_WEEK[0], DAY_OF_WEEK[1]));
    }

    private static String[] parts(String expr) {
        return expr.strip().split("\\s+");
    }

    /** Throws with the reason when the schedule is neither off nor valid. */
    public static void validate(String expr) {
        if (off(expr)) {
            return;
        }
        parse(expr);
        String[] parts = parts(expr);
        if (parts.length == PARTS_WITH_SECONDS) {
            field(parts[0], SECOND[0], SECOND[1]);
        }
    }

    /** True when the schedule is on and fires in the minute of the given time. */
    public static boolean due(String expr, ZonedDateTime t) {
        if (off(expr)) {
            return false;
        }
        try {
            return parse(expr).matches(t);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public boolean matches(ZonedDateTime t) {
        if (!minute.has(t.getMinute()) || !hour.has(t.getHour()) || !month.has(t.getMonthValue())) {
            return false;
        }
        int dow = t.getDayOfWeek().getValue() % 7;
        if (day.any() || weekday.any()) {
            return day.has(t.getDayOfMonth()) && weekday.has(dow);
        }
        return day.has(t.getDayOfMonth()) || weekday.has(dow);
    }

    private static int num(String v) {
        Integer n = NAMES.get(v.toUpperCase(Locale.ROOT));
        if (n != null) {
            return n;
        }
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("bad value " + v);
        }
    }

    private static Field field(String f, int lo, int hi) {
        if (f.equals("*") || f.equals("?")) {
            return new Field(true, new BitSet());
        }
        BitSet out = new BitSet();
        for (String part : f.split(",")) {
            int step = 1;
            int slash = part.indexOf('/');
            if (slash >= 0) {
                try {
                    step = Integer.parseInt(part.substring(slash + 1));
                } catch (NumberFormatException e) {
                    step = 0;
                }
                if (step <= 0) {
                    throw new IllegalArgumentException("bad step in " + part);
                }
                part = part.substring(0, slash);
            }
            int start = lo;
            int end = hi;
            if (!part.equals("*") && !part.equals("?")) {
                int dash = part.indexOf('-');
                if (dash > 0) {
                    start = num(part.substring(0, dash));
                    end = num(part.substring(dash + 1));
                } else {
                    start = num(part);
                    end = step > 1 ? hi : start;
                }
            }
            boolean weekdays = hi == LAST_WEEKDAY;
            if (weekdays && end == 0 && start > 0) {
                end = SUNDAY_AS_SEVEN;
            }
            boolean sundaySeven = weekdays && end == SUNDAY_AS_SEVEN;
            if (start < lo || start > end || end > hi && !sundaySeven) {
                throw new IllegalArgumentException(part + " is out of range " + lo + "-" + hi);
            }
            for (int v = start; v <= end; v += step) {
                out.set(v == SUNDAY_AS_SEVEN && weekdays ? 0 : v);
            }
        }
        return new Field(false, out);
    }
}
