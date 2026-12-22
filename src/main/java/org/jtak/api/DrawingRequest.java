package org.jtak.api;

import org.jtak.util.Geo;
import org.jtak.util.Json;
import org.jtak.util.Utm;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** A drawing asked for on the dashboard map, checked so that ATAK can draw it. */
record DrawingRequest(
        DrawingKind kind,
        String uid,
        String name,
        String remarks,
        List<Geo.Position> points,
        List<List<Geo.Position>> lines,
        List<String> pointNames,
        double radiusMeters,
        double minorRadiusMeters,
        double angleDegrees,
        Style style,
        int northReference,
        int rangeUnits,
        String travelMethod,
        Duration keep) {

    /** How a drawing looks, with a null color where the sender picked none. */
    record Style(Integer stroke, Integer fill, double weight, String line, boolean hasLabels) {
    }

    private static final int MAX_POINTS = 5000;
    private static final int MAX_TEXT_CHARS = 200;
    private static final int MAX_REMARKS_CHARS = 4000;
    private static final double MAX_RADIUS_METERS = 2e7;
    private static final double MIN_STROKE_WEIGHT = 1;
    private static final double MAX_STROKE_WEIGHT = 10;
    private static final double DEFAULT_STROKE_WEIGHT = 3;
    private static final Duration DEFAULT_KEEP = Duration.ofDays(1);
    private static final Duration MAX_KEEP = Duration.ofDays(365);
    // ATAK numbers true, magnetic and grid north, and its three unit systems, from 0 to 2.
    private static final int LAST_READOUT_CHOICE = 2;
    private static final int MIN_POINTS_PER_LINE = 2;
    private static final Pattern UID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final List<String> LINE_STYLES = List.of("solid", "dashed", "dotted");
    private static final List<String> TRAVEL_METHODS = List.of("Driving", "Walking", "Flying", "Swimming", "Watercraft");

    /** Reads a request, or fails with a message that says what to send instead. */
    static DrawingRequest fromJson(Map<String, Object> body) {
        DrawingKind kind = DrawingKind.of(Json.str(body, "kind", ""));
        List<List<Geo.Position>> lines = kind == DrawingKind.FREEHAND ? linesIn(body.get("lines")) : List.of();
        List<Geo.Position> points = kind == DrawingKind.FREEHAND ? List.of() : positionsIn(body.get("points"));
        checkPointCount(kind, points);
        checkTotal(points, lines);
        String uid = Json.str(body, "uid", "").strip();
        if (!uid.isEmpty() && !UID.matcher(uid).matches()) {
            throw new IllegalArgumentException("uid must have at most 128 letters, digits, dots, dashes, colons or underscores");
        }
        DrawingRequest request = new DrawingRequest(
                kind,
                uid,
                shortText(Json.str(body, "name", "").strip(), "name", MAX_TEXT_CHARS),
                shortText(Json.str(body, "remarks", ""), "remarks", MAX_REMARKS_CHARS),
                points,
                lines,
                pointNamesIn(body, points.size()),
                Json.dbl(body, "radius", 0),
                Json.dbl(body, "minor", 0),
                Json.dbl(body, "angle", 0),
                styleIn(body),
                readoutChoice(body, "northRef"),
                readoutChoice(body, "units"),
                oneOf(Json.str(body, "method", ""), "method", TRAVEL_METHODS),
                keepIn(body));
        request.checkSize();
        return request;
    }

    private static Style styleIn(Map<String, Object> body) {
        double weight = Json.dbl(body, "weight", DEFAULT_STROKE_WEIGHT);
        if (!(weight >= MIN_STROKE_WEIGHT && weight <= MAX_STROKE_WEIGHT)) {
            throw new IllegalArgumentException("weight must be from " + (int) MIN_STROKE_WEIGHT + " to " + (int) MAX_STROKE_WEIGHT);
        }
        return new Style(argb(body, "stroke"), argb(body, "fill"), weight,
                oneOf(Json.str(body, "style", ""), "style", LINE_STYLES), Json.bool(body, "labels", false));
    }

    private static Integer argb(Map<String, Object> body, String key) {
        if (body.get(key) == null) {
            return null;
        }
        double value = Json.dbl(body, key, Double.NaN);
        if (value != Math.rint(value) || value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(key + " must be an ARGB value as a signed 32-bit number, for example -65536 for red");
        }
        return (int) value;
    }

    private static int readoutChoice(Map<String, Object> body, String key) {
        long choice = Json.num(body, key, 0);
        if (choice < 0 || choice > LAST_READOUT_CHOICE) {
            throw new IllegalArgumentException(key + " must be a whole number from 0 to " + LAST_READOUT_CHOICE);
        }
        return (int) choice;
    }

    private static Duration keepIn(Map<String, Object> body) {
        long minutes = Json.num(body, "minutes", 0);
        if (minutes <= 0) {
            return DEFAULT_KEEP;
        }
        if (minutes > MAX_KEEP.toMinutes()) {
            throw new IllegalArgumentException("minutes must be at most " + MAX_KEEP.toMinutes());
        }
        return Duration.ofMinutes(minutes);
    }

    /** The given choice, or the first one when none was given. */
    private static String oneOf(String value, String key, List<String> choices) {
        if (value.isEmpty()) {
            return choices.getFirst();
        }
        if (!choices.contains(value)) {
            throw new IllegalArgumentException(key + " must be one of " + String.join(", ", choices));
        }
        return value;
    }

    private static String shortText(String text, String key, int maxChars) {
        if (text.length() > maxChars) {
            throw new IllegalArgumentException(key + " must be at most " + maxChars + " characters");
        }
        return text;
    }

    private static List<String> pointNamesIn(Map<String, Object> body, int pointCount) {
        List<String> names = Json.strings(body, "names");
        if (names.size() > pointCount) {
            throw new IllegalArgumentException("names can have at most one entry per point");
        }
        names.forEach(name -> shortText(name, "each point name", MAX_TEXT_CHARS));
        return names;
    }

    private static List<List<Geo.Position>> linesIn(Object value) {
        if (!(value instanceof List<?> given) || given.isEmpty()) {
            throw new IllegalArgumentException("a freehand drawing needs lines, each a list of [lat, lon] points");
        }
        List<List<Geo.Position>> lines = new ArrayList<>();
        for (Object line : given) {
            List<Geo.Position> points = positionsIn(line);
            if (points.size() < MIN_POINTS_PER_LINE) {
                throw new IllegalArgumentException("each freehand line needs at least 2 points");
            }
            lines.add(points);
        }
        return lines;
    }

    private static List<Geo.Position> positionsIn(Object value) {
        List<Geo.Position> out = new ArrayList<>();
        if (value instanceof List<?> given) {
            given.forEach(point -> out.add(position(point)));
        }
        return out;
    }

    private static Geo.Position position(Object value) {
        boolean isPair = value instanceof List<?> pair && pair.size() == 2;
        if (isPair && ((List<?>) value).getFirst() instanceof Number lat && ((List<?>) value).getLast() instanceof Number lon) {
            Geo.Position p = new Geo.Position(lat.doubleValue(), lon.doubleValue());
            if (Geo.isOnGlobe(p.lat(), p.lon())) {
                return p;
            }
        }
        throw new IllegalArgumentException(
                "every point must be [lat, lon] with a latitude from -90 to 90 and a longitude from -180 to 180");
    }

    private static void checkPointCount(DrawingKind kind, List<Geo.Position> points) {
        boolean isTooFew = points.size() < kind.pointCount;
        boolean isTooMany = kind.isExactCount && points.size() > kind.pointCount;
        if (isTooFew || isTooMany) {
            String amount = (kind.isExactCount ? "exactly " : "at least ") + kind.pointCount;
            String noun = kind.pointCount == 1 ? " point" : " points";
            throw new IllegalArgumentException("a " + kind.id + " needs " + amount + noun + " as [lat, lon]");
        }
    }

    private static void checkTotal(List<Geo.Position> points, List<List<Geo.Position>> lines) {
        int total = points.size() + lines.stream().mapToInt(List::size).sum();
        if (total > MAX_POINTS) {
            throw new IllegalArgumentException("a drawing can have at most " + MAX_POINTS + " points");
        }
    }

    private void checkSize() {
        switch (kind) {
            case CIRCLE, RANGE_RING -> checkRadius(radiusMeters, "radius");
            case ELLIPSE -> {
                checkRadius(radiusMeters, "radius");
                checkRadius(minorRadiusMeters, "minor");
            }
            case RANGE_BEARING -> {
                if (Geo.distanceMeters(points.getFirst(), points.getLast()) <= 0) {
                    throw new IllegalArgumentException("a range and bearing line needs two different points");
                }
            }
            case BATTLE_POSITION -> {
                if (points.size() != 1 && points.size() != DrawingKind.RECTANGLE.pointCount) {
                    throw new IllegalArgumentException("a bpha needs its center as one [lat, lon] point, or its four corners");
                }
                if (!points.stream().allMatch(p -> Utm.covers(p.lat()))) {
                    throw new IllegalArgumentException(
                            "a battle position follows the UTM grid, so its latitude must be from -80 to 84");
                }
            }
            default -> {
            }
        }
    }

    private static void checkRadius(double meters, String key) {
        if (!(meters > 0 && meters <= MAX_RADIUS_METERS)) {
            throw new IllegalArgumentException(key + " must be more than 0 and at most " + (long) MAX_RADIUS_METERS + " meters");
        }
    }

    /** The name the sender gave, or the kind's usual one. */
    String title() {
        return name.isEmpty() ? kind.defaultName : name;
    }
}
