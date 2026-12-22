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

    /** The whole number in the text, or an exception whose message names the text. */
    public static int wholeNumber(String text) {
        try {
            return Integer.parseInt(text.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("\"" + text + "\" is not a whole number", e);
        }
    }

    /** The finite number in the text, or an exception whose message names the text. */
    public static double decimal(String text) {
        double value = Double.NaN;
        try {
            value = Double.parseDouble(text.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("\"" + text + "\" is not a number", e);
        }
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("\"" + text + "\" is not a finite number");
        }
        return value;
    }
}
