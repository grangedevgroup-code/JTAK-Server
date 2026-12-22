package org.jtak.api;

import org.jtak.cot.CotEvent;
import org.jtak.util.Geo;
import org.jtak.util.Utm;
import org.jtak.util.Xml;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Builds the CoT events ATAK sends for its drawings, with every element in ATAK's order. */
final class Drawings {
    private static final String TYPED_IN = "h-e";
    private static final String GROUND_TEAM_TYPE = "a-f-G-U-C";
    private static final int ATAK_RED = 0xffff0000;
    private static final int RGB_MASK = 0x00ffffff;
    // ATAK writes a circle as an ellipse turned all the way around.
    private static final double CIRCLE_ANGLE_DEGREES = 360;
    // ATAK draws a battle position as a purple square 2 km across with a light purple fill.
    private static final double BATTLE_POSITION_HALF_METERS = 1000;
    private static final int BATTLE_POSITION_STROKE = 0xff7f007f;
    private static final int BATTLE_POSITION_FILL = 0x267f007f;

    /** Who made a drawing, as ATAK's creator element names them. */
    record Creator(String uid, String callsign) {
    }

    private final DrawingRequest request;
    private final Creator creator;
    private final CotEvent event;
    private final Xml detail;

    private Drawings(DrawingRequest request, Creator creator, Instant now) {
        this.request = request;
        this.creator = creator;
        event = newEvent(request.uid().isEmpty() ? CotEvent.newUid() : request.uid(), request.kind().cotType, now);
        detail = event.detail;
    }

    static CotEvent build(DrawingRequest request, Creator creator, Instant now) {
        Drawings drawing = new Drawings(request, creator, now);
        switch (request.kind()) {
            case ROUTE -> drawing.addRoute();
            case RANGE_BEARING -> drawing.addRangeBearing();
            case FREEHAND -> drawing.addFreehand();
            case CIRCLE, ELLIPSE, RANGE_RING -> drawing.addEllipse();
            case BATTLE_POSITION -> drawing.addBattlePosition();
            case RECTANGLE, POLYGON, LINE -> drawing.addOutline(request.points());
            default -> throw new IllegalStateException("no builder for the drawing kind " + request.kind());
        }
        return drawing.event;
    }

    private CotEvent newEvent(String uid, String type, Instant now) {
        CotEvent e = CotEvent.create(uid, type, request.keep().toSeconds());
        e.how = TYPED_IN;
        e.access = "Undefined";
        e.time = now;
        e.start = now;
        e.stale = now.plus(request.keep());
        return e;
    }

    /** Adds a rectangle, polygon or line as corner links around a center point. */
    private void addOutline(List<Geo.Position> corners) {
        List<Geo.Position> points = new ArrayList<>(corners);
        if (request.kind() == DrawingKind.POLYGON && !points.getFirst().equals(points.getLast())) {
            points.add(points.getFirst());
        }
        moveTo(event, middleOf(points));
        addTitle(detail);
        addPoints(detail, points);
        addExtras(detail);
        addCreator();
        detail.add("archive");
        addLabels(request.style().hasLabels());
        boolean isRectangle = request.kind().cotType.equals(DrawingKind.RECTANGLE.cotType);
        if (!isRectangle) {
            detail.add("color").attr("value", stroke());
        }
        addStroke(detail);
        if (request.kind() != DrawingKind.LINE) {
            addFill();
        }
        addRemarks();
    }

    private void addBattlePosition() {
        List<Geo.Position> given = request.points();
        addOutline(given.size() == 1 ? gridSquare(given.getFirst(), BATTLE_POSITION_HALF_METERS) : given);
        detail.add("BPHA").attr("value", "BPHA");
    }

    /** The corners of a square along the UTM grid around a point, clockwise from the northwest. */
    static List<Geo.Position> gridSquare(Geo.Position middle, double halfMeters) {
        Utm.GridPoint center = Utm.fromPosition(middle.lat(), middle.lon());
        int[][] corners = {{-1, 1}, {1, 1}, {1, -1}, {-1, -1}};
        List<Geo.Position> out = new ArrayList<>();
        for (int[] c : corners) {
            double easting = center.easting() + c[0] * halfMeters;
            double northing = center.northing() + c[1] * halfMeters;
            out.add(Utm.toPosition(new Utm.GridPoint(center.zone(), easting, northing)));
        }
        return out;
    }

    /** Adds a circle, ellipse or range ring, where an ellipse carries full axes but a circle its radius. */
    private void addEllipse() {
        moveTo(event, request.points().getFirst());
        double major = request.radiusMeters();
        double minor = request.radiusMeters();
        double angle = CIRCLE_ANGLE_DEGREES;
        if (request.kind() == DrawingKind.ELLIPSE) {
            major = request.radiusMeters() * 2;
            minor = request.minorRadiusMeters() * 2;
            angle = Geo.normalizeBearing(request.angleDegrees());
        }
        addTitle(detail);
        Xml shape = detail.add("shape");
        shape.add("ellipse").attr("major", plain(major)).attr("minor", plain(minor)).attr("angle", plain(angle));
        Xml style = shape.add("link")
                .attr("uid", event.uid + ".Style")
                .attr("type", "b-x-KmlStyle")
                .attr("relation", "p-c")
                .add("Style");
        Xml line = style.add("LineStyle");
        line.add("color").text = hexArgb(stroke());
        line.add("width").text = plain(request.style().weight());
        style.add("PolyStyle").add("color").text = hexArgb(fill());
        addExtras(detail);
        addCreator();
        detail.add("archive");
        addLabels(request.style().hasLabels());
        addStroke(detail);
        addFill();
        addRemarks();
        if (request.kind() == DrawingKind.RANGE_RING) {
            detail.add("color").attr("argb", stroke());
        }
    }

    /** Adds a freehand drawing, where each stroke is a whole line event inside a link. */
    private void addFreehand() {
        addTitle(detail);
        for (List<Geo.Position> line : request.lines()) {
            CotEvent stroke = newEvent(CotEvent.newUid(), DrawingKind.LINE.cotType, event.time);
            moveTo(stroke, middleOf(line));
            addPoints(stroke.detail, line);
            addExtras(stroke.detail);
            stroke.detail.add("archive");
            stroke.detail.add("labels_on").attr("value", false);
            addTitle(stroke.detail);
            addStroke(stroke.detail);
            detail.add("link").attr("line", stroke.toXmlString());
        }
        addCreator();
        detail.add("archive");
        addLabels(false);
        detail.add("color").attr("value", stroke());
        addStroke(detail);
        addRemarks();
    }

    /** Adds a range and bearing line as its start with a true bearing and a range. */
    private void addRangeBearing() {
        Geo.Position from = request.points().getFirst();
        Geo.Position to = request.points().getLast();
        moveTo(event, from);
        addTitle(detail);
        detail.add("range").attr("value", plain(Geo.distanceMeters(from, to)));
        detail.add("bearing").attr("value", plain(Geo.bearingDegrees(from, to)));
        detail.add("inclination").attr("value", 0);
        detail.add("rangeUnits").attr("value", request.rangeUnits());
        detail.add("bearingUnits").attr("value", 0);
        detail.add("northRef").attr("value", request.northReference());
        addCreator();
        detail.add("archive");
        addLabels(request.style().hasLabels());
        detail.add("color").attr("value", stroke());
        addStroke(detail);
        addRemarks();
        detail.add("link")
                .attr("uid", creator.uid())
                .attr("production_time", CotEvent.fmtTime(event.time))
                .attr("type", GROUND_TEAM_TYPE)
                .attr("parent_callsign", creator.callsign())
                .attr("relation", "p-p");
    }

    /** Adds a route as one waypoint link per point, with no position of its own. */
    private void addRoute() {
        for (int i = 0; i < request.points().size(); i++) {
            detail.add("link")
                    .attr("uid", CotEvent.newUid())
                    .attr("callsign", waypointName(i))
                    .attr("type", "b-m-p-w")
                    .attr("point", pointText(request.points().get(i)))
                    .attr("remarks", "")
                    .attr("relation", "c");
        }
        detail.add("link_attr")
                .attr("planningmethod", "Infil")
                .attr("color", stroke())
                .attr("method", request.travelMethod())
                .attr("prefix", "CP")
                .attr("style", 0)
                .attr("type", "Vehicle")
                .attr("stroke", Math.round(request.style().weight()))
                .attr("direction", "Infil")
                .attr("routetype", "Primary")
                .attr("order", "Ascending Check Points");
        addStroke(detail);
        addRemarks();
        detail.add("__routeinfo").add("__navcues");
        detail.add("color").attr("value", stroke());
        detail.add("archive");
        addCreator();
        addTitle(detail);
        addLabels(false);
    }

    /** The given name of a route point, or ATAK's own, which is the start point and then numbered checkpoints. */
    private String waypointName(int index) {
        List<String> given = request.pointNames();
        if (index < given.size() && !given.get(index).isBlank()) {
            return given.get(index);
        }
        return index == 0 ? request.title() + " SP" : "CP" + index;
    }

    private void addTitle(Xml target) {
        target.add("contact").attr("callsign", request.title());
    }

    private static void addExtras(Xml target) {
        target.add("__shapeExtras").attr("cpvis", true).attr("editable", true);
    }

    private static void addPoints(Xml target, List<Geo.Position> points) {
        points.forEach(p -> target.add("link").attr("point", pointText(p)));
    }

    private void addCreator() {
        detail.add("creator")
                .attr("uid", creator.uid())
                .attr("callsign", creator.callsign())
                .attr("time", CotEvent.fmtTime(event.time))
                .attr("type", GROUND_TEAM_TYPE);
    }

    private void addLabels(boolean isShown) {
        detail.add("labels_on").attr("value", isShown);
    }

    private void addStroke(Xml target) {
        target.add("strokeColor").attr("value", stroke());
        target.add("strokeWeight").attr("value", plain(request.style().weight()));
        target.add("strokeStyle").attr("value", request.style().line());
    }

    private void addFill() {
        detail.add("fillColor").attr("value", fill());
    }

    private void addRemarks() {
        detail.add("remarks").text = request.remarks();
    }

    private int stroke() {
        Integer chosen = request.style().stroke();
        if (chosen != null) {
            return chosen;
        }
        return request.kind() == DrawingKind.BATTLE_POSITION ? BATTLE_POSITION_STROKE : ATAK_RED;
    }

    /** The fill, which is fully clear when none was chosen. */
    private int fill() {
        Integer chosen = request.style().fill();
        if (chosen != null) {
            return chosen;
        }
        return request.kind() == DrawingKind.BATTLE_POSITION ? BATTLE_POSITION_FILL : stroke() & RGB_MASK;
    }

    private static void moveTo(CotEvent e, Geo.Position p) {
        e.lat = p.lat();
        e.lon = p.lon();
    }

    /** The middle of the box around some points, which ATAK uses as a drawing's position. */
    private static Geo.Position middleOf(List<Geo.Position> points) {
        double south = points.stream().mapToDouble(Geo.Position::lat).min().orElseThrow();
        double north = points.stream().mapToDouble(Geo.Position::lat).max().orElseThrow();
        double west = points.stream().mapToDouble(Geo.Position::lon).min().orElseThrow();
        double east = points.stream().mapToDouble(Geo.Position::lon).max().orElseThrow();
        return new Geo.Position((south + north) / 2, (west + east) / 2);
    }

    private static String pointText(Geo.Position p) {
        return plain(p.lat()) + "," + plain(p.lon());
    }

    private static String hexArgb(int argb) {
        return String.format("%08x", argb);
    }

    /** A number without an exponent or trailing zeros. */
    private static String plain(double value) {
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }
}
