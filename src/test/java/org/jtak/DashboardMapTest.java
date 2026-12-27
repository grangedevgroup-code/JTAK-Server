package org.jtak;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/** The situation map, used with the mouse, the keyboard and its forms the way a person uses it. */
class DashboardMapTest extends BrowserTest {
    private static final String PANEL = ".drop-panel";
    private static final String CANVAS = "document.querySelector('canvas.map-canvas')";
    private static final double LAT = 47.04;
    private static final double LON = -122.9;

    @TempDir
    Path dir;

    private void map() throws Exception {
        signIn(ADMIN);
        browser.run("Object.keys(localStorage).filter((k) => k.startsWith('jtak-')).forEach((k) => localStorage.removeItem(k))");
        open("map");
        browser.untilTrue("!!" + CANVAS);
    }

    /** Moves the map over a place, so the middle of the map is that place. */
    private void goTo(double lat, double lon) throws Exception {
        browser.run("if (document.querySelector('" + PANEL + " input[aria-label=Position]') === null || document.querySelector('" + PANEL + "').hidden) test.button('Go to coordinates').click()");
        browser.type(PANEL + " input[aria-label=Position]", lat + ", " + lon);
        browser.click("Go");
        browser.untilTrue("document.querySelector('" + PANEL + "').hidden");
        browser.run("new Promise((drawn) => requestAnimationFrame(drawn))");
    }

    private void mouse(String type, int right, int down, Object... more) throws Exception {
        Map<?, ?> middle = (Map<?, ?>) browser.run("(() => { const r = " + CANVAS + ".getBoundingClientRect(); return { x: r.left + r.width / 2, y: r.top + r.height / 2 }; })()");
        List<Object> all = new java.util.ArrayList<>(List.of("type", type, "x", ((Number) middle.get("x")).doubleValue() + right, "y", ((Number) middle.get("y")).doubleValue() + down));
        all.addAll(List.of(more));
        browser.call("Input.dispatchMouseEvent", all.toArray());
    }

    private void tap(int right, int down) throws Exception {
        mouse("mouseMoved", right, down);
        mouse("mousePressed", right, down, "button", "left", "clickCount", 1);
        mouse("mouseReleased", right, down, "button", "left", "clickCount", 1);
    }

    private void drag(int right, int down, int toRight, int toDown) throws Exception {
        mouse("mousePressed", right, down, "button", "left", "clickCount", 1);
        mouse("mouseMoved", (right + toRight) / 2, (down + toDown) / 2, "button", "left", "buttons", 1);
        mouse("mouseMoved", toRight, toDown, "button", "left", "buttons", 1);
        mouse("mouseReleased", toRight, toDown, "button", "left", "clickCount", 1);
    }

    private void key(String name) throws Exception {
        browser.call("Input.dispatchKeyEvent", "type", "rawKeyDown", "key", name, "code", name, "windowsVirtualKeyCode", Map.of("Escape", 27, "Enter", 13, "Backspace", 8).get(name));
        browser.call("Input.dispatchKeyEvent", "type", "keyUp", "key", name, "code", name);
    }

    private void field(String label, Object value) throws Exception {
        String found = "test.field(" + Json.write(label) + ", document.querySelector('" + PANEL + "'))";
        browser.untilTrue("!!" + found);
        browser.run("test.enter(" + found + ", " + Json.write(value) + ")");
    }

    private List<Map<String, Object>> items() throws Exception {
        return Json.objects(Json.parseObject("{\"items\":" + live.get(ADMIN, "/api/map") + "}"), "items");
    }

    private Map<String, Object> onMap(String name) throws Exception {
        live.until(ADMIN, "/api/map", "\"" + name + "\"");
        return items().stream().filter(item -> name.equals(item.get("callsign"))).findFirst().orElseThrow();
    }

    private void palette(String id) throws Exception {
        browser.click("Add marker");
        switchPalette(id);
    }

    private void switchPalette(String id) throws Exception {
        browser.untilTrue("!!document.querySelector('" + PANEL + " select[aria-label=Palette]')");
        browser.run("test.enter(document.querySelector('" + PANEL + " select[aria-label=Palette]'), " + Json.write(id) + ")");
    }

    private void place(String name) throws Exception {
        browser.shows(".map-hint", "Select a spot on the map");
        tap(0, 0);
        field("Name", name);
        browser.click("Place marker");
        browser.untilTrue("document.querySelector('.map-selected')?.innerText.includes(" + Json.write(name) + ")");
    }

    @Test
    void aPointOfEachPaletteIsPlaced() throws Exception {
        map();
        browser.click("Go to coordinates");
        browser.type(PANEL + " input[aria-label=Position]", "nowhere");
        browser.click("Go");
        refused("400", "/api/goto", "");
        goTo(LAT, LON);
        palette("markers");
        browser.run("test.enter(document.querySelector('select[aria-label=Subtype]'), 'G-E-V-A-T')");
        browser.click("Hostile");
        place("Tank 1");
        assertEquals("a-h-G-E-V-A-T", onMap("Tank 1").get("type"));
        assertEquals(LAT, ((Number) onMap("Tank 1").get("lat")).doubleValue(), 0.001);
        assertEquals(LON, ((Number) onMap("Tank 1").get("lon")).doubleValue(), 0.001);
        palette("mission");
        browser.click("Waypoint");
        place("Way 1");
        palette("mission");
        browser.click("BP/HA");
        tap(20, 20);
        field("Name", "Battle 1");
        browser.click("Send");
        assertEquals("bpha", Json.bool(Json.obj(onMap("Battle 1"), "shape"), "bpha", false) ? "bpha" : onMap("Battle 1").toString());
        palette("spot");
        browser.click("Red");
        place("Spot 1");
        palette("spot");
        browser.click("Label");
        place("Text 1");
        palette("vehicles");
        browser.run("test.enter(document.querySelector('select[aria-label=\"Vehicle group\"]'), [...document.querySelector('select[aria-label=\"Vehicle group\"]').options].at(-1).value)");
        browser.click("Outline only");
        browser.run("document.querySelector('" + PANEL + " .point-grid button').click()");
        tap(0, 0);
        field("Heading", 90);
        field("Name", "Truck 1");
        browser.click("Place marker");
        assertEquals("u-d-v-m", onMap("Truck 1").get("type"));
        palette("reference");
        browser.click("Place reference point");
        browser.shows(PANEL, "Set a prefix and an index first");
        browser.type(PANEL + " input[aria-label='Name prefix']", "RP");
        browser.type(PANEL + " input[aria-label=Index]", "7");
        browser.click("Place reference point");
        browser.untilTrue("!document.querySelector('.map-hint').hidden");
        tap(-30, 10);
        browser.untilTrue("test.field('Name', document.querySelector('" + PANEL + "'))?.value === 'RP 7'");
        browser.click("Back");
        browser.untilTrue("!!document.querySelector('" + PANEL + " select[aria-label=Palette]')");
        browser.click("Place reference point");
        browser.untilTrue("!document.querySelector('.map-hint').hidden");
        tap(-30, 10);
        browser.click("Place marker");
        onMap("RP 7");
        palette("reference");
        assertEquals("8", browser.run("document.querySelector('" + PANEL + " input[aria-label=Index]').value"));
        browser.click("Close");
    }

    @Test
    void anIconSetIsUploadedAndUsed() throws Exception {
        map();
        goTo(LAT, LON);
        palette("upload");
        browser.choose(PANEL + " input[type=file]", Files.writeString(dir.resolve("broken.zip"), "not a zip"));
        browser.click("Upload");
        refused("400", "/Marti/api/iconset", "");
        byte[] set = MapPointsTest.zip(Map.of("My Set/iconset.xml", "<iconset uid='harbor-1' name='Harbor' version='1'><icon name='Crane.png' type2525b='a-f-G-E-V'/></iconset>",
                "My Set/Crane.png", "picture", "My Set/Boats/Tug.png", "picture"));
        browser.choose(PANEL + " input[type=file]", Files.write(dir.resolve("harbor.zip"), set));
        browser.click("Upload");
        browser.untilTrue("document.querySelector('select[aria-label=Palette]').selectedOptions[0].innerText === 'Harbor'");
        browser.run("test.enter(document.querySelector('select[aria-label=Group]'), [...document.querySelector('select[aria-label=Group]').options].at(-1).value)");
        browser.type("input[aria-label='Search icons']", "zzz");
        browser.shows(PANEL, "No icons match.");
        browser.type("input[aria-label='Search icons']", "tug");
        browser.click("Tug");
        place("Tug 1");
        assertTrue(onMap("Tug 1").toString().contains("harbor-1/"), onMap("Tug 1").toString());
    }

    @Test
    void iconsOutsideAnyFolderAreUngrouped() throws Exception {
        byte[] picture = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");
        java.io.ByteArrayOutputStream set = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(set)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("iconset.xml"));
            zip.write("<iconset uid='quay-1' name='Quay' version='1'/>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.putNextEntry(new java.util.zip.ZipEntry("Anchor.png"));
            zip.write(picture);
        }
        map();
        goTo(LAT, LON);
        palette("upload");
        browser.choose(PANEL + " input[type=file]", Files.write(dir.resolve("quay.zip"), set.toByteArray()));
        browser.click("Upload");
        browser.untilTrue("document.querySelector('select[aria-label=Group]')?.selectedOptions[0].innerText === 'Ungrouped'");
        browser.untilTrue("document.querySelector('.icon-choice[title=Anchor] img')?.naturalWidth === 1");
        browser.click("Anchor");
        place("Anchor 1");
        assertTrue(onMap("Anchor 1").toString().contains("quay-1/"), onMap("Anchor 1").toString());
    }

    private void draw(String menu, String kind, String name, int[]... taps) throws Exception {
        browser.click(menu);
        if (!kind.isEmpty()) {
            browser.click(kind);
        }
        browser.untilTrue("!document.querySelector('.map-hint').hidden");
        for (int[] at : taps) {
            tap(at[0], at[1]);
        }
        String finish = "test.button('Finish', document.querySelector('.map-hint'))";
        if (Boolean.TRUE.equals(browser.run("!!" + finish))) {
            browser.run(finish + ".click()");
        }
        field("Name", name);
        browser.click("Send");
        browser.untilTrue("document.querySelector('.map-selected')?.innerText.includes(" + Json.write(name) + ")");
    }

    @Test
    void everyKindOfDrawingIsMadeAndChanged() throws Exception {
        map();
        goTo(LAT + 1, LON);
        draw("Draw", "Rectangle", "Yard", new int[] {-60, -40}, new int[] {60, 40});
        draw("Draw", "Polygon", "Field", new int[] {-50, 0}, new int[] {0, -50}, new int[] {50, 0});
        draw("Draw", "Line", "Wire", new int[] {-50, 10}, new int[] {50, 10});
        draw("Draw", "Circle", "Pond", new int[] {0, 0}, new int[] {30, 0});
        draw("Draw", "Ellipse", "Lake", new int[] {0, 0}, new int[] {60, 0}, new int[] {0, 20});
        draw("Range and bearing", "Range ring", "Ring", new int[] {0, 0}, new int[] {45, 0});
        draw("Range and bearing", "Range and bearing line", "Sight", new int[] {-20, 0}, new int[] {45, 30});
        draw("Route", "", "Way home", new int[] {-70, 0}, new int[] {0, 30}, new int[] {70, 0});
        browser.click("Draw");
        browser.click("Freehand");
        drag(-40, -40, 40, 40);
        drag(-40, 40, 40, -40);
        browser.click("Undo");
        browser.click("Finish");
        field("Name", "Scribble");
        field("Line style", "dashed");
        browser.click("Send");
        assertEquals("freehand", Json.obj(onMap("Scribble"), "shape").get("kind"));
        assertEquals("rectangle circle route", Json.obj(onMap("Yard"), "shape").get("kind") + " " + Json.obj(onMap("Pond"), "shape").get("kind") + " " + Json.obj(onMap("Way home"), "shape").get("kind"));
        markersTab();
        for (String name : List.of("Yard", "Pond", "Way home", "Sight", "Scribble", "Lake")) {
            pick(name);
            browser.click("Edit");
            field("Name", name + " 2");
            field("Remarks", "seen twice");
            browser.click("Save");
            assertEquals("seen twice", onMap(name + " 2").get("remarks"));
        }
    }

    // The tab's name holds how many markers there are, which other tests change.
    private void markersTab() throws Exception {
        browser.run("[...document.querySelectorAll('.map-tabs button')].at(-1).click()");
    }

    private void pick(String name) throws Exception {
        String row = "[...document.querySelectorAll('.map-row')].find((r) => r.querySelector('b').innerText === " + Json.write(name) + ")";
        browser.untilTrue("!!" + row);
        browser.run(row + ".click()");
        browser.untilTrue("document.querySelector('.map-selected')?.innerText.includes(" + Json.write(name) + ")");
    }

    @Test
    void aDrawingIsStoppedWithTheKeyboard() throws Exception {
        map();
        goTo(LAT, LON + 1);
        browser.click("Draw");
        browser.click("Polygon");
        tap(-40, 0);
        tap(0, -40);
        tap(40, 0);
        key("Backspace");
        browser.untilTrue("test.button('Finish') === undefined");
        tap(40, 0);
        key("Enter");
        browser.shows(PANEL, "New Polygon");
        browser.click("Cancel");
        browser.untilTrue("document.querySelector('" + PANEL + "').hidden");
        browser.click("Route");
        browser.untilTrue("!document.querySelector('.map-hint').hidden");
        key("Escape");
        browser.untilTrue("document.querySelector('.map-hint').hidden");
        browser.click("Draw");
        browser.click("Draw");
        browser.untilTrue("document.querySelector('" + PANEL + "').hidden");
    }

    private void report(ServerTest.TakClient device, String uid, String callsign, String type, double lat, double lon, String more) throws Exception {
        String now = java.time.Instant.now().toString();
        device.send("<event version='2.0' uid='" + uid + "' type='" + type + "' how='m-g' time='" + now + "' start='" + now + "' stale='" + java.time.Instant.now().plusSeconds(600) + "'><point lat='" + lat + "' lon='" + lon
                + "' hae='50' ce='5' le='5'/><detail><contact callsign='" + callsign + "'" + (type.startsWith("a-f") ? " endpoint='*:-1:stcp'" : "") + "/>" + more + "</detail></event>");
        live.until(ADMIN, "/api/map", callsign);
    }

    @Test
    void unitsAreFoundFollowedAndRemoved() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "UNIT-1", "Uniform")) {
            for (int k = 0; k < 4; k++) {
                report(device, "UNIT-1", "Uniform", "a-f-G-U-C", LAT + 2 + k / 1000.0, LON, "<__group name='Cyan' role='Team Lead'/><track speed='12' course='45'/>");
            }
            report(device, "UNIT-2", "Victor", "a-h-A", LAT + 2.01, LON, "<track speed='90' course='270'/>");
            report(device, "SOS-9", "Whiskey-Alert", "b-a-o-tbl", LAT + 2.02, LON, "<emergency type='911 Alert'>Whiskey</emergency>");
            map();
            browser.shows(".map-count", "on the map");
            pick("Uniform");
            browser.shows(".map-selected", "43.2 km/h, 45°");
            browser.shows(".map-selected", "Cyan / Team Lead");
            browser.click("Show track, last 6 hours");
            browser.click("Hide track");
            pick("Victor");
            browser.click("Repeat");
            browser.shows(".map-selected", "Sent to every device that connects");
            browser.click("Stop repeating");
            browser.shows(".map-selected", "No longer repeated.");
            browser.click("Tracks, last hour");
            browser.untilTrue("test.button('Tracks, last hour').getAttribute('aria-pressed') === 'true'");
            browser.click("Tracks, last hour");
            browser.saysYes = false;
            browser.click("Delete");
            browser.saysYes = true;
            browser.click("Delete");
            browser.untilTrue("![...document.querySelectorAll('.map-row b')].some((b) => b.innerText === 'Victor')");
            live.get(ADMIN, "/api/map", "!Victor");
            browser.type("input[aria-label='Filter the list']", "nothing like this");
            browser.shows(".map-list", "Nothing matches the filter.");
            browser.type("input[aria-label='Filter the list']", "cyan");
            browser.shows(".map-list", "Uniform");
            pick("Uniform");
            browser.click("Message");
            browser.untilTrue("location.hash.startsWith('#/chat/UNIT-1')");
        }
    }

    private String view() throws Exception {
        return String.valueOf(browser.run("document.querySelector('.map-scale').innerText + document.querySelector('.map-readout').innerText"));
    }

    @Test
    void theMapIsMovedZoomedAndStyled() throws Exception {
        map();
        goTo(LAT, LON);
        String before = view();
        browser.click("Zoom in");
        Browser.until(() -> !before.equals(view()), "the map did not zoom in");
        String closer = view();
        browser.click("Zoom out");
        drag(0, 0, 120, 60);
        browser.run("window.dispatchEvent(new Event('resize'))");
        mouse("mouseWheel", 0, 0, "deltaX", 0, "deltaY", -240);
        mouse("mouseWheel", 0, 0, "deltaX", 0, "deltaY", 240);
        mouse("mousePressed", 10, 10, "button", "left", "clickCount", 2);
        mouse("mouseReleased", 10, 10, "button", "left", "clickCount", 2);
        Browser.until(() -> !closer.equals(view()), "the map did not move");
        live.expect(200, ADMIN, "POST", "/Marti/api/maplayers", Json.write(Json.map("name", "Second", "url", tileAddress().replace("/{z}", "/second/{z}"), "enabled", true)));
        open("chat");
        open("map");
        browser.click("Base map and symbols");
        browser.click("Second");
        assertTrue(String.valueOf(browser.run("localStorage.getItem('jtak-basemap')")).startsWith("layer"), "the second layer was not kept");
        browser.click("MIL-STD-2525 symbols");
        assertEquals("simple", browser.run("localStorage.getItem('jtak-map-symbols')"));
        browser.click("MIL-STD-2525 symbols");
        browser.click("Show users as 2525 symbols");
        assertEquals("off", browser.run("localStorage.getItem('jtak-users-as-symbols')"));
        browser.click("Custom");
        assertEquals("custom", browser.run("localStorage.getItem('jtak-basemap')"));
        browser.click("Close");
        browser.click("Show all");
        browser.run("document.querySelector('.themetoggle').click()");
        browser.run("document.querySelector('.themetoggle').click()");
    }

    @Test
    void onANarrowScreenTheDetailsOpenOverTheMap() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "UNIT-5", "Xray")) {
            report(device, "UNIT-5", "Xray", "a-f-G-U-C", LAT + 3, LON, "");
            browser.call("Emulation.setDeviceMetricsOverride", "width", 390, "height", 800, "deviceScaleFactor", 2, "mobile", true);
            try {
                map();
                String row = "[...document.querySelectorAll('.map-row')].find((r) => r.querySelector('b').innerText === 'Xray')";
                browser.untilTrue("!!" + row);
                browser.run(row + ".click()");
                browser.shows(PANEL, "Selected");
                browser.shows(PANEL, "Xray");
                assertEquals(true, browser.run("document.querySelector('.map-selected').hidden"));
            } finally {
                browser.call("Emulation.clearDeviceMetricsOverride");
            }
            browser.shows(".map-selected", "Xray");
        }
    }

    @Test
    void theIconSetChosenLastOpensAgainAfterAReload() throws Exception {
        byte[] set = MapPointsTest.zip(Map.of("Last/iconset.xml", "<iconset uid='last-1' name='Last used' version='1'><icon name='Crane.png' type2525b='a-f-G-E-V'/></iconset>",
                "Last/Crane.png", "picture"));
        assertEquals(200, live.send(ADMIN, "POST", "/Marti/api/iconset", set).statusCode());
        String chosen = "document.querySelector('" + PANEL + " select[aria-label=Palette]')?.selectedOptions[0].innerText";
        map();
        browser.click("Add marker");
        browser.untilTrue("[...document.querySelectorAll('" + PANEL + " select[aria-label=Palette] option')].some((o) => o.innerText === 'Last used')");
        switchPalette("set:last-1");
        assertEquals("Last used", browser.run(chosen));
        browser.open(address());
        open("map");
        browser.click("Add marker");
        browser.untilTrue(chosen + " === 'Last used' && !!test.button('Crane')");
    }

    /** The icon sets arrive after the panel is open, which must leave the chosen palette and file alone. */
    @Test
    void whatWasChosenWhileTheIconSetsLoadStaysChosen() throws Exception {
        signIn(ADMIN);
        browser.run("""
                {
                  const real = window.fetch;
                  window.held = [];
                  window.fetch = (address, options) =>
                    address === "/api/iconsets" ? new Promise((answer) => held.push(() => answer(Response.json([{ uid: "late-1", name: "Late" }])))) : real(address, options);
                }
                """);
        open("map");
        palette("upload");
        browser.untilTrue("held.length > 0");
        browser.choose(PANEL + " input[type=file]", Files.writeString(dir.resolve("chosen.zip"), "chosen before the list arrived"));
        browser.run("held.forEach((answer) => answer()); null");
        browser.untilTrue("[...document.querySelector('select[aria-label=Palette]').options].some((option) => option.innerText === 'Late')");
        assertEquals("upload", browser.run("document.querySelector('select[aria-label=Palette]').value"));
        assertEquals("chosen.zip", browser.run("document.querySelector('" + PANEL + " input[type=file]').files[0]?.name"));
    }

    @Test
    void aPhoneSendsItsPosition() throws Exception {
        signIn(ADMIN);
        browser.call("Browser.grantPermissions", "permissions", List.of("geolocation"));
        browser.call("Emulation.setGeolocationOverride", "latitude", LAT, "longitude", LON, "accuracy", 8);
        browser.open(address() + "locate");
        browser.untilTrue("getComputedStyle(document.querySelector('main')).maxWidth === '420px' && getComputedStyle(document.querySelector('#send')).minHeight === '44px'");
        browser.type("#name", "Yankee");
        browser.type("#remarks", "at the gate");
        browser.untilTrue("!document.querySelector('#send').disabled");
        browser.clickOn("#send");
        browser.shows("#status", "Accuracy about 8 m.");
        live.until(ADMIN, "/api/map", "Yankee");
        browser.call("Emulation.setGeolocationOverride");
        browser.clickOn("#send");
        browser.shows("#status", "Location not available");
        browser.call("Emulation.setGeolocationOverride", "latitude", LAT, "longitude", LON, "accuracy", 8);
        live.server.changeConfig(c -> c.allowAnonymous = false);
        browser.call("Network.clearBrowserCookies");
        browser.untilTrue("!document.querySelector('#send').disabled");
        browser.clickOn("#send");
        browser.shows("#status", "Sign in to the dashboard first");
        expected("401", "/locate/api");
        live.server.changeConfig(c -> c.allowAnonymous = true);
    }

    /** On a slow connection the page is there before its script, and a tap would do nothing without a word. */
    @Test
    void aPositionCannotBeSentBeforeThePageIsReady() throws Exception {
        browser.call("Network.setBlockedURLs", "urls", List.of("*/web/locate.js"));
        try {
            browser.open(address() + "locate");
            browser.untilTrue("document.readyState === 'complete' && document.querySelector('#send')?.disabled === true");
        } finally {
            browser.call("Network.setBlockedURLs", "urls", List.of());
        }
        browser.problems.removeIf(problem -> problem.contains("/web/locate.js"));
        browser.reload();
        browser.untilTrue("document.querySelector('#send')?.disabled === false");
    }

    private String scale() throws Exception {
        return String.valueOf(browser.run("document.querySelector('.map-scale').innerText"));
    }

    // Touches the map at places counted from its middle, or lifts all fingers when there are none.
    private void touch(String type, int[]... fingers) throws Exception {
        Map<?, ?> middle = (Map<?, ?>) browser.run("(() => { const r = " + CANVAS + ".getBoundingClientRect(); return { x: r.left + r.width / 2, y: r.top + r.height / 2 }; })()");
        List<Object> points = new java.util.ArrayList<>();
        for (int k = 0; k < fingers.length; k++) {
            points.add(Json.map("id", k, "x", ((Number) middle.get("x")).doubleValue() + fingers[k][0], "y", ((Number) middle.get("y")).doubleValue() + fingers[k][1]));
        }
        browser.call("Input.dispatchTouchEvent", "type", type, "touchPoints", points);
    }

    // Presses a button with the mouse, because the browser fills the screen only for a person.
    private void press(String name) throws Exception {
        browser.untilTrue("!!test.button(" + Json.write(name) + ")");
        Map<?, ?> middle = (Map<?, ?>) browser.run("(() => { const r = test.button(" + Json.write(name) + ").getBoundingClientRect(); return { x: r.left + r.width / 2, y: r.top + r.height / 2 }; })()");
        for (String type : List.of("mousePressed", "mouseReleased")) {
            browser.call("Input.dispatchMouseEvent", "type", type, "x", middle.get("x"), "y", middle.get("y"), "button", "left", "clickCount", 1);
        }
    }

    private static int[] at(int right, int down) {
        return new int[] {right, down};
    }

    @Test
    void twoFingersZoomTheMap() throws Exception {
        browser.call("Emulation.setTouchEmulationEnabled", "enabled", true, "maxTouchPoints", 2);
        try {
            map();
            goTo(LAT, LON);
            String before = scale();
            touch("touchStart", at(-40, 0));
            touch("touchStart", at(-40, 0), at(40, 0));
            touch("touchMove", at(-60, 0), at(60, 0));
            touch("touchMove", at(-90, 0), at(90, 0));
            touch("touchEnd");
            Browser.until(() -> !before.equals(scale()), "two fingers moving apart did not zoom in");
            touch("touchStart", at(-90, 0));
            touch("touchStart", at(-90, 0), at(90, 0));
            touch("touchMove", at(-60, 0), at(60, 0));
            touch("touchMove", at(-40, 0), at(40, 0));
            touch("touchEnd", at(-40, 0));
            touch("touchMove", at(-30, 0));
            touch("touchEnd");
            Browser.until(() -> before.equals(scale()), "two fingers moving together did not zoom out again");
            browser.click("Draw");
            browser.click("Freehand");
            touch("touchStart", at(-40, -40));
            touch("touchMove", at(-10, -40));
            touch("touchMove", at(20, -40));
            touch("touchEnd");
            touch("touchStart", at(-40, 40));
            touch("touchMove", at(-20, 40));
            touch("touchStart", at(-20, 40), at(60, 40));
            touch("touchEnd");
            tap(80, 80);
            browser.click("Finish");
            field("Name", "Two strokes");
            browser.click("Send");
            assertEquals(2, ((List<?>) Json.obj(onMap("Two strokes"), "shape").get("lines")).size(), "a tap makes no line, and a second finger ends one");
        } finally {
            browser.call("Emulation.setTouchEmulationEnabled", "enabled", false);
        }
    }

    @Test
    void doubleClicksZoomOnlyWhenNothingIsDrawn() throws Exception {
        map();
        goTo(LAT, LON);
        String before = scale();
        browser.run(CANVAS + ".dispatchEvent(new MouseEvent('dblclick', { clientX: 300, clientY: 300, bubbles: true }))");
        Browser.until(() -> !before.equals(scale()), "a double click did not zoom in");
        browser.run(CANVAS + ".dispatchEvent(new MouseEvent('dblclick', { clientX: 300, clientY: 300, bubbles: true, shiftKey: true }))");
        Browser.until(() -> before.equals(scale()), "a double click with Shift did not zoom out");
        browser.click("Route");
        key("Enter");
        browser.run(CANVAS + ".dispatchEvent(new MouseEvent('dblclick', { clientX: 300, clientY: 300, bubbles: true }))");
        assertEquals(before, scale());
        assertEquals(false, browser.run("document.querySelector('.map-hint').hidden"), "Enter ended a route without points");
        open("chat");
        key("Backspace");
        assertEquals("[]", String.valueOf(browser.problems));
    }

    @Test
    void theReadoutShowsTheMiddleWhenThePointerIsElsewhere() throws Exception {
        map();
        goTo(LAT, LON);
        String readout = "document.querySelector('.map-readout span').innerText";
        mouse("mouseMoved", 100, 100);
        browser.untilTrue("!" + readout + ".startsWith('47.04000')");
        browser.call("Input.dispatchMouseEvent", "type", "mouseMoved", "x", 5, "y", 5);
        browser.untilTrue(readout + ".startsWith('47.0400')");
    }

    private void details(String label, String value) throws Exception {
        browser.untilTrue("[...document.querySelectorAll('.map-selected tr')].some((r) => r.cells[0].innerText === " + Json.write(label) + " && r.cells[1].innerText === " + Json.write(value) + ")");
    }

    @Test
    void aCasualtyReportIsShownLineByLine() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "MED-0", "Medic")) {
            String report = "<_medevac_ casevac='true' title='Rescue 5' freq='38.90' urgent='2' routine='0' security='0' hlz_marking='9' hoist='true' ventilator='false' odd_field='kept'>"
                    + "<zMistsMap><zMist z='AB1' m='Fall' q='other'/></zMistsMap></_medevac_>";
            report(device, "MED-1", "Rescue 5", "b-r-f-h-c", LAT + 4, LON, report);
            map();
            markersTab();
            pick("Rescue 5");
            details("Report", "CasEvac 9-line");
            details("Line 1, frequency", "38.90");
            details("Line 3, urgent", "2");
            details("Line 4, hoist", "Yes");
            details("Line 6, security", "No enemy troops");
            details("Line 7, marking", "9");
            details("odd field", "kept");
            details("Patient 1, zap number", "AB1");
            details("Patient 1, mechanism", "Fall");
            details("Patient 1, q", "other");
            String shown = browser.text(".map-selected");
            for (String hidden : List.of("routine", "ventilator", "casevac")) {
                assertTrue(!shown.contains(hidden), hidden + " is in " + shown);
            }
        }
    }

    /** What reaches the server while an item is selected shows without selecting it again. */
    @Test
    void theSelectedItemIsKeptUpToDate() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "PIC-0", "Photographer")) {
            report(device, "PIC-1", "Bridge", "a-u-G", LAT + 5, LON, "");
            signIn(ADMIN);
            repeatFaster();
            open("map");
            browser.run("document.querySelectorAll('.map-tabs button')[0].click()");
            pick("Bridge");
            browser.run("[...document.querySelectorAll('.map-row')].find((r) => r.querySelector('b').innerText === 'Bridge').focus()");
            assertEquals(false, browser.run("!!document.querySelector('.map-selected img')"));
            String dot = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==";
            report(device, "PIC-1", "Bridge", "a-u-G", LAT + 5, LON, "<remarks>washed out</remarks><image>" + dot + "</image>");
            browser.untilTrue("document.querySelector('.map-selected img')?.naturalWidth === 1");
            details("Remarks", "washed out");
            assertEquals("PIC-1", browser.run("document.activeElement.dataset.uid"), "the refresh took the focus away");
        }
    }

    @Test
    void whatTheServerRefusesOnTheMapIsSaid() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "FAIL-1", "Foxtrot")) {
            report(device, "FAIL-1", "Foxtrot", "a-f-G", LAT + 6, LON, "<track speed='1'/>");
            report(device, "FAIL-2", "Golf", "a-h-G", LAT + 6.01, LON, "");
            signIn(ADMIN);
            answers("GET /api/repeated", 500, Json.map("error", "the list is lost"));
            answers("GET /api/iconsets", 500, Json.map("error", "the sets are lost"));
            answers("GET /api/tracks/FAIL-2", 500, Json.map("error", "the track is lost"));
            answers("DELETE /api/cot/FAIL-2", 500, Json.map("error", "it is locked"));
            answers("POST /api/markers", 500, Json.map("error", "no more markers"));
            answers("GET /api/declination", 500, Json.map("error", "no compass"));
            answers("POST /Marti/api/iconset", 500, "");
            open("map");
            pick("Golf");
            browser.click("Show track, last 6 hours");
            browser.shows(".map-selected .error", "the track is lost");
            browser.click("Delete");
            browser.shows(".map-selected .error", "it is locked");
            pick("Foxtrot");
            details("Speed / Course", "3.6 km/h, 0°");
            browser.click("Add marker");
            browser.shows(PANEL, "Icon sets did not load. the sets are lost");
            switchPalette("markers");
            browser.click("Hostile");
            tap(30, 30);
            field("Name", "Refused 1");
            browser.click("Place marker");
            browser.shows(PANEL + " .error", "no more markers");
            browser.click("Back");
            switchPalette("upload");
            browser.choose(PANEL + " input[type=file]", Files.writeString(dir.resolve("set.zip"), "no zip"));
            browser.click("Upload");
            browser.shows(PANEL + " .error", "request failed (500)");
            browser.click("Close");
            browser.click("Range and bearing");
            browser.click("Range and bearing line");
            tap(0, 0);
            asked("GET /api/declination", 1);
            tap(60, 0);
            browser.shows(PANEL, "New Range and bearing line");
        }
    }

    @Test
    void theMapFillsTheScreen() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "FULL-1", "Hotel")) {
            report(device, "FULL-1", "Hotel", "a-f-G", LAT + 7, LON, "");
            map();
            pick("Hotel");
            press("Full screen");
            String isFull = "document.fullscreenElement === document.querySelector('.map-stage')";
            browser.untilTrue(isFull + " || !!document.querySelector('.map-notice')?.innerText");
            boolean needsSomebody = !System.getProperty("os.name").startsWith("Linux") && Boolean.FALSE.equals(browser.run(isFull));
            assumeFalse(needsSomebody, "on Windows and macOS a browser fills the screen only in the session of somebody at the computer");
            browser.untilTrue(isFull);
            browser.shows(PANEL, "Hotel");
            browser.click("Exit full screen");
            browser.untilTrue("document.fullscreenElement === null && !!test.button('Full screen')");
            browser.shows(".map-selected", "Hotel");
            browser.run("Element.prototype.requestFullscreen = () => Promise.reject(new Error('not allowed here'))");
            browser.click("Full screen");
            browser.shows(".map-notice", "Full screen is not available. not allowed here");
        }
    }

    @Test
    void someoneWithoutRightsIsOfferedNoIconUploadAndNumberedNamesGoOn() throws Exception {
        signIn(BLUE);
        browser.run("localStorage.clear()");
        open("map");
        browser.untilTrue("!!" + CANVAS);
        palette("mission");
        assertEquals(false, browser.run("[...document.querySelectorAll('" + PANEL + " select[aria-label=Palette] option')].some((o) => o.innerText.includes('Upload'))"));
        browser.type(PANEL + " input[aria-label='Name prefix']", "Zone");
        browser.type(PANEL + " input[aria-label=Index]", "4");
        browser.click("BP/HA");
        tap(20, 20);
        browser.untilTrue("test.field('Name', document.querySelector('" + PANEL + "')).value === 'Zone 4'");
        browser.click("Send");
        live.until(BLUE, "/api/map", "\"Zone 4\"");
        browser.untilTrue("Object.values(localStorage).includes('5')");
    }

    @Test
    void thePositionPageSaysWhyNothingWasSent() throws Exception {
        signIn(ADMIN);
        browser.call("Browser.grantPermissions", "permissions", List.of("geolocation"));
        browser.call("Emulation.setGeolocationOverride", "latitude", LAT, "longitude", LON, "accuracy", 8);
        browser.open(address() + "locate");
        browser.untilTrue("document.readyState === 'complete' && !!document.querySelector('#send')");
        answers("POST /locate/api", 500, "no room left");
        browser.clickOn("#send");
        browser.shows("#status", "The server refused the location: no room left");
        browser.run("window.fetch = () => Promise.reject(new Error('offline'))");
        browser.clickOn("#send");
        browser.shows("#status", "Could not reach the server.");
        browser.run("Object.defineProperty(navigator, 'geolocation', { value: undefined })");
        browser.clickOn("#send");
        browser.shows("#status", "This browser cannot share its location.");
    }

    @Test
    void aFingerThatTremblesDoesNotMoveTheMap() throws Exception {
        map();
        goTo(LAT, LON);
        browser.run("window.moves = 0; " + CANVAS + ".addEventListener('pointermove', () => moves++, true)");
        touch("touchStart", new int[] {0, 0});
        String middle = String.valueOf(browser.run("document.querySelector('.map-canvas, canvas').className"));
        touch("touchMove", new int[] {1, 0});
        assertFalse(String.valueOf(browser.run(CANVAS + ".className")).contains("dragging"), middle);
        touch("touchMove", new int[] {40, 0});
        browser.untilTrue(CANVAS + ".className.includes('dragging')");
        touch("touchMove", new int[] {41, 0});
        touch("touchEnd");
        browser.untilTrue("!" + CANVAS + ".className.includes('dragging')");
    }

    private String item(String uid, String type, String more) {
        return "{\"uid\":\"" + uid + "\",\"type\":\"" + type + "\",\"lat\":47.04,\"lon\":-122.9,\"time\":\"" + java.time.Instant.now() + "\"" + more + "}";
    }

    @Test
    void unusualItemsAreListedAndLeaveAgain() throws Exception {
        signIn(ADMIN);
        browser.run("localStorage.setItem('jtak-basemap', 'gone'); localStorage.setItem('jtak-palette', 'iconset:gone'); localStorage.setItem('jtak-map-list', 'units')");
        repeatFaster();
        answers("GET /api/repeated", 200, Json.parse("[{\"uid\":\"QUIET-1\"}]"));
        String unit = item("QUIET-1", "a-f-G", ",\"how\":\"m-g\",\"stale\":true");
        String shape = item("ODD-1", "u-x", ",\"shape\":{\"kind\":\"spiral\",\"points\":[[47.04,-122.9],[47.05,-122.9]],\"stroke\":\"rgba(255,0,0,1)\"}");
        String alert = item("ALERT-1", "b-a-o-tbl", ",\"stale\":true");
        String bare = item("PLACED-1", "a-h-G", "");
        String report = item("FLAG-1", "b-r-f-h-c", ",\"medevac\":{\"casevac\":\"true\"}");
        answers("GET /api/map", 200, Json.parse("[" + unit + "," + shape + "," + alert + "," + bare + "," + report + "]"));
        open("map");
        pick("QUIET-1");
        details("Name", "QUIET-1");
        browser.shows(".map-selected", "(stale)");
        browser.untilTrue("document.querySelector('.map-row').className.includes('stale') && !!test.button('Stop repeating')");
        answers("GET /api/map", 200, Json.parse("[" + unit.replace("\"stale\":true", "\"chat\":true") + "," + shape + "," + report + "]"));
        browser.untilTrue("!!test.button('Message') && !test.button('Stop repeating')");
        markersTab();
        answers("GET /api/map", 200, Json.parse("[" + shape + "," + report + "," + alert + "]"));
        browser.untilTrue("document.querySelector('.map-row').className.includes('alert') && document.querySelector('.map-row').dataset.uid === 'ALERT-1'");
        pick("ODD-1");
        details("Shape", "Shape");
        assertEquals(false, browser.run("!!test.button('Edit', document.querySelector('.map-selected'))"), "a drawing these tools cannot make is offered for editing");
        pick("FLAG-1");
        assertTrue(!browser.text(".map-selected").contains("9-line"), browser.text(".map-selected"));
        answers("GET /api/map", 200, List.of());
        browser.untilTrue("document.querySelector('.map-selected').hidden");
        browser.shows(".map-list", "No markers or drawings on the map.");
        browser.click("Add marker");
        browser.untilTrue("!!document.querySelector('" + PANEL + " select[aria-label=Palette]')?.value");
        switchPalette("vehicles");
        boolean isOutlined = Boolean.TRUE.equals(browser.run("test.field('Outline only', document.querySelector('" + PANEL + "')).checked"));
        for (boolean isOn : new boolean[] {!isOutlined, isOutlined}) {
            browser.click("Outline only");
            assertEquals(isOn ? "on" : "off", browser.run("localStorage.getItem('jtak-vehicle-outline')"));
        }
        browser.click("Close");
        browser.click("Base map and symbols");
        boolean areSymbols = !"off".equals(browser.run("localStorage.getItem('jtak-users-as-symbols')"));
        for (boolean isOn : new boolean[] {!areSymbols, areSymbols}) {
            browser.click("Show users as 2525 symbols");
            assertEquals(isOn ? "on" : "off", browser.run("localStorage.getItem('jtak-users-as-symbols')"));
        }
    }

    @Test
    void typingWhileDrawingIsLeftToTheField() throws Exception {
        map();
        goTo(LAT, LON);
        browser.click("Route");
        tap(-30, 0);
        tap(30, 0);
        browser.untilTrue("!!test.button('Finish')");
        browser.run("document.querySelector(\"input[aria-label='Filter the list']\").focus()");
        key("Backspace");
        assertEquals(true, browser.run("!!test.button('Finish')"), "typing in the filter took back a point");
        browser.run("document.activeElement.blur()");
        browser.call("Input.dispatchKeyEvent", "type", "rawKeyDown", "key", "z", "code", "KeyZ", "windowsVirtualKeyCode", 90);
        assertEquals(true, browser.run("!!test.button('Finish')"), "a plain z took back a point");
        for (int modifier : new int[] {2, 4}) {
            browser.call("Input.dispatchKeyEvent", "type", "rawKeyDown", "key", "z", "code", "KeyZ", "windowsVirtualKeyCode", 90, "modifiers", modifier);
            browser.untilTrue("!test.button('Finish')");
            tap(30, 0);
            browser.untilTrue("!!test.button('Finish')");
        }
        browser.click("Cancel");
    }
}
