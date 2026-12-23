"use strict";

(function () {
  // The map's drawing tools, with ATAK's shapes, range and bearing lines and routes, and the form that styles one.

  // Each kind's menu name and icon, the name ATAK numbers new ones with, and what to tap.
  const KINDS = {
    rectangle: {
      title: "Rectangle",
      icon: "rectangle",
      name: "Rectangle",
      help: "Select two opposite corners",
      isFilled: true,
    },
    polygon: {
      title: "Polygon",
      icon: "polygon",
      name: "Shape",
      help: "Select each corner, then choose Finish",
      isFilled: true,
    },
    line: { title: "Line", icon: "line", name: "Shape", help: "Select each point, then choose Finish" },
    freehand: {
      title: "Freehand",
      icon: "freehand",
      name: "Freehand",
      help: "Drag on the map to draw, then choose Finish",
    },
    circle: {
      title: "Circle",
      icon: "circle",
      name: "Drawing Circle",
      help: "Select the center, then a point on the edge",
      isFilled: true,
      hasRadiusLabel: true,
    },
    ellipse: {
      title: "Ellipse",
      icon: "ellipse",
      name: "Ellipse",
      help: "Select the center, the end of the long axis, then the width",
      isFilled: true,
    },
    "range-bearing": {
      title: "Range and bearing line",
      icon: "rangebearing",
      name: "R&B",
      help: "Select the start, then the end",
    },
    "range-ring": {
      title: "Range ring",
      icon: "rangering",
      name: "R&B Circle",
      help: "Select the center, then a point on the ring",
      hasRadiusLabel: true,
    },
    route: { title: "Route", icon: "route", name: "Route", help: "Select each waypoint in order, then choose Finish" },
    // ATAK's BP/HA is always its purple with a light fill, and is placed from the Mission palette.
    bpha: { title: "BP/HA", name: "BP HA", isFilled: true, color: "7f007f", fillPercent: 15 },
  };
  const SHAPE_KINDS = ["rectangle", "polygon", "line", "freehand", "circle", "ellipse"];
  const RANGE_KINDS = ["range-bearing", "range-ring"];

  const DEFAULT_COLOR = "ff0000";
  const DEFAULT_ROUTE_COLOR = "ffffff";
  const OPAQUE_PERCENT = 100;
  // ATAK fills new shapes at about 60 percent.
  const FILL_PERCENTS = [0, 20, 40, 60, 80, 100];
  const DEFAULT_FILL_PERCENT = 60;
  const LINE_WEIGHTS = [1, 2, 3, 4, 5, 6, 8, 10];
  const DEFAULT_LINE_WEIGHT = 3;
  const LINE_STYLES = [
    ["solid", "Solid"],
    ["dashed", "Dashed"],
    ["dotted", "Dotted"],
  ];

  // ATAK numbers its north references and range units in this order, and the map uses their names.
  const NORTHS = [
    ["true", "True north"],
    ["magnetic", "Magnetic north"],
    ["grid", "Grid north"],
  ];
  const RANGE_UNITS = [
    ["english", "Imperial"],
    ["metric", "Metric"],
    ["nautical", "Nautical"],
  ];
  // ATAK draws range and bearing lines against magnetic north in meters unless told otherwise.
  const DEFAULT_NORTH = "magnetic";
  const DEFAULT_RANGE_UNITS = "metric";
  const TRAVEL_METHODS = ["Driving", "Walking", "Flying", "Swimming", "Watercraft"].map((name) => [name, name]);

  const KIND_ICON_PX = 28;
  // The zoom the map moves to for a typed position, unless it is already closer.
  const GO_TO_ZOOM = 16;

  function nearest(choices, value) {
    return choices.reduce((best, choice) => (Math.abs(choice - value) < Math.abs(best - value) ? choice : best));
  }

  function codeOf(choices, name) {
    return choices.findIndex(([choice]) => choice === name);
  }

  // The kind the drawing tools use for an item on the map, or nothing for one they cannot edit.
  function kindOf(v) {
    if (!v.shape) return "";
    const kind = v.shape.bpha ? "bpha" : v.shape.kind;
    return KINDS[kind] ? kind : "";
  }

  // Where a saved drawing is, in the form the server takes it.
  function geometryOf(v) {
    const { kind, points, lines, names, radius, minor, angle } = v.shape;
    if (kind === "freehand") return { lines: lines };
    if (radius) return { points: [[v.lat, v.lon]], radius: radius, minor: minor, angle: angle };
    return { points: points, names: names };
  }

  // Says how large a drawing in progress is.
  function readoutText(marker) {
    if (!marker) return "";
    const shape = marker.shape;
    if (shape.kind === "range-bearing") {
      const bearing = MapGeo.bearingText(shape.shownBearing, shape.northRef);
      return MapGeo.rangeText(shape.range, shape.units) + ", " + bearing;
    }
    if (shape.minor) return MapGeo.distanceText(shape.radius * 2) + " by " + MapGeo.distanceText(shape.minor * 2);
    if (shape.radius) return "Radius " + MapGeo.distanceText(shape.radius);
    if (shape.closed) return "Perimeter " + MapGeo.distanceText(MapGeo.pathMeters([...shape.points, shape.points[0]]));
    const meters = (shape.lines || [shape.points]).reduce((sum, line) => sum + MapGeo.pathMeters(line), 0);
    return meters > 0 ? "Length " + MapGeo.distanceText(meters) : "";
  }

  // The color a new drawing starts with, which is its kind's own color or the last one picked.
  function startColor(stored, kind) {
    if (KINDS[kind].color) return KINDS[kind].color;
    if (kind === "route") return DEFAULT_ROUTE_COLOR;
    return stored("jtak-draw-color", DEFAULT_COLOR);
  }

  function select(kit, choices, selected) {
    return kit.h("select", null, kit.options(choices, selected));
  }

  // The fields for a drawing's line and fill, and what they add to the request.
  function styleFields(kit, kind, shape) {
    const { field, store, colorChoice, checkedHex } = kit;
    const meta = KINDS[kind];
    const stroke = MapTools.colorParts(shape.stroke) || { hex: startColor(kit.stored, kind) };
    const colors = colorChoice("drawing-color", "Color", stroke.hex);
    const weights = LINE_WEIGHTS.map((weight) => [String(weight), String(weight)]);
    const weight = select(kit, weights, String(nearest(LINE_WEIGHTS, shape.width || DEFAULT_LINE_WEIGHT)));
    const style = select(kit, LINE_STYLES, shape.dash || "solid");
    const rows = [field("Color", colors), field("Line weight", weight), field("Line style", style)];

    const canPickFill = meta.isFilled && !meta.fillPercent;
    const oldFill = MapTools.colorParts(shape.fill);
    const isNew = !shape.kind;
    const oldPercent = oldFill ? oldFill.percent : 0;
    const fills = FILL_PERCENTS.map((percent) => [String(percent), percent === 0 ? "None" : percent + "%"]);
    const fill = select(kit, fills, String(isNew ? DEFAULT_FILL_PERCENT : nearest(FILL_PERCENTS, oldPercent)));
    if (canPickFill) rows.push(field("Fill", fill));

    const read = () => {
      const hex = checkedHex(colors);
      const isUsersColor = !meta.color && kind !== "route";
      if (isUsersColor) store("jtak-draw-color", hex);
      const fillPercent = meta.fillPercent || Number(fill.value);
      return {
        stroke: MapTools.argbOf(hex),
        fill: meta.isFilled ? MapTools.argbOf(hex, fillPercent) : undefined,
        weight: Number(weight.value),
        style: style.value,
      };
    };
    return { rows: rows, read: read };
  }

  // The fields only some kinds have, such as a route's way of travel.
  function kindFields(kit, kind, shape) {
    const { h, field } = kit;
    if (KINDS[kind].hasRadiusLabel) {
      const isOn = shape.kind ? shape.labels : true;
      const labels = h("input", { type: "checkbox", checked: isOn });
      const row = h("label", { class: "check" }, labels, "Show the radius");
      return { rows: [field("Label", row)], read: () => ({ labels: labels.checked }) };
    }
    if (kind === "range-bearing") {
      const north = select(kit, NORTHS, shape.northRef || DEFAULT_NORTH);
      const units = select(kit, RANGE_UNITS, shape.units || DEFAULT_RANGE_UNITS);
      const read = () => ({ northRef: codeOf(NORTHS, north.value), units: codeOf(RANGE_UNITS, units.value) });
      return { rows: [field("Bearing from", north), field("Units", units)], read: read };
    }
    if (kind === "route") {
      const method = select(kit, TRAVEL_METHODS, shape.method || TRAVEL_METHODS[0][0]);
      return { rows: [field("Travel", method)], read: () => ({ method: method.value }) };
    }
    return { rows: [], read: () => ({}) };
  }

  // Draws one kind on the map with a live preview and readout, then opens its form.
  function start(kit, kind) {
    const { h, api, map, begin, endSession, showForm } = kit;
    const hex = startColor(kit.stored, kind);
    const sketch = new MapSketch.Sketch(kind, {
      stroke: MapTools.cssOf(hex, OPAQUE_PERCENT),
      fill: KINDS[kind].isFilled ? MapTools.cssOf(hex, DEFAULT_FILL_PERCENT) : "",
      width: DEFAULT_LINE_WEIGHT,
      northRef: DEFAULT_NORTH,
      units: DEFAULT_RANGE_UNITS,
    });
    let declination = 0;
    const readout = h("span", { class: "hint-measure mono" });
    const undoButton = h("button", { type: "button", onclick: undo }, "Undo");
    const finishButton = h("button", { type: "button", class: "primary", onclick: finish }, "Finish");
    const isFinishedByHand = !MapSketch.TOOLS[kind].taps;

    function refresh() {
      const marker = sketch.preview((bearing) => MapGeo.normalizeDegrees(bearing - declination));
      map.sketch = { marker: marker, handles: sketch.handles() };
      readout.textContent = readoutText(marker);
      undoButton.disabled = sketch.isEmpty();
      finishButton.disabled = !sketch.isReady();
      map.draw();
    }

    function undo() {
      sketch.undo();
      refresh();
    }

    function finish() {
      if (!sketch.isReady()) return;
      endSession();
      sketch.hoverPoint = null;
      refresh();
      showForm(kind, sketch.geometry(), {});
    }

    // The preview shows true north until the server has answered with the magnetic declination.
    async function loadDeclination(lat, lon) {
      try {
        declination = (await api("GET", "/api/declination?lat=" + lat + "&lon=" + lon)).magnetic;
      } catch (ex) {
        console.warn("The magnetic declination did not load, so the preview shows true bearings.", ex);
      }
    }

    function tap(lat, lon) {
      if (kind === "range-bearing" && sketch.isEmpty()) loadDeclination(lat, lon);
      sketch.tap(lat, lon);
      if (sketch.isComplete()) finish();
      else refresh();
    }

    const thenRefresh = (change) => (lat, lon) => {
      change(lat, lon);
      refresh();
    };
    const session = {
      drags: sketch.drags,
      tap: tap,
      hover: thenRefresh((lat, lon) => sketch.hover(lat, lon)),
      dragStart: thenRefresh((lat, lon) => sketch.startStroke(lat, lon)),
      drag: thenRefresh((lat, lon) => sketch.extendStroke(lat, lon)),
      dragEnd: thenRefresh(() => sketch.endStroke()),
      undo: undo,
      finish: finish,
    };
    begin(session, KINDS[kind].help, readout, undoButton, isFinishedByHand ? finishButton : null);
    refresh();
  }

  function create(ui, tools) {
    const { h, api, field, flash, map } = ui;
    const kit = Object.assign({}, ui, tools, { showForm: showForm });

    function startName(kind, existing, choice) {
      if (existing) return existing.callsign;
      if (choice) return choice.name();
      return MapTools.nextNumberedName(KINDS[kind].name, ui.names());
    }

    // Asks for a drawing's name and style and sends it, or saves the changes to a drawing already on the map.
    function showForm(kind, geometry, { existing, choice }) {
      const shape = existing ? existing.shape : {};
      const title = tools.nameInput(startName(kind, existing, choice));
      const style = styleFields(kit, kind, shape);
      const extra = kindFields(kit, kind, shape);
      const closing = tools.closingFields(existing && existing.remarks);
      const run = async () => {
        const identity = { uid: existing ? existing.uid : undefined, kind: kind, name: title.value };
        const body = Object.assign(identity, geometry, style.read(), extra.read(), closing.read());
        const saved = await api("POST", "/api/drawings", body);
        if (choice && choice.placed) choice.placed();
        tools.close();
        await ui.onplaced(saved.uid);
      };
      const heading = (existing ? "Edit " : "New ") + KINDS[kind].title;
      const rows = [field("Name", title), ...style.rows, ...extra.rows, ...closing.rows];
      tools.showForm(heading, rows, { label: existing ? "Save" : "Send", run: run });
    }

    function kindMenu(title, kinds) {
      const button = (kind) =>
        tools.choiceButton(Icon(KINDS[kind].icon, KIND_ICON_PX), KINDS[kind].title, () => start(kit, kind));
      tools.show(title, h("div", { class: "point-grid" }, kinds.map(button)));
    }

    // Moves the map to a typed MGRS reference or latitude and longitude.
    function showGoTo() {
      const note = h("div");
      const position = h("input", { type: "text", required: true, autocomplete: "off", "aria-label": "Position" });
      const go = async (ev) => {
        ev.preventDefault();
        try {
          const found = await api("GET", "/api/goto?q=" + encodeURIComponent(position.value));
          map.setView(found.lat, found.lon, Math.max(map.zoom, GO_TO_ZOOM));
          tools.close();
        } catch (ex) {
          flash(note, "error", ex.message);
        }
      };
      const examples = h("div", { class: "hint" }, "Such as 18S UJ 23487 06483, or 38.8895, -77.0353.");
      const button = h("button", { type: "submit", class: "primary" }, "Go");
      tools.show("Go to", h("form", { class: "drop-form", onsubmit: go }, note, position, examples, button));
      position.focus();
    }

    return {
      buttons: {
        goTo: tools.panelButton("Go to coordinates", "crosshair", showGoTo),
        draw: tools.panelButton("Draw", "shapes", () => kindMenu("Draw", SHAPE_KINDS)),
        range: tools.panelButton("Range and bearing", "ruler", () => kindMenu("Range and bearing", RANGE_KINDS)),
        route: tools.iconButton("Route", "route", () => start(kit, "route")),
      },
      placeBattlePosition: (lat, lon, choice) => showForm("bpha", { points: [[lat, lon]] }, { choice: choice }),
      nextBattlePositionName: () => MapTools.nextNumberedName(KINDS.bpha.name, ui.names()),
      canEdit: (v) => Boolean(kindOf(v)),
      edit: (v) => showForm(kindOf(v), geometryOf(v), { existing: v }),
    };
  }

  window.MapDrawings = { create: create };
})();
