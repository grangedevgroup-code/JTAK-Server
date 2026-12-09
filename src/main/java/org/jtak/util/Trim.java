package org.jtak.util;

/** Strips characters from the ends of text in linear time, where an end-anchored regex can take quadratic time. */
public final class Trim {
    private Trim() {
    }

    /** The text without any of these characters at its start or end. */
    public static String ends(String s, String chars) {
        if (s == null) {
            return "";
        }
        int a = 0;
        int b = s.length();
        while (a < b && chars.indexOf(s.charAt(a)) >= 0) {
            a++;
        }
        while (b > a && chars.indexOf(s.charAt(b - 1)) >= 0) {
            b--;
        }
        return s.substring(a, b);
    }

    /** The text without any of these characters at its end. */
    public static String end(String s, String chars) {
        if (s == null) {
            return "";
        }
        int b = s.length();
        while (b > 0 && chars.indexOf(s.charAt(b - 1)) >= 0) {
            b--;
        }
        return s.substring(0, b);
    }
}
