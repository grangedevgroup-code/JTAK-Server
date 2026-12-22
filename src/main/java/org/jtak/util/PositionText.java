package org.jtak.util;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads a position a person typed, as MGRS or as latitude and longitude. */
public final class PositionText {
    private static final String UNREADABLE = "enter MGRS such as 18S UJ 23478 06483, or latitude and longitude "
            + "such as 38.8895, -77.0353 or 38\u00b053'22\"N 77\u00b02'7\"W";
    private static final Pattern NUMBER = Pattern.compile("[-+]?\\d+(?:\\.\\d+)?");
    private static final Pattern HEMISPHERE = Pattern.compile("[NSEW]");
    private static final Pattern DEGREE_MARKS = Pattern.compile("[\u00b0\u00ba'\"\u2032\u2033]");
    private static final int MAX_TEXT_CHARS = 100;
    // Degrees, minutes and seconds.
    private static final int MAX_NUMBERS_PER_COORDINATE = 3;
    private static final double SIXTIETHS = 60;

    /** One typed coordinate and its hemisphere letter, which is a space when none was typed. */
    private record Coordinate(String text, char hemisphere) {
        boolean isLongitude() {
            return hemisphere == 'E' || hemisphere == 'W';
        }

        double degrees() {
            double value = degreesOf(text);
            return hemisphere == 'S' || hemisphere == 'W' ? -Math.abs(value) : value;
        }
    }

    private PositionText() {
    }

    /** The position the text names, or an exception whose message says what to type. */
    public static Geo.Position parse(String text) {
        if (text.length() > MAX_TEXT_CHARS) {
            throw unreadable();
        }
        if (Mgrs.looksLikeReference(text)) {
            return Mgrs.parse(text);
        }
        List<Coordinate> pair = split(DEGREE_MARKS.matcher(text.strip().toUpperCase(Locale.ROOT)).replaceAll(" "));
        double first = pair.getFirst().degrees();
        double second = pair.getLast().degrees();
        Geo.Position p = pair.getFirst().isLongitude() ? new Geo.Position(second, first) : new Geo.Position(first, second);
        if (!Geo.isOnGlobe(p.lat(), p.lon())) {
            throw new IllegalArgumentException("latitude must be from -90 to 90 and longitude from -180 to 180");
        }
        return p;
    }

    private static IllegalArgumentException unreadable() {
        return new IllegalArgumentException(UNREADABLE);
    }

    private static List<Coordinate> split(String text) {
        List<MatchResult> letters = HEMISPHERE.matcher(text).results().toList();
        if (letters.isEmpty()) {
            return splitWithoutLetters(text);
        }
        boolean isPair = letters.size() == 2;
        if (!isPair) {
            throw unreadable();
        }
        MatchResult first = letters.getFirst();
        MatchResult second = letters.getLast();
        String between = text.substring(first.end(), second.start());
        String before = text.substring(0, first.start());
        String after = text.substring(second.end());
        boolean lettersLead = before.isBlank();
        if (!lettersLead && !withoutSeparators(after).isEmpty()) {
            throw unreadable();
        }
        return List.of(
                new Coordinate(lettersLead ? between : before, first.group().charAt(0)),
                new Coordinate(lettersLead ? after : between, second.group().charAt(0)));
    }

    private static List<Coordinate> splitWithoutLetters(String text) {
        int comma = text.indexOf(',');
        if (comma >= 0) {
            return List.of(new Coordinate(text.substring(0, comma), ' '), new Coordinate(text.substring(comma + 1), ' '));
        }
        List<String> numbers = numbersIn(text);
        int half = numbers.size() / 2;
        if (numbers.isEmpty() || numbers.size() % 2 != 0) {
            throw unreadable();
        }
        return List.of(
                new Coordinate(String.join(" ", numbers.subList(0, half)), ' '),
                new Coordinate(String.join(" ", numbers.subList(half, numbers.size())), ' '));
    }

    private static List<String> numbersIn(String text) {
        List<String> out = new ArrayList<>();
        Matcher m = NUMBER.matcher(text);
        while (m.find()) {
            out.add(m.group());
        }
        if (!withoutSeparators(NUMBER.matcher(text).replaceAll("")).isEmpty()) {
            throw unreadable();
        }
        return out;
    }

    private static String withoutSeparators(String text) {
        return text.replace(",", "").strip();
    }

    private static double degreesOf(String text) {
        List<String> numbers = numbersIn(text);
        if (numbers.isEmpty() || numbers.size() > MAX_NUMBERS_PER_COORDINATE) {
            throw unreadable();
        }
        double total = Math.abs(Numbers.decimal(numbers.getFirst()));
        double divisor = SIXTIETHS;
        for (String part : numbers.subList(1, numbers.size())) {
            double value = Numbers.decimal(part);
            if (value < 0 || value >= SIXTIETHS) {
                throw new IllegalArgumentException("minutes and seconds must be from 0 to less than 60");
            }
            total += value / divisor;
            divisor *= SIXTIETHS;
        }
        return numbers.getFirst().startsWith("-") ? -total : total;
    }
}
