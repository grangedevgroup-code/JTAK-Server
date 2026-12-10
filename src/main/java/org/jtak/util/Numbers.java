package org.jtak.util;

/** Small number helpers shared across the server. */
public final class Numbers {
    private Numbers() {
    }

    /** The value rounded to the given number of decimal places, for display. */
    public static double round(double value, int places) {
        double scale = Math.pow(10, places);
        return Math.round(value * scale) / scale;
    }
}
