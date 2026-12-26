package org.jtak.api;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jtak.cot.CotEvent;
import org.jtak.util.Geo;
import org.jtak.util.Json;
import org.jtak.util.Utm;
import org.jtak.util.Xml;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Covers drawings made on the dashboard map and how ATAK's own drawings are read back. */
class DrawingsTest {
    private static final Drawings.Creator CREATOR = new Drawings.Creator("JTAK-test", "web");
    private static final String SQUARE = "[[38.89,-77.05],[38.89,-77.04],[38.88,-77.04],[38.88,-77.05]]";
    private static final double MILLIMETER_IN_DEGREES = 1e-8;

    /** Builds a drawing and reads it back from its XML the way the map reads a drawing from ATAK. */
    private static CotEvent sent(String fields) {
        DrawingRequest request = DrawingRequest.fromJson(Json.parseObject("{" + fields + "}"));
        return CotEvent.parse(Drawings.build(request, CREATOR, Instant.now()).toXmlString());
    }

    private static Map<String, Object> shown(String fields) {
        Map<String, Object> shape = ShapeView.of(sent(fields));
        assertNotNull(shape, "the drawing did not read back as a shape");
        return shape;
    }

    private static List<String> detailNames(CotEvent e) {
        List<String> names = new ArrayList<>();
        for (Xml child : e.detail.children) {
            if (names.isEmpty() || !names.getLast().equals(child.name)) {
                names.add(child.name);
            }
        }
        return names;
    }

    @Test
    void aPolygonIsClosedOnceEvenWhenItsFirstPointIsRepeated() {
        String repeated = SQUARE.replace("]]", "],[38.89,-77.05]]");
        long corners = sent("\"kind\":\"polygon\",\"points\":" + SQUARE).detail.children.stream().filter(c -> c.name.equals("link")).count();
        assertEquals(5, corners);
        assertEquals(corners, sent("\"kind\":\"polygon\",\"points\":" + repeated).detail.children.stream().filter(c -> c.name.equals("link")).count());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "rectangle | \"points\":SQUARE | u-d-r | contact link __shapeExtras creator archive labels_on strokeColor strokeWeight "
                + "strokeStyle fillColor remarks",
        "polygon | \"points\":SQUARE | u-d-f | contact link __shapeExtras creator archive labels_on color strokeColor strokeWeight "
                + "strokeStyle fillColor remarks",
        "line | \"points\":SQUARE | u-d-f | contact link __shapeExtras creator archive labels_on color strokeColor strokeWeight "
                + "strokeStyle remarks",
        "circle | \"points\":[[38.89,-77.05]],\"radius\":492.95 | u-d-c-c | contact shape __shapeExtras creator archive labels_on "
                + "strokeColor strokeWeight strokeStyle fillColor remarks",
        "range-ring | \"points\":[[38.89,-77.05]],\"radius\":37.08 | u-r-b-c-c | contact shape __shapeExtras creator archive "
                + "labels_on strokeColor strokeWeight strokeStyle fillColor remarks color",
        "range-bearing | \"points\":[[38.89,-77.05],[38.89,-77.04]] | u-rb-a | contact range bearing inclination rangeUnits "
                + "bearingUnits northRef creator archive labels_on color strokeColor strokeWeight strokeStyle remarks link",
        "freehand | \"lines\":[SQUARE] | u-d-f-m | contact link creator archive labels_on color strokeColor strokeWeight "
                + "strokeStyle remarks",
        "route | \"points\":SQUARE | b-m-r | link link_attr strokeColor strokeWeight strokeStyle remarks __routeinfo color archive "
                + "creator contact labels_on",
    })
    void keepsTheElementOrderAtakUses(String kind, String fields, String type, String names) {
        CotEvent e = sent("\"kind\":\"" + kind + "\"," + fields.replace("SQUARE", SQUARE));
        assertEquals(type, e.type);
        assertEquals("h-e", e.how);
        assertEquals(List.of(names.split(" ")), detailNames(e));
        assertEquals(kind, ShapeView.of(e).get("kind"));
    }

    @Test
    void aPolygonClosesOnItsFirstPointAndKeepsItsStyle() {
        Map<String, Object> shape = shown("\"kind\":\"polygon\",\"points\":[[38.89,-77.05],[38.89,-77.04],[38.88,-77.04]],"
                + "\"stroke\":-16776961,\"fill\":-1778384641,\"weight\":4,\"style\":\"dashed\",\"labels\":true");
        List<?> points = (List<?>) shape.get("points");
        assertEquals(4, points.size());
        assertEquals(points.getFirst(), points.getLast());
        assertEquals("rgba(0,0,255,1.00)", shape.get("stroke"));
        assertEquals("rgba(0,0,255,0.59)", shape.get("fill"));
        assertEquals(4.0, shape.get("width"));
        assertEquals("dashed", shape.get("dash"));
        assertEquals(true, shape.get("labels"));
    }

    @Test
    void anEllipseKeepsItsRadiiAndACompassAngle() {
        String fields = "\"kind\":\"ellipse\",\"points\":[[38.89,-77.05]],\"radius\":75.684,\"minor\":40.2285,\"angle\":-90.294";
        Xml ellipse = sent(fields).detail.child("shape").child("ellipse");
        assertEquals("151.368", ellipse.attr("major"), "ATAK writes the full axis of an ellipse");
        Map<String, Object> shape = shown(fields);
        assertEquals(75.684, shape.get("radius"));
        assertEquals(40.2285, shape.get("minor"));
        assertEquals(269.706, Json.dbl(shape, "angle", 0), 1e-9);
    }

    @Test
    void aRouteNamesThePointsLeftUnnamed() {
        Map<String, Object> shape = shown("\"kind\":\"route\",\"name\":\"Route 1\",\"names\":[\"\",\"\",\"VDO\"],"
                + "\"points\":[[38.89,-77.05],[38.89,-77.04],[38.88,-77.04]]");
        assertEquals(List.of("Route 1 SP", "CP1", "VDO"), shape.get("names"));
        assertEquals(new Geo.Position(38.89, -77.05), ShapeView.firstPoint(shape));
    }

    @Test
    void aFreehandDrawingKeepsEachStroke() {
        Map<String, Object> shape = shown("\"kind\":\"freehand\",\"stroke\":-16711936,"
                + "\"lines\":[[[38.89,-77.05],[38.89,-77.04]],[[38.88,-77.04],[38.88,-77.05]]]");
        assertEquals(2, ((List<?>) shape.get("lines")).size());
        assertEquals("rgba(0,255,0,1.00)", shape.get("stroke"));
        assertEquals(new Geo.Position(38.89, -77.05), ShapeView.firstPoint(shape));
    }

    @Test
    void aRangeAndBearingLineEndsWhereItWasDrawn() {
        Map<String, Object> shape = shown("\"kind\":\"range-bearing\",\"northRef\":1,\"units\":1,"
                + "\"points\":[[38.8890549,-77.0368314],[38.8885549,-77.0354314]]");
        List<?> end = (List<?>) ((List<?>) shape.get("points")).getLast();
        assertEquals(38.8885549, (Double) end.getFirst(), MILLIMETER_IN_DEGREES);
        assertEquals(-77.0354314, (Double) end.getLast(), MILLIMETER_IN_DEGREES);
        assertEquals("magnetic", shape.get("northRef"));
        assertEquals("metric", shape.get("units"));
        double turned = Geo.normalizeBearing(Json.dbl(shape, "shownBearing", 0) - Json.dbl(shape, "bearing", 0));
        assertEquals(11, Math.round(turned), "magnetic north lies about 11 degrees west in Washington");
        Map<String, Object> onTheGrid = shown("\"kind\":\"range-bearing\",\"northRef\":2,\"units\":1,"
                + "\"points\":[[38.8890549,-77.0368314],[38.8885549,-77.0354314]]");
        assertEquals("grid", onTheGrid.get("northRef"));
        double convergence = Json.dbl(onTheGrid, "bearing", 0) - Json.dbl(onTheGrid, "shownBearing", 0);
        assertEquals(Utm.gridConvergence(38.8890549, -77.0368314), convergence, 1e-9);
        assertEquals(-1.28, convergence, 0.01, "grid north lies about 1.3 degrees west of true north in Washington");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "\"kind\":\"triangle\" | unknown drawing kind",
        "\"kind\":\"rectangle\",\"points\":[[1,1]] | exactly 4 points",
        "\"kind\":\"line\",\"points\":[[1,1]] | at least 2 points",
        "\"kind\":\"circle\",\"points\":[] | exactly 1 point ",
        "\"kind\":\"circle\",\"points\":[[1,1]] | radius must be",
        "\"kind\":\"circle\",\"points\":[[91,1]],\"radius\":10 | latitude from -90 to 90",
        "\"kind\":\"circle\",\"points\":[[1,\"x\"]],\"radius\":10 | every point must be",
        "\"kind\":\"circle\",\"points\":[[1,1]],\"radius\":10,\"style\":\"wavy\" | style must be",
        "\"kind\":\"circle\",\"points\":[[1,1]],\"radius\":10,\"stroke\":4294901760 | stroke must be",
        "\"kind\":\"circle\",\"points\":[[1,1]],\"radius\":10,\"weight\":11 | weight must be from 1 to 10",
        "\"kind\":\"circle\",\"points\":[[1,1]],\"radius\":10,\"uid\":\"a b\" | uid must have",
        "\"kind\":\"circle\",\"points\":[[1,1]],\"radius\":10,\"minutes\":525601 | minutes must be at most",
        "\"kind\":\"range-bearing\",\"points\":[[1,1],[1,1]] | two different points",
        "\"kind\":\"freehand\",\"lines\":[[[1,1]]] | freehand line needs",
        "\"kind\":\"freehand\",\"lines\":[] | needs lines",
        "\"kind\":\"freehand\",\"lines\":7 | needs lines",
        "\"kind\":\"line\",\"points\":7 | at least 2 points",
        "\"kind\":\"line\",\"points\":[7,7] | every point must be",
        "\"kind\":\"line\",\"points\":[[1,1,1],[1,1]] | every point must be",
        "\"kind\":\"line\",\"points\":[[\"1\",1],[1,1]] | every point must be",
        "\"kind\":\"circle\",\"points\":[[1,1],[2,2]],\"radius\":10 | exactly 1 point ",
        "\"kind\":\"circle\",\"points\":[[1,1]],\"radius\":0 | radius must be",
        "\"kind\":\"circle\",\"points\":[[1,1]],\"radius\":1e12 | radius must be",
        "\"kind\":\"circle\",\"points\":[[1,1]],\"radius\":10,\"weight\":0.5 | weight must be from 1 to 10",
        "\"kind\":\"circle\",\"points\":[[1,1]],\"radius\":10,\"stroke\":1.5 | stroke must be",
        "\"kind\":\"circle\",\"points\":[[1,1]],\"radius\":10,\"stroke\":-2147483649 | stroke must be",
        "\"kind\":\"circle\",\"points\":[[1,1]],\"radius\":10,\"fill\":\"red\" | fill must be",
        "\"kind\":\"bpha\",\"points\":[[1,1],[1,2]] | four corners",
    })
    void aBadRequestSaysWhatToSend(String fields, String expected) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> sent(fields));
        assertTrue(e.getMessage().contains(expected.strip()), e.getMessage());
    }

    @Test
    void readsShapesThatAreNotOurs() {
        CotEvent area = event("u-d-f", "<link point='38.9,-77.0'/><link point='38.95,-77.0'/><link point='38.95,-77.05'/>"
                + "<fillColor value='1728053247'/>");
        assertEquals("polygon", ShapeView.of(area).get("kind"));
        CotEvent styled = event("u-d-c-c", "<shape><ellipse major='250' minor='250' angle='360'/><link><Style><LineStyle>"
                + "<color>96ff0000</color></LineStyle></Style></link></shape>");
        assertEquals("rgba(255,0,0,0.59)", ShapeView.of(styled).get("stroke"));
        assertNull(ShapeView.of(event("u-d-f", "<link point='999,-77'/><link point='nonsense'/>")));
        assertNull(ShapeView.of(event("u-rb-a", "<range value='-1'/><bearing value='90'/>")));
        assertNull(ShapeView.of(event("u-d-f-m", "<link line='not xml'/><link/>")));
        assertNull(ShapeView.of(event("a-f-G", "<contact callsign='x'/>")));
    }

    private static CotEvent event(String type, String detail) {
        return CotEvent.parse("<event uid='e1' type='" + type + "'><point lat='38.9' lon='-77'/><detail>" + detail + "</detail></event>");
    }

    @Test
    void aBattlePositionIsACenterOrFourCorners() {
        for (String points : List.of("[[38.89,-77.05]]", SQUARE)) {
            assertNotNull(shown("\"kind\":\"bpha\",\"points\":" + points), points);
        }
    }
}
