package org.jtak.api;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.jtak.cot.CotEvent;
import org.jtak.proto.TakProto;
import org.jtak.util.Geo;
import org.jtak.util.Json;
import org.jtak.util.Xml;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the web API accepts in areas, drawings, shapes and socket messages, and how it says no. */
class RequestRulesTest {
    private static final List<Double> HERE = List.of(38.0, -77.0);
    private static final int MAX_BYTES = 10_000;

    private static CotEvent event(String type, String detail) {
        CotEvent e = CotEvent.create("shape", type, 60);
        e.detail = Xml.parse("<detail>" + detail + "</detail>");
        return e;
    }

    private static String refused(Object... body) {
        return assertThrows(IllegalArgumentException.class, () -> DrawingRequest.fromJson(Json.map(body))).getMessage();
    }

    @Test
    void anAreaNeedsThreeReadablePoints() {
        assertArrayEquals(new double[] {38, -77}, InputRoutes.parsePolygon("-77 38, -76 38,-76 39")[0]);
        for (String bad : new String[] {null, "", "-77 38,-76 38", "-77 38,-76,-76 39", "-77 38,-76 38,west 39"}) {
            assertNull(InputRoutes.parsePolygon(bad), bad);
        }
    }

    @Test
    void drawingsOutsideTheLimitsSayWhatIsAllowed() {
        assertEquals("northRef must be a whole number from 0 to 2", refused("kind", "line", "points", List.of(HERE, HERE), "northRef", 3));
        assertEquals("units must be a whole number from 0 to 2", refused("kind", "line", "points", List.of(HERE, HERE), "units", -1));
        assertEquals("minutes must be at most 525600", refused("kind", "line", "points", List.of(HERE, HERE), "minutes", 525_601));
        assertEquals("name must be at most 200 characters", refused("kind", "line", "points", List.of(HERE, HERE), "name", "n".repeat(201)));
        assertEquals("names can have at most one entry per point", refused("kind", "line", "points", List.of(HERE, HERE), "names", List.of("a", "b", "c")));
        assertEquals("a freehand drawing needs lines, each a list of [lat, lon] points", refused("kind", "freehand", "lines", List.of()));
        assertEquals("each freehand line needs at least 2 points", refused("kind", "freehand", "lines", List.of(List.of(HERE))));
        assertEquals("a drawing can have at most 5000 points", refused("kind", "line", "points", Collections.nCopies(5001, HERE)));
        assertEquals(60, DrawingRequest.fromJson(Json.map("kind", "line", "points", List.of(HERE, HERE), "minutes", 60)).keep().toMinutes());
    }

    @Test
    void socketMessagesOfEveryKindAreRead() {
        byte[] bare = TakProto.encodeEvent(CotEvent.create("a", "a-f-G", 60));
        byte[] xml = CotEvent.create("b", "a-f-G", 60).toBytes();
        assertEquals("a", StreamSocketRoutes.decode(bare, MAX_BYTES).getFirst().uid);
        assertEquals("b", StreamSocketRoutes.decode(xml, MAX_BYTES).getFirst().uid);
        assertEquals(List.of(), StreamSocketRoutes.decode(new byte[0], MAX_BYTES));
        assertEquals(List.of(), StreamSocketRoutes.decode(new byte[] {(byte) 0xbf, 0}, MAX_BYTES), "a message without an event became one");
        assertEquals(List.of(), StreamSocketRoutes.decode(new byte[] {(byte) 0xff, 1, 2}, MAX_BYTES));
        assertEquals(1, StreamSocketRoutes.decode((new String(xml, StandardCharsets.UTF_8) + "<event uid='x'/>").getBytes(StandardCharsets.UTF_8), MAX_BYTES).size(),
                "a damaged event took the good one before it along");
    }

    @Test
    void sensorsWithoutUsableNumbersAreNotDrawn() {
        String good = "azimuth='10' fov='45' range='100'";
        assertEquals("rgba(255,128,0,0.50)", sensor(good + " fovRed='1' fovGreen='0.5' fovBlue='0' fovAlpha='0.5'").get("fill"));
        for (String color : List.of("fovRed='2' fovGreen='0' fovBlue='0' fovAlpha='1'", "fovRed='red' fovGreen='0' fovBlue='0' fovAlpha='1'",
                "fovRed='0' fovGreen='2' fovBlue='0' fovAlpha='1'", "fovRed='0' fovGreen='0' fovBlue='-1' fovAlpha='1'", "fovRed='0' fovGreen='0' fovBlue='0'", "")) {
            assertFalse(sensor(good + " " + color).containsKey("fill"), color);
        }
        for (String bad : List.of("azimuth='north' fov='45' range='100'", "azimuth='1' fov='0' range='100'", "azimuth='1' fov='361' range='100'", "azimuth='1' fov='45' range='0'",
                "azimuth='1' fov='45'", "azimuth='1' fov='45' range='1000001'", good + " hideFov='true'")) {
            assertNull(sensor(bad), bad);
        }
    }

    private static Map<String, Object> sensor(String attributes) {
        Map<String, Object> style = Json.map();
        PointStyle.addTo(style, event("b-m-p-s-p-loc", "<sensor " + attributes + "/>"));
        return style.containsKey("sensor") ? Json.obj(style, "sensor") : null;
    }

    @Test
    void shapesWithoutUsableSizesAreNotDrawn() {
        for (String ellipse : List.of("", "<ellipse major='0' minor='1'/>", "<ellipse major='wide' minor='1'/>", "<ellipse major='Infinity' minor='1'/>")) {
            assertNull(ShapeView.of(event("u-d-c-c", "<shape>" + ellipse + "</shape>")), ellipse);
        }
        assertNull(ShapeView.of(event("u-d-c-c", "")));
        assertTrue(ShapeView.of(event("u-d-c-c", "<shape><ellipse major='5' minor='5' angle='0'/></shape>")) != null);
    }

    @Test
    void aRouteTakesItsColorFromItsLinesWhenItHasNone() {
        String points = "<link uid='1' type='b-m-p-w' point='38,-77'/><link uid='2' type='b-m-p-c' point='39,-77'/>";
        Map<String, Object> route = ShapeView.of(event("b-m-r", points + "<link_attr method='Walking' color='-65536'/>"));
        assertEquals("Walking", route.get("method"));
        assertEquals(PointStyle.argbColor("-65536"), route.get("stroke"));
        assertEquals(new Geo.Position(38, -77), ShapeView.firstPoint(route));
        assertNull(ShapeView.firstPoint(Map.of("points", "none")));
    }

    private static String stroke(int points) {
        CotEvent e = CotEvent.create("stroke", "u-d-f", 60);
        for (int k = 0; k < points; k++) {
            e.detail.add("link").attr("point", "38." + (1000 + k) + ",-77");
        }
        return new Xml("link").attr("line", e.toXmlString()).toString();
    }

    @Test
    void freehandLinesThatCannotBeDrawnAreLeftOut() {
        Map<String, Object> view = ShapeView.of(event("u-d-f-m", stroke(3) + stroke(1) + "<link line=''/><link line='not xml'/>" + stroke(1999) + stroke(2)));
        List<Integer> sizes = new ArrayList<>();
        for (Object line : (List<?>) view.get("lines")) {
            sizes.add(((List<?>) line).size());
        }
        assertEquals(List.of(3, 2), sizes);
        assertNull(ShapeView.of(event("u-d-f-m", stroke(1))));
    }

    @Test
    void onlyWholeChatMessagesAreShown() {
        String chat = "<__chat chatroom='' senderCallsign='ANN'><chatgrp uid0='ANN-1'/></__chat>";
        assertNull(ChatRoutes.view(event("b-t-f", chat)));
        assertNull(ChatRoutes.view(event("b-t-f", "<remarks>hi</remarks>")));
        Map<String, Object> shown = ChatRoutes.view(event("b-t-f", chat + "<remarks> hi </remarks>"));
        assertEquals("", ChatRoutes.view(event("b-t-f", "<__chat chatroom='x'/><remarks>hi</remarks>")).get("senderUid"));
        assertEquals(List.of("ANN", "ANN-1", ChatRoutes.ALL, "hi"), List.of(shown.get("from"), shown.get("senderUid"), shown.get("to"), shown.get("text")));
    }

    @Test
    void drawingsWithOddNumbersAreShownAsFarAsTheyMakeSense() {
        assertEquals(null, ShapeView.firstPoint(Map.of("lines", "none")));
        assertEquals(null, ShapeView.firstPoint(Map.of("lines", List.of(List.of("none")))));
        String line = "<link point='38,-77'/><link point='39,-77'/>";
        for (String weight : List.of("0", "-2", "Infinity", "NaN", "wide")) {
            assertFalse(ShapeView.of(event("u-d-f", line + "<strokeWeight value='" + weight + "'/>")).containsKey("width"), weight);
        }
        for (String[] style : new String[][] {{"dashed", "dashed"}, {"dotted", "dotted"}, {"solid", null}}) {
            assertEquals(style[1], ShapeView.of(event("u-d-f", line + "<strokeStyle value='" + style[0] + "'/>")).get("dash"));
        }
        assertFalse(ShapeView.of(event("b-m-r", line)).containsKey("method"));
        for (String[] each : new String[][] {{"Infinity", "90"}, {"NaN", "90"}, {"100", "NaN"}, {"100", "Infinity"}, {"0", "90"}}) {
            assertNull(ShapeView.of(event("u-rb-a", "<range value='" + each[0] + "'/><bearing value='" + each[1] + "'/>")), String.join(",", each));
        }
        for (String minor : List.of("0", "-4", "Infinity", "NaN")) {
            Map<String, Object> ellipse = ShapeView.of(event("u-d-c-e", "<shape><ellipse major='10' minor='" + minor + "' angle='x'/></shape>"));
            assertEquals(List.of(5.0, 0.0), List.of(ellipse.get("minor"), ellipse.get("angle")), minor);
        }
        for (String[] each : new String[][] {{"", "line"}, {"<shape/>", "line"}, {"<shape><polyline closed='false'/></shape>", "line"},
                {"<shape><polyline closed='true'/></shape>", "polygon"}, {"<link point='38,-77'/>", "polygon"}, {"<fillColor value='-1'/>", "polygon"}}) {
            assertEquals(each[1], ShapeView.of(event("u-d-f", line + each[0])).get("kind"), each[0]);
        }
        Map<String, Object> long1 = ShapeView.of(event("u-d-f", "<link point='1,1'/>".repeat(20_000)));
        assertTrue(((List<?>) long1.get("points")).size() < 20_000, "a drawing had no limit");
    }

    @Test
    void everyEventOfABodyIsFoundOnce() {
        String one = "<event uid='1'><point/></event>";
        String two = "<event\nuid='2'/>";
        for (String body : List.of(one + two, "<events>" + one + two + "</events>", "<?xml version='1.0'?><events >\n" + one + " " + two, "<eventful/>" + one + "text" + two + "<event uid='cut'>")) {
            assertEquals(List.of(one, two), DataApiRoutes.events(body), body);
        }
        for (String none : List.of("", "<events></events>", "<event uid='cut'", "<event uid='cut'>")) {
            assertEquals(List.of(), DataApiRoutes.events(none), none);
        }
        String flood = "<event ".repeat(300_000);
        org.junit.jupiter.api.Assertions.assertTimeout(java.time.Duration.ofSeconds(5), () -> DataApiRoutes.events(flood));
    }

    @Test
    void tablesAreSafeToOpenInASpreadsheet() {
        for (String[] each : new String[][] {{"", ""}, {"plain", "plain"}, {"a,b", "\"a,b\""}, {"a\"b", "\"a\"\"b\""}, {"a\nb", "\"a\nb\""}, {"a\rb", "\"a\rb\""},
                {"=1+1", "'=1+1"}, {"+1", "'+1"}, {"-1", "'-1"}, {"@x", "'@x"}, {"\tx", "'\tx"}, {"\rx", "\"'\rx\""}}) {
            assertEquals(each[1], OpsRoutes.csv(each[0]));
        }
        assertEquals(List.of("5", "-3", "0.5", "1.0E15", "NaN", "-Infinity"), java.util.stream.DoubleStream.of(5, -3, 0.5, 1e15, Double.NaN, Double.NEGATIVE_INFINITY).mapToObj(org.jtak.util.Numbers::text).toList());
    }

    private static Map<String, Object> style(String detail) {
        Map<String, Object> style = Json.map();
        PointStyle.addTo(style, event("a-f-G", detail));
        return style;
    }

    @Test
    void labelsAndModelsShowOnlyWhatTheyName() {
        assertEquals("{\"background\":\"rgba(255,0,0,1.00)\",\"text\":\"\"}", Json.write(style("<__refpoint bgColor='-65536'/>").get("box")));
        assertEquals("{\"background\":\"\",\"text\":\"rgba(255,0,0,1.00)\"}", Json.write(style("<__refpoint fontColor='-65536'/>").get("box")));
        assertNull(style("<__refpoint/>").get("box"));
        assertNull(style("<model name=' '/>").get("model"));
        assertEquals("{\"name\":\"Tank\",\"category\":\"\",\"outline\":false}", Json.write(style("<model name='Tank'/><strokeWeight value='wide'/>").get("model")));
        assertTrue(Json.write(style("<model name='Tank' outline='true'/><strokeWeight value='2.5'/>").get("model")).contains("\"weight\":2.5"));
    }

    @Test
    void aPlaceIsInsideAnAreaWithABay() {
        // A U shape whose bay is open to the north.
        double[][] area = InputRoutes.parsePolygon("0 0,3 0,3 3,2 3,2 1,1 1,1 3,0 3");
        assertTrue(InputRoutes.inside(2, 0.5, area) && InputRoutes.inside(2, 2.5, area) && InputRoutes.inside(0.5, 1.5, area));
        assertFalse(InputRoutes.inside(2, 1.5, area) || InputRoutes.inside(2, -1, area) || InputRoutes.inside(2, 4, area) || InputRoutes.inside(4, 1, area));
    }

    @Test
    void fileNamesThatMeanAFolderAreNotUsed() {
        assertEquals(List.of("", "", "", "a_b.txt", "..."), java.util.stream.Stream.of(" ", ".", "..", "a/b.txt", "...").map(SyncRoutes::safeName).toList());
    }

    @Test
    void namesOfUploadedLogsAreUsableFileNames() {
        assertEquals(List.of("log.txt", "log.txt", "log.txt", "a_b.log"),
                java.util.stream.Stream.of("", "folder/", "..\\up\\.hidden", "in/a b.log").map(LegacyRoutes::safeName).toList());
    }
}
