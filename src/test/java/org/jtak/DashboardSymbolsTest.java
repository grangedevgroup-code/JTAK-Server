package org.jtak;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;
import org.jtak.util.Json;
import org.jtak.util.Mgrs;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The pictures the map draws for vehicles, 2525 symbols and ATAK points, measured pixel by pixel. */
class DashboardSymbolsTest extends BrowserTest {
    // Draws in the middle of a square and returns the box and the colors of what was painted.
    private static final String PAINT = """
            const SIZE = 240;
            const MIDDLE = SIZE / 2;
            const paint = (draw) => {
              const canvas = document.createElement("canvas");
              canvas.width = canvas.height = SIZE;
              const ctx = canvas.getContext("2d", { willReadFrequently: true });
              const result = draw(ctx);
              const bytes = ctx.getImageData(0, 0, SIZE, SIZE).data;
              const box = { left: SIZE, top: SIZE, right: -1, bottom: -1, pixels: 0, result: result, colors: new Set(), sum: 0 };
              for (let i = 0; i < SIZE * SIZE; i++) {
                if (bytes[i * 4 + 3] < 128) continue;
                const x = i % SIZE;
                const y = Math.floor(i / SIZE);
                box.left = Math.min(box.left, x - MIDDLE);
                box.right = Math.max(box.right, x + 1 - MIDDLE);
                box.top = Math.min(box.top, y - MIDDLE);
                box.bottom = Math.max(box.bottom, y + 1 - MIDDLE);
                box.pixels++;
                const color = (bytes[i * 4] << 16) | (bytes[i * 4 + 1] << 8) | bytes[i * 4 + 2];
                box.colors.add("#" + color.toString(16).padStart(6, "0"));
                box.sum = (box.sum * 31 + color + i) % 2147483647;
              }
              return box;
            };
            """;

    private Object drawn(String script) throws Exception {
        return browser.run("(() => {" + PAINT + script + "})()");
    }

    private void faultless(String script) throws Exception {
        assertEquals("", drawn("const faults = []; const check = (isRight, fault) => isRight || faults.push(fault);" + script + "return faults.join('\\n');"));
    }

    @BeforeEach
    void openMap() throws Exception {
        signIn(ADMIN);
        open("map");
        browser.untilTrue("!!window.Vehicles && !!window.MilSym && !!window.TakPoints && !!window.MapGeo");
    }

    @Test
    void everyVehicleIsDrawnInItsRealSizeAndDirection() throws Exception {
        faultless("""
                const near = (a, b, by) => Math.abs(a - b) <= by;
                const pictures = new Set();
                for (const m of Vehicles.groups.flatMap((group) => Vehicles.list(group))) {
                  const reach = 100;
                  const scale = reach / Vehicles.reachPx(m.name, 1);
                  const draw = (course, options) => paint((ctx) => Vehicles.draw(ctx, m.name, MIDDLE, MIDDLE, scale, course, options));
                  const up = draw(0, { flat: true });
                  const length = (up.bottom - up.top) / scale / m.length;
                  const width = (up.right - up.left) / scale / m.span;
                  pictures.add(up.sum);
                  check(up.result === true, m.name + " was not drawn");
                  const outboardMotor = m.kind === "boat" ? 1.2 : 1;
                  check(Math.max(-up.left, up.right, -up.top, up.bottom) <= reach * outboardMotor + 2, m.name + " reaches farther than labels and taps expect");
                  if (m.kind !== "heli") {
                    check(length > 0.85 && length < 1.11, m.name + " is drawn " + length + " times as long as it is");
                    check(width > 0.9 && width < 1.1, m.name + " is drawn " + width + " times as wide as it is");
                    check(near(-up.left, up.right, 2), m.name + " is not in the middle");
                  }
                  const right = draw(90, { flat: true });
                  check(near(right.right, -up.top, 2) && near(right.left, -up.bottom, 2) && near(right.top, up.left, 2), m.name + " does not point along its course");
                  const shaded = draw(0);
                  check(shaded.sum !== up.sum, m.name + " has no shadow");
                  check(draw(0, { flat: true, tint: "#ff0000" }).sum !== up.sum, m.name + " ignores its color");
                  const outline = draw(0, { outline: true });
                  check(outline.pixels > 0 && outline.pixels < up.pixels, m.name + " has no outline of its own");
                  check(draw(0, { outline: true, stroke: "#ff0000", weight: 4 }).colors.has("#ff0000"), m.name + " ignores the outline's color");
                  const swatch = paint((ctx) => Vehicles.swatch(ctx, m.name, SIZE));
                  check(swatch.pixels > 0 && swatch.left > -MIDDLE && swatch.right < MIDDLE, m.name + " does not fit its button");
                }
                check(pictures.size > 60, "only " + pictures.size + " different pictures");
                const nothing = paint((ctx) => [Vehicles.draw(ctx, "none", 0, 0, 1, 0), Vehicles.swatch(ctx, "none", SIZE), Vehicles.reachPx("none", 1), Vehicles.find("none")]);
                check(nothing.pixels === 0 && JSON.stringify(nothing.result) === "[false,null,0,null]", "an unknown vehicle gave " + JSON.stringify(nothing.result));
                """);
    }

    @Test
    void everySymbolShowsWhoseItIsAndWhatItIs() throws Exception {
        faultless("""
                const INK = "#161618";
                const SIDES = { f: "friend", a: "friend", h: "hostile", s: "hostile", j: "hostile", k: "hostile", n: "neutral", u: "unknown", p: "unknown", o: "unknown" };
                const WITH_ICON = {
                  G: ["U-C", "U-C-I", "U-C-I-Z", "U-C-A", "U-C-R", "U-C-F", "U-C-E", "U-C-D", "U-C-V", "U-C-S", "U-S-M", "U-S", "I-M-F", "E-V", "E-W-R"],
                  A: ["M-F-Q", "M-H", "M-F"],
                  S: ["C"],
                  U: ["S"],
                };
                const PLAIN = ["", "Z", "G", "G-I", "G-E", "A", "P", "S", "U"];
                const draw = (type, size, options) => paint((ctx) => MilSym.draw(ctx, type, MIDDLE, MIDDLE, size, INK, options));
                for (const [letter, side] of Object.entries(SIDES)) {
                  for (const [place, functions] of Object.entries(WITH_ICON)) {
                    const pictures = new Set([draw("a-" + letter + "-" + place, 40).sum]);
                    for (const name of functions) pictures.add(draw("a-" + letter + "-" + place + "-" + name, 40).sum);
                    check(pictures.size === functions.length + 1, "two symbols of a-" + letter + "-" + place + " look the same");
                  }
                  for (const place of PLAIN) {
                    const type = "a-" + letter + (place && "-" + place);
                    const picture = draw(type, 40);
                    const frame = picture.result;
                    check(frame.aff === side, type + " is drawn as " + frame.aff);
                    check(picture.colors.has(MilSym.fill[side]) && picture.colors.has(INK), type + " has the wrong colors");
                    check(Math.abs(picture.right - frame.w) < 8 && Math.abs(picture.left + frame.w) < 8, type + " is wider or narrower than its frame");
                    check(Math.abs(picture.bottom - frame.bottom) < 8 && picture.top - frame.top < 8 && picture.top - frame.top > -26, type + " is taller or shorter than its frame");
                    check(draw(type, 40, { fill: "#123456" }).colors.has("#123456"), type + " ignores its fill color");
                    const fitted = draw(type, MilSym.fitSize(type, 100));
                    check(Math.abs(Math.max(fitted.result.w * 2, fitted.result.bottom - fitted.result.top) - 100) < 0.01, type + " does not fit its square");
                  }
                }
                for (const [sure, assumed] of [["f", "a"], ["h", "s"], ["u", "p"]]) {
                  for (const place of ["G", "A", "S", "U"]) {
                    check(draw("a-" + assumed + "-" + place, 40).pixels < draw("a-" + sure + "-" + place, 40).pixels, "a-" + assumed + "-" + place + " has no dashed frame");
                  }
                }
                check(draw("a-h-P", 40).sum !== draw("a-h-A", 40).sum, "a space track looks like an aircraft");
                check(draw("a-h-G-I", 40).top < draw("a-h-G", 40).top, "an installation has no bar");
                for (const type of ["", "a", "b-m-p-w", undefined]) {
                  check(MilSym.parse(type) === null && MilSym.fitSize(type, 32) === null && draw(type, 40).result === null, type + " is no symbol");
                }
                """);
    }

    @Test
    void everyPointIsDrawnAsAtakDrawsIt() throws Exception {
        faultless("""
                const kindOf = (item, options) => TakPoints.styleOf(item, options)?.kind ?? "symbol";
                const draw = (item, label = "Name") => paint((ctx) => TakPoints.draw(ctx, TakPoints.styleOf(item), { v: item, label: label }, MIDDLE, MIDDLE, null));
                const KINDS = [
                  ["text", { type: "b-m-p-s-m", icon: "COT_MAPPING_SPOTMAP/b-m-p-s-m/LABEL", color: "#ff0000" }],
                  ["text", { type: "b-m-p-s-m", icon: "COT_MAPPING_SPOTMAP/b-m-p-s-m/LABEL" }],
                  ["spot", { type: "b-m-p-s-m", icon: "COT_MAPPING_SPOTMAP/b-m-p-s-m/-65536" }],
                  ["spot", { type: "b-m-p-s-m", icon: "COT_MAPPING_SPOTMAP/b-m-p-s-m/none", color: "#00ff00" }],
                  ["box", { type: "b-m-p", box: { background: "#123456", text: "#ffff00" } }],
                  ["casevac", { type: "b-r-f-h-c" }],
                  ["contact", { type: "a-f-G", team: "Cyan" }],
                  ["control", { type: "b-m-p-c-cp" }],
                  ["initial", { type: "b-m-p-c-ip" }],
                  ["waypoint", { type: "b-m-p-w-GOTO" }],
                  ["sensor", { type: "b-m-p-s-p-loc" }],
                  ["observation", { type: "b-m-p-s-p-op" }],
                  ["dot", { type: "b-m-p-other", color: "#0000ff" }],
                  ["dot", { type: "b-m-p-other" }],
                ];
                const pictures = new Set();
                for (const [kind, item] of KINDS) {
                  check(kindOf(item) === kind, item.type + " is drawn as " + kindOf(item));
                  const picture = draw(item);
                  pictures.add(picture.sum);
                  const isLabel = kind === "text" || kind === "box";
                  check(picture.pixels > 0 && Boolean(picture.result.named) === isLabel, kind + " was not drawn");
                  if (!isLabel) check(Math.abs(picture.top + picture.result.top) <= 3, kind + " has its name at " + picture.result.top + " instead of " + -picture.top);
                }
                check(pictures.size === KINDS.length, "two kinds of points look the same");
                check(draw(KINDS[2][1]).colors.has("#ff0000"), "a red spot is not red");
                check(draw(KINDS[3][1]).colors.has("#00ff00"), "a spot without a color number does not use the item's color");
                check(draw(KINDS[4][1]).colors.has("#123456"), "a box ignores its background");
                check(draw(KINDS[0][1], "").pixels === 0, "an empty text is drawn");
                check(kindOf({ type: "a-f-G", team: "Cyan" }, { usersAsSymbols: true }) === "symbol", "a user is not drawn as a symbol");
                check(kindOf({ type: "a-u-G", icon: "COT_MAPPING_2525B/a-u/a-u-G" }) === "symbol" && kindOf({}) === "symbol", "a plain item is not a symbol");
                check(paint((ctx) => TakPoints.draw(ctx, { kind: "none" }, {}, MIDDLE, MIDDLE, null)).result === null, "an unknown kind was drawn");

                const contact = (more) => draw({ type: "a-f-G", team: "Cyan", ...more });
                const roles = ["", "Team Member", "Team Lead", "HQ", "Sniper", "Medic", "Forward Observer", "RTO", "K9"].map((role) => contact({ role: role }).sum);
                check(new Set(roles).size === roles.length - 1, "two roles look the same");
                const teams = ["White", "Yellow", "Orange", "Magenta", "Red", "Maroon", "Purple", "Dark Blue", "Blue", "Cyan", "Teal", "Green", "Dark Green", "Brown"].map((team) => contact({ team: team }).sum);
                check(new Set(teams).size === teams.length, "two teams look the same");
                check(TakPoints.teamColor("other") === "#ffffff" && TakPoints.teamColor() === "#ffffff", "an unknown team is not white");
                check(contact({ how: "h-e" }).sum !== contact({ how: "m-g" }).sum, "a typed position has no stripe");
                const still = contact({ course: 90, speed: 0.1 });
                const moving = contact({ course: 90, speed: 5 });
                check(moving.right > still.right + 4 && moving.left === still.left, "a moving contact does not point along its course");

                const frame = { w: 30, top: -20, bottom: 10 };
                const reaches = [0, 90, 180, 270].map((course) => Math.round(TakPoints.frameReach(frame, course))).join();
                check(reaches === "20,30,10,30", "a frame reaches " + reaches);
                check(TakPoints.argbToCss(-1) === "rgba(255,255,255,1.00)" && TakPoints.argbToCss("x") === "", "ATAK colors are read wrong");
                """);
    }

    @Test
    void iconsTakeTheColorOfTheirMarker() throws Exception {
        BufferedImage white = new BufferedImage(8, 4, BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < 32; i++) {
            white.setRGB(i % 8, i / 8, i % 8 < 4 ? 0xffffffff : 0xff000000);
        }
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(white, "png", png);
        byte[] set = MapPointsTest.zip(Map.of("Set/iconset.xml", "<iconset uid='paint-1' name='Paint' version='1'/>"));
        ByteArrayOutputStream whole = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(whole); ZipInputStream made = new ZipInputStream(new ByteArrayInputStream(set))) {
            zip.putNextEntry(new ZipEntry(made.getNextEntry().getName()));
            made.transferTo(zip);
            zip.putNextEntry(new ZipEntry("Set/Signs/Half.png"));
            zip.write(png.toByteArray());
        }
        assertEquals(200, live.send(ADMIN, "POST", "/Marti/api/iconset", whole.toByteArray()).statusCode());
        browser.run("window.iconItem = (path, more) => ({ type: 'a-u-G', icon: path, ...more }); window.redrawn = 0; null");
        String draw = "const draw = (item) => paint((ctx) => TakPoints.draw(ctx, TakPoints.styleOf(item), { v: item, label: 'N' }, MIDDLE, MIDDLE, () => window.redrawn++));";
        assertEquals(true, drawn(draw + """
                const first = draw(iconItem("paint-1/Signs/Half.png"));
                const other = draw(iconItem("paint-1/Signs/None.png", { type: "b-m-p-other" }));
                return first.pixels === 0 && first.result.top === 0 && other.pixels > 0 && draw(iconItem("alone")).result === null;
                """));
        browser.untilTrue("window.redrawn === 2");
        faultless(draw + """
                const plain = draw(iconItem("paint-1/Signs/Half.png"));
                check(plain.colors.has("#ffffff") && plain.colors.has("#000000"), "the icon was not drawn as it is");
                check(plain.right - plain.left === 22 && plain.bottom - plain.top === 11 && plain.result.top === 5.5, "the icon has the wrong size");
                for (let again = 0; again < 2; again++) {
                  const red = draw(iconItem("paint-1/Signs/Half.png", { color: "#ff0000" }));
                  check(red.colors.has("#ff0000") && red.colors.has("#000000") && !red.colors.has("#ffffff"), "a red icon has the colors " + [...red.colors]);
                }
                check(draw(iconItem("paint-1/Signs/None.png")).result === null, "a missing icon has no symbol in its place");
                check(TakPoints.iconUrl("paint-1/a b.png") === "/Marti/api/icon/paint-1/_/a%20b.png", TakPoints.iconUrl("paint-1/a b.png"));
                """);
        expected("404", "/Marti/api/icon/");
    }

    @Test
    void positionsAreWrittenAsTheServerWritesThem() throws Exception {
        List<Object> asked = new ArrayList<>();
        List<Object> written = new ArrayList<>();
        for (double lat : new double[] {-90, -80.5, -80, -45.123, -0.0001, 0, 0.0001, 31.7, 47.04, 55.999, 56, 60.39, 63.999, 64, 71.999, 72, 78.22, 83.9, 84, 85}) {
            for (double lon : new double[] {-180, -179.999, -122.9, -0.001, 0, 2.999, 3, 5.3, 8.999, 9, 11.999, 12, 15.6, 20.999, 21, 32.999, 33, 41.999, 42, 100.5, 179.999, 180}) {
                asked.add(List.of(lat, lon));
                written.add(Mgrs.format(lat, lon));
            }
        }
        assertEquals(written, Json.parse(String.valueOf(browser.run("JSON.stringify(" + Json.write(asked) + ".map(([lat, lon]) => MapGeo.toMgrs(lat, lon)))"))));
        assertEquals("", browser.run("MapGeo.toMgrs(NaN, 0) + MapGeo.toMgrs(0, undefined)"));
        assertEquals("999 m|1.00 km|10.0 km|100 km|1,235 km", browser.run("[999, 1000, 10000, 100000, 1234567].map(MapGeo.distanceText).join('|')"));
        assertEquals("5,000 m² (1.24 acres)|2.00 ha (4.94 acres)", browser.run("[5000, 20000].map(MapGeo.areaText).join('|')"));
        assertEquals("1.00 NM|3281 ft|1.00 mi|999 m|1.00 km",
                browser.run("[[1852, 'nautical'], [1000, 'english'], [1609.344, 'english'], [999, 'metric'], [1000, 'metric']].map(([m, unit]) => MapGeo.rangeText(m, unit)).join('|')"));
        assertEquals("0°T|90°M|12°G", browser.run("[[359.7], [90, 'magnetic'], [12, 'grid']].map(([d, north]) => MapGeo.bearingText(d, north)).join('|')"));
    }

    /** The server sends colors the way CSS writes them, while the palettes keep them as hex. */
    @Test
    void aVehicleTakesItsColorInBothSpellings() throws Exception {
        faultless("""
                const name = Vehicles.list("Automobiles")[0].name;
                const inColor = (color) => paint((ctx) => Vehicles.draw(ctx, name, MIDDLE, MIDDLE, 20, 0, { tint: color })).sum;
                check(inColor("rgba(200,30,40,1)") === inColor("#c81e28"), "the two spellings of a color differ");
                check(inColor("rgba(200,30,40,1)") !== inColor("#28c81e"), "the color changed nothing");
                """);
    }
}
