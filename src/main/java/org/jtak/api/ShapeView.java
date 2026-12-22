package org.jtak.api;

import org.jtak.cot.CotEvent;
import org.jtak.util.Geo;
import org.jtak.util.Json;
import org.jtak.util.MagneticField;
import org.jtak.util.Utm;
import org.jtak.util.Xml;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Reads the lines, areas and circles of ATAK drawings for the dashboard map. */
final class ShapeView {
    private static final int MAX_POINTS = 2000;
    private static final int MIN_POINTS_PER_LINE = 2;
    private static final Pattern HEX_ARGB = Pattern.compile("[0-9a-fA-F]{8}");
    private static final int HEX_RADIX = 16;
    // ATAK numbers its range units and north references, and the map uses their names.
    private static final Map<String, String> RANGE_UNITS = Map.of("0", "english", "1", "metric", "2", "nautical");
    private static final String MAGNETIC_NORTH = "magnetic";
    private static final String GRID_NORTH = "grid";
    private static final Map<String, String> NORTHS = Map.of("0", "true", "1", MAGNETIC_NORTH, "2", GRID_NORTH);

    /** The points an event links to and the callsign each one carries. */
    private record LinkedPoints(List<Geo.Position> positions, List<String> names) {
    }

    private ShapeView() {
    }

    /** The drawing an event carries, or null when it is not one or has nothing to draw. */
    static Map<String, Object> of(CotEvent e) {
        Map<String, Object> view = styleOf(e.detail);
        String type = e.type;
        boolean hasShape = false;
        if (type.startsWith(DrawingKind.ROUTE.cotType)) {
            hasShape = addRoute(view, e.detail);
        } else if (type.startsWith(DrawingKind.RANGE_BEARING.cotType)) {
            hasShape = addRangeBearing(view, e);
        } else if (type.startsWith("u-d-c") || type.startsWith("u-r-b-c")) {
            hasShape = addEllipse(view, e);
        } else if (type.startsWith(DrawingKind.RECTANGLE.cotType)) {
            hasShape = addRectangle(view, e.detail);
        } else if (type.startsWith(DrawingKind.FREEHAND.cotType)) {
            hasShape = addFreehand(view, e.detail);
        } else if (type.startsWith("u-d-")) {
            hasShape = addLineOrPolygon(view, e.detail);
        }
        return hasShape ? view : null;
    }

    /** The first point of a shape, for drawings ATAK sends without a position of their own. */
    static Geo.Position firstPoint(Map<String, Object> shape) {
        Object points = shape.get("points");
        if (points == null && shape.get("lines") instanceof List<?> lines) {
            points = lines.getFirst();
        }
        if (points instanceof List<?> all && all.getFirst() instanceof List<?> first) {
            return new Geo.Position(((Number) first.getFirst()).doubleValue(), ((Number) first.getLast()).doubleValue());
        }
        return null;
    }

    private static Map<String, Object> styleOf(Xml detail) {
        Map<String, Object> view = Json.map();
        PointStyle.putIfPresent(view, "stroke", PointStyle.argbColor(PointStyle.valueOf(detail, "strokeColor")));
        PointStyle.putIfPresent(view, "fill", PointStyle.argbColor(PointStyle.valueOf(detail, "fillColor")));
        double width = PointStyle.parse(PointStyle.valueOf(detail, "strokeWeight"));
        if (width > 0 && Double.isFinite(width)) {
            view.put("width", width);
        }
        String line = PointStyle.valueOf(detail, "strokeStyle");
        if ("dashed".equals(line) || "dotted".equals(line)) {
            view.put("dash", line);
        }
        if ("true".equals(PointStyle.valueOf(detail, "labels_on"))) {
            view.put("labels", true);
        }
        return view;
    }

    private static boolean addRoute(Map<String, Object> view, Xml detail) {
        view.put("kind", DrawingKind.ROUTE.id);
        view.put("route", true);
        LinkedPoints linked = linkedPoints(detail);
        if (linked.names().stream().anyMatch(name -> !name.isBlank())) {
            view.put("names", linked.names());
        }
        Xml attributes = detail.child("link_attr");
        if (attributes != null) {
            PointStyle.putIfPresent(view, "method", attributes.attr("method"));
            if (!view.containsKey("stroke")) {
                PointStyle.putIfPresent(view, "stroke", PointStyle.argbColor(attributes.attr("color")));
            }
        }
        return addPoints(view, linked.positions());
    }

    /** Adds the line a range and bearing runs along from the event's own point. */
    private static boolean addRangeBearing(Map<String, Object> view, CotEvent e) {
        double range = PointStyle.parse(PointStyle.valueOf(e.detail, "range"));
        double bearing = PointStyle.parse(PointStyle.valueOf(e.detail, "bearing"));
        boolean isUsable = range > 0 && Double.isFinite(range) && Double.isFinite(bearing);
        if (!isUsable) {
            return false;
        }
        String north = NORTHS.getOrDefault(String.valueOf(PointStyle.valueOf(e.detail, "northRef")), "");
        view.put("kind", DrawingKind.RANGE_BEARING.id);
        view.put("range", range);
        view.put("bearing", bearing);
        view.put("shownBearing", shownBearing(bearing, north, e));
        PointStyle.putIfPresent(view, "northRef", north);
        PointStyle.putIfPresent(view, "units", RANGE_UNITS.get(String.valueOf(PointStyle.valueOf(e.detail, "rangeUnits"))));
        Geo.Position from = new Geo.Position(e.lat, e.lon);
        return addPoints(view, List.of(from, Geo.destination(from, range, bearing)));
    }

    /** The bearing measured from the north the sender picked, as ATAK shows it. */
    private static double shownBearing(double trueBearing, String north, CotEvent e) {
        return switch (north) {
            case MAGNETIC_NORTH -> MagneticField.magneticBearing(trueBearing, new Geo.Position(e.lat, e.lon), e.hae, e.time);
            case GRID_NORTH -> Geo.normalizeBearing(trueBearing - Utm.gridConvergence(e.lat, e.lon));
            default -> trueBearing;
        };
    }

    /** Adds a circle or ellipse, where ATAK writes a circle's radius but an ellipse's full axes. */
    private static boolean addEllipse(Map<String, Object> view, CotEvent e) {
        Xml shape = e.detail.child("shape");
        Xml ellipse = shape == null ? null : shape.child("ellipse");
        if (ellipse == null) {
            return false;
        }
        double major = PointStyle.parse(ellipse.attr("major"));
        if (!(major > 0 && Double.isFinite(major))) {
            return false;
        }
        view.put("closed", true);
        if (e.type.startsWith(DrawingKind.ELLIPSE.cotType)) {
            double minor = PointStyle.parse(ellipse.attr("minor"));
            double angle = PointStyle.parse(ellipse.attr("angle"));
            view.put("kind", DrawingKind.ELLIPSE.id);
            view.put("radius", major / 2);
            view.put("minor", minor > 0 && Double.isFinite(minor) ? minor / 2 : major / 2);
            view.put("angle", Double.isFinite(angle) ? angle : 0);
        } else {
            boolean isRangeRing = e.type.startsWith("u-r-b-c");
            view.put("kind", isRangeRing ? DrawingKind.RANGE_RING.id : DrawingKind.CIRCLE.id);
            view.put("radius", major);
        }
        if (!view.containsKey("stroke")) {
            PointStyle.putIfPresent(view, "stroke", kmlLineColor(shape));
        }
        return true;
    }

    private static boolean addRectangle(Map<String, Object> view, Xml detail) {
        view.put("kind", DrawingKind.RECTANGLE.id);
        view.put("closed", true);
        if (detail.child("BPHA") != null) {
            view.put("bpha", true);
        }
        return addPoints(view, linkedPoints(detail).positions());
    }

    private static boolean addLineOrPolygon(Map<String, Object> view, Xml detail) {
        List<Geo.Position> points = linkedPoints(detail).positions();
        Xml shape = detail.child("shape");
        Xml polyline = shape == null ? null : shape.child("polyline");
        boolean isMarkedClosed = polyline != null && "true".equals(polyline.attr("closed"));
        boolean endsWhereItStarts = points.size() > 2 && points.getFirst().equals(points.getLast());
        if (view.containsKey("fill") || isMarkedClosed || endsWhereItStarts) {
            view.put("kind", DrawingKind.POLYGON.id);
            view.put("closed", true);
        } else {
            view.put("kind", DrawingKind.LINE.id);
        }
        return addPoints(view, points);
    }

    /** Adds the strokes of a freehand drawing, each a whole event kept in a link. */
    private static boolean addFreehand(Map<String, Object> view, Xml detail) {
        List<List<List<Double>>> lines = new ArrayList<>();
        int total = 0;
        for (Xml link : detail.all("link")) {
            CotEvent stroke = strokeIn(link);
            if (stroke == null) {
                continue;
            }
            List<Geo.Position> points = linkedPoints(stroke.detail).positions();
            if (points.size() < MIN_POINTS_PER_LINE || total + points.size() > MAX_POINTS) {
                continue;
            }
            if (lines.isEmpty()) {
                Map<String, Object> strokeStyle = styleOf(stroke.detail);
                PointStyle.putIfPresent(view, "stroke", strokeStyle.get("stroke"));
                PointStyle.putIfPresent(view, "width", strokeStyle.get("width"));
            }
            total += points.size();
            lines.add(pairs(points));
        }
        view.put("kind", DrawingKind.FREEHAND.id);
        view.put("lines", lines);
        return !lines.isEmpty();
    }

    private static CotEvent strokeIn(Xml link) {
        String xml = link.attr("line");
        if (xml.isBlank()) {
            return null;
        }
        try {
            return CotEvent.parse(xml);
        } catch (Xml.XmlException e) {
            return null;
        }
    }

    private static LinkedPoints linkedPoints(Xml detail) {
        LinkedPoints out = new LinkedPoints(new ArrayList<>(), new ArrayList<>());
        for (Xml link : detail.all("link")) {
            Geo.Position p = positionIn(link.attr("point"));
            if (p != null && out.positions().size() < MAX_POINTS) {
                out.positions().add(p);
                out.names().add(link.attr("callsign"));
            }
        }
        return out;
    }

    private static Geo.Position positionIn(String text) {
        String[] parts = text.split(",");
        if (parts.length < 2) {
            return null;
        }
        Geo.Position p = new Geo.Position(PointStyle.parse(parts[0]), PointStyle.parse(parts[1]));
        return Geo.isOnGlobe(p.lat(), p.lon()) ? p : null;
    }

    private static boolean addPoints(Map<String, Object> view, List<Geo.Position> points) {
        view.put("points", pairs(points));
        return points.size() >= MIN_POINTS_PER_LINE;
    }

    private static List<List<Double>> pairs(List<Geo.Position> points) {
        return points.stream().map(p -> List.of(p.lat(), p.lon())).toList();
    }

    /** The line color of a shape's KML style, which ATAK writes with alpha, red, green and blue in that order. */
    private static String kmlLineColor(Xml shape) {
        Xml node = shape;
        for (String name : List.of("link", "Style", "LineStyle", "color")) {
            node = node == null ? null : node.child(name);
        }
        String hex = node == null ? "" : node.text.strip();
        return HEX_ARGB.matcher(hex).matches() ? PointStyle.argbColor(Long.toString(Long.parseLong(hex, HEX_RADIX))) : "";
    }
}
