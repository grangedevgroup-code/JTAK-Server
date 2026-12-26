package org.jtak;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The map itself on a canvas of its own, where a test knows which item is where and reads back what was painted. */
class DashboardMapViewTest extends BrowserTest {
    private static final String STAGE = """
            const WIDTH = 400;
            const HEIGHT = 300;
            const faults = [];
            const check = (isRight, fault) => isRight || faults.push(fault);
            const canvas = document.createElement("canvas");
            canvas.style = "position:fixed;left:0;top:0;width:" + WIDTH + "px;height:" + HEIGHT + "px";
            document.body.append(canvas);
            const map = new SlippyMap(canvas, { lat: 47, lon: -122, zoom: 14 });
            const texts = [];
            const write = map.ctx.fillText.bind(map.ctx);
            map.ctx.fillText = (text, ...where) => { texts.push(text); write(text, ...where); };
            const painted = () => new Promise((done) => requestAnimationFrame(() => requestAnimationFrame(done)));
            const at = (right, down) => {
              const [x, y] = [WIDTH / 2 + right, HEIGHT / 2 + down].map((v) => Math.round(v * map.dpr));
              return "#" + [...map.ctx.getImageData(x, y, 1, 1).data.slice(0, 3)].map((v) => v.toString(16).padStart(2, "0")).join("");
            };
            // Browsers may change a color by one step when they turn it into the colors of the screen.
            const channels = (color) => [1, 3, 5].map((i) => parseInt(color.slice(i, i + 2), 16));
            const is = (color, wanted) => channels(color).every((c, i) => Math.abs(c - channels(wanted)[i]) < 4);
            const place = (right, down) => map.toLatLon(WIDTH / 2 + right, HEIGHT / 2 + down);
            const item = (kind, type, more) => ({ uid: kind + type, lat: 47, lon: -122, kind: kind, type: type, v: { type: type }, ...more });
            """;

    private void faultless(String script) throws Exception {
        assertEquals("", browser.run("(async () => {" + STAGE + script + "canvas.remove(); map.destroy(); return faults.join('\\n');})()"));
    }

    @BeforeEach
    void openMap() throws Exception {
        signIn(ADMIN);
        open("map");
        browser.untilTrue("!!window.SlippyMap && !!window.TakPoints");
    }

    @Test
    void theViewStaysOnTheWorld() throws Exception {
        faultless("""
                for (const pole of [89, -89]) {
                  map.setView(pole, 0, 3);
                  const edges = [map.toLatLon(0, 0)[0], map.toLatLon(0, HEIGHT)[0]];
                  check(edges.every((lat) => Math.abs(lat) < 85.06), "the map shows " + edges + " at " + pole);
                }
                map.setView(10, 0, 0);
                check(map.zoom === 1, "the world is smaller than the view at zoom " + map.zoom);
                map.setView(10, 0, 40);
                check(map.zoom === 19, "the map zoomed in to " + map.zoom);
                map.zoomAt(1);
                check(map.zoom === 19, "the last zoom level was passed");
                for (const [here, there, side] of [[179.9, -179.9, 1], [-179.9, 179.9, -1]]) {
                  map.setView(10, here, 9);
                  const right = map.toScreen(10, there)[0] - WIDTH / 2;
                  check(right * side > 0 && Math.abs(right) < WIDTH, there + " is drawn " + right + " pixels right of " + here);
                }
                """);
    }

    /** A canvas is empty right after it gets a new size, and a person must not see that. */
    @Test
    void theMapDoesNotBlinkWhenItsSizeChanges() throws Exception {
        faultless("""
                await painted();
                canvas.style.width = "360px";
                const shown = await new Promise((done) => new ResizeObserver((sizes, own) => { own.disconnect(); done(at(3, 3)); }).observe(canvas));
                check(map.width === 360, "the map is " + map.width + " wide");
                check(is(shown, "#e7e7e5"), "right after the change the map is " + shown);
                """);
    }

    @Test
    void theMapIsFittedToWhatHasAPlace() throws Exception {
        faultless("""
                for (const nowhere of [[], [{ lat: 0, lon: 0 }], [{ lat: NaN, lon: 1 }, { lat: 1, lon: undefined }]]) {
                  check(map.fit(nowhere, 15) === false && map.lat === 47, "the map moved to " + JSON.stringify(nowhere));
                }
                check(map.fit([{ lat: 40, lon: -100 }], 15) && map.zoom === 15 && Math.abs(map.lat - 40) < 1e-6, "one item is not in the middle");
                const corners = [{ lat: 0, lon: 30 }, { lat: 20, lon: 60 }, { lat: 0, lon: 0 }];
                check(map.fit(corners, 15), "nothing was fitted");
                for (const c of corners.slice(0, 2)) {
                  const [x, y] = map.toScreen(c.lat, c.lon);
                  check(x > 0 && x < WIDTH && y > 0 && y < HEIGHT, JSON.stringify(c) + " is out of view");
                }
                """);
    }

    @Test
    void tilesAreKeptWithinALimitAndFailedOnesLeaveTheGrid() throws Exception {
        faultless("""
                check(map.tile(3, 1, 1) === null, "a tile without an address was asked for");
                map.setTileUrl("data:image/png;base64,{z}/{x}/{y}");
                const first = map.tile(12, 0, 0);
                for (let x = 1; x < 700; x++) {
                  map.tile(12, x, 0);
                  map.tile(12, 0, 0);
                }
                check(map.tiles.size === 600, map.tiles.size + " tiles are kept");
                check(map.tile(12, 0, 0) === first && !map.tiles.has("12/1/0"), "the tile used last was dropped before an older one");
                while (!first.failed) await painted();
                check(!first.ok, "a broken picture counts as a tile");
                map.setView(47, -122, 14);
                await painted();
                const plain = at(3, 3);
                check(is(plain, "#e7e7e5"), "the empty map is " + plain);
                map.setDark(true);
                await painted();
                check(is(at(3, 3), "#1a1a1d"), "the dark map is " + at(3, 3));
                map.destroy();
                map.draw();
                check(map.tiles.size === 0 && !map.pending, "a map that is gone goes on drawing");
                """);
    }

    @Test
    void everyKindOfItemHasItsOwnColorAndShape() throws Exception {
        faultless("""
                map.symbology = "simple";
                for (const isDark of [false, true]) {
                  map.setDark(isDark);
                  const ink = isDark ? "#f2f2f2" : "#161618";
                  const kinds = { friend: "#80e0ff", hostile: "#ff8080", neutral: "#aaffaa", unknown: "#ffff80", emergency: "#ff4d4f", other: "#ffff80" };
                  for (const [kind, color] of Object.entries(kinds)) {
                    map.setMarkers([item(kind, "a-x", { course: 90, speed: 3 })]);
                    await painted();
                    check(is(at(-4, 0), color), kind + " is " + at(-4, 0));
                    check(is(at(18, 0), ink), kind + " has no course line: " + at(18, 0));
                    for (const still of [{ course: 90, speed: 0 }, { course: undefined, speed: 3 }]) {
                      map.setMarkers([item(kind, "a-x", still)]);
                      await painted();
                      check(!is(at(18, 0), ink), kind + " has a course line without moving");
                    }
                  }
                  map.setMarkers([item("point", "y-z", { label: "Cross" })]);
                  await painted();
                  check(is(at(0, 0), ink) && is(at(4, 4), ink) && !is(at(4, 0), ink), "a point is not a cross");
                  check(texts.includes("Cross"), "a point has no name");
                  map.setMarkers([item("point", "y-z", { lat: undefined }), item("friend", "a-f", { lat: 10 })]);
                  await painted();
                  check(!is(at(0, 0), ink), "an item without a place was drawn");
                  map.setTracks([{ points: [place(-50, 0), place(50, 0)].map(([lat, lon]) => ({ lat, lon })) }, { points: [] }, {}]);
                  await painted();
                  check(is(at(20, 0), isDark ? "#dad4bc" : "#6e6650"), "a track is " + at(20, 0));
                  map.setTracks([]);
                }
                map.setMarkers([{ uid: "bare", lat: 47, lon: -122, kind: "unknown" }]);
                map.selected = "bare";
                await painted();
                check(is(at(-4, 0), "#ffff80") && texts.includes("?"), "an item without a type was not drawn");
                """);
    }

    @Test
    void sensorsShowWhereTheyLook() throws Exception {
        faultless("""
                const looking = (sensor) => map.setMarkers([item("point", "b-m-p-s-p-loc", { v: { type: "b-m-p-s-p-loc", sensor: { azimuth: 90, fov: 60, range: 500, ...sensor } } })]);
                const plain = "#e7e7e5";
                looking({ fill: "rgba(255,0,0,1.00)", stroke: "rgba(0,0,255,1.00)" });
                await painted();
                check(is(at(40, 0), "#ff0000") && [[-40, 0], [0, 40], [0, -40]].every(([x, y]) => is(at(x, y), plain)), "the view of a sensor points elsewhere: " + at(40, 0));
                looking({});
                await painted();
                check(!is(at(40, 0), plain) && is(at(-40, 0), plain), "a sensor without colors shows no view");
                """);
    }

    @Test
    void drawingsKeepTheirColorsLinesAndNames() throws Exception {
        faultless("""
                const shape = (more) => map.setMarkers([item("shape", "u-d-f", { uid: "S", label: "Drawing", shape: { points: [place(-100, 50), place(100, 50)], ...more } })]);
                const row = (down) => Array.from({ length: 160 }, (_, i) => at(i - 80, down));
                shape({ stroke: "rgba(0,128,0,1.00)" });
                await painted();
                check(row(50).every((c) => is(c, "#008000")), "a line has the color " + [...new Set(row(50))]);
                for (const dash of ["dashed", "dotted"]) {
                  shape({ stroke: "rgba(0,128,0,1.00)", dash: dash, width: 4 });
                  await painted();
                  const some = row(50).filter((c) => is(c, "#008000")).length;
                  check(some > 10 && some < 130, dash + " has " + some + " colored pixels");
                }
                shape({ route: true });
                await painted();
                check(is(at(0, 50), "#ffffff"), "a route without a color is " + at(0, 50));
                shape({});
                await painted();
                check(is(at(0, 50), "#161618"), "a line without a color is " + at(0, 50));
                shape({ points: [place(-100, -50), place(100, -50), place(100, 50), place(-100, 50)], closed: true, kind: "polygon", fill: "rgba(0,0,255,1.00)" });
                await painted();
                check(is(at(30, 30), "#0000ff") && is(at(0, 0), "#161618") && texts.includes("Drawing"), "a filled area is " + at(30, 30) + " with a center " + at(0, 0));
                for (const [end, arrow] of [[place(150, 0), "\u2192 "], [place(-150, 0), "\u2190 "]]) {
                  texts.length = 0;
                  shape({ kind: "range-bearing", points: [place(0, 0), end], shownBearing: 90, range: 1000, units: "metric", northRef: "true" });
                  await painted();
                  check(texts.some((text) => text.startsWith(arrow)), "a bearing line says " + texts);
                }
                map.setMarkers([item("shape", "u-d-c-c", { label: "Bare", shape: { kind: "line", points: [place(-100, 50), place(100, 50)] } })]);
                texts.length = 0;
                await painted();
                check(!texts.includes("Bare"), "a line has a name in its middle");
                const name = Vehicles.list(Vehicles.groups[0])[0].name;
                map.setMarkers([item("point", "u-d-v-m", { label: "Truck", v: { type: "u-d-v-m", model: { name: name } } })]);
                await painted();
                check(is(at(0, 0), "#ffffff"), "a vehicle without a color has a center of " + at(0, 0));
                """);
    }

    @Test
    void aTapFindsTheNearestItem() throws Exception {
        faultless("""
                const found = [];
                map.onselect = (m) => found.push(m ? m.uid : "nothing");
                const point = (uid, right, down, more) => ({ uid: uid, lat: place(right, down)[0], lon: place(right, down)[1], kind: "friend", type: "a-f-G", v: {}, ...more });
                const tap = (right, down) => { map.tap(WIDTH / 2 + right, HEIGHT / 2 + down); return found.at(-1); };
                const square = [place(-150, -100), place(-100, -100), place(-100, -50), place(-150, -50)];
                map.setMarkers([
                  point("near", 0, 0), point("far", 12, 0), point("wide", 100, 100, { v: { model: { name: Vehicles.list(Vehicles.groups[0])[0].name } } }),
                  point("filled", -125, -75, { shape: { kind: "freehand", points: square, closed: true, fill: "rgba(1,1,1,1.00)" } }),
                  point("clear", -125, 75, { shape: { kind: "freehand", points: square.map(([lat, lon]) => [lat - (place(0, 0)[0] - place(0, 150)[0]), lon]), closed: true } }),
                  point("line", 60, -60, { shape: { kind: "route", points: [place(20, -60), place(150, -60)] } }),
                  point("dot", 150, -130, { shape: { kind: "route", points: [place(150, -130), place(150, -130)] } }),
                  point("round", 150, 20, { shape: { kind: "arc", radius: map.metersToPx(47, 1) ? 20 / map.metersToPx(47, 1) : 0 } }),
                ]);
                const expected = [
                  [2, 0, "near"], [11, 0, "far"], [-30, 0, "nothing"], [100, 100, "wide"], [-125, -80, "filled"], [-104, -55, "filled"], [-125, 80, "nothing"],
                  [-148, 75, "clear"], [90, -56, "line"], [90, -45, "nothing"], [150, -128, "dot"], [155, 25, "round"], [150, 45, "round"], [150, 60, "nothing"],
                ];
                for (const [right, down, uid] of expected) check(tap(right, down) === uid, "a tap at " + right + " " + down + " found " + found.at(-1) + " instead of " + uid);
                check(map.selected === "", "the last tap on nothing kept " + map.selected);
                map.onselect = null;
                map.tap(WIDTH / 2, HEIGHT / 2);
                check(map.selected === "near", "a tap without a listener selected " + map.selected);
                map.tool = { tap: (lat, lon) => found.push([lat.toFixed(4), lon.toFixed(4)].join()) };
                check(tap(0, 0) === "47.0000,-122.0000", "a tool got " + found.at(-1));
                """);
    }

    @Test
    void theColorOfAnItemFollowsItsType() throws Exception {
        faultless("""
                const sides = { "": "unknown", "b-r-f-h-c": "medevac", "b-a-o-tbl": "emergency", "a-f-G": "friend", "a-a-G": "friend", "a-h-G": "hostile", "a-s-G": "hostile",
                  "a-j-G": "hostile", "a-k-G": "hostile", "a-n-G": "neutral", "a-u-G": "unknown", "a-": "point", "b-m-p": "point" };
                for (const [type, side] of Object.entries(sides)) check(SlippyMap.affiliation(type) === side, type + " is " + SlippyMap.affiliation(type));
                """);
    }
}
