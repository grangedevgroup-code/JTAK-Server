"use strict";

(function () {
  // The rows the map shows about a drawing's size and a casualty report's nine lines.

  const SHAPE_NAMES = {
    route: "Route",
    "range-bearing": "Range and bearing",
    "range-ring": "Range ring",
    rectangle: "Rectangle",
    polygon: "Polygon",
    circle: "Circle",
    ellipse: "Ellipse",
    freehand: "Freehand",
    line: "Line",
  };

  const MEDEVAC_FIELDS = {
    title: "Title",
    freq: "Line 1, frequency",
    urgent: "Line 3, urgent",
    urgent_surgical: "Line 3, urgent surgical",
    priority: "Line 3, priority",
    routine: "Line 3, routine",
    convenience: "Line 3, convenience",
    equipment_none: "Line 4, no equipment",
    hoist: "Line 4, hoist",
    extraction_equipment: "Line 4, extraction",
    ventilator: "Line 4, ventilator",
    equipment_other: "Line 4, other",
    equipment_detail: "Line 4, detail",
    litter: "Line 5, litter",
    ambulatory: "Line 5, ambulatory",
    security: "Line 6, security",
    hlz_marking: "Line 7, marking",
    hlz_remarks: "Line 7, marking remarks",
    us_military: "Line 8, US military",
    us_civilian: "Line 8, US civilian",
    nonus_military: "Line 8, non-US military",
    nonus_civilian: "Line 8, non-US civilian",
    epw: "Line 8, EPW",
    child: "Line 8, child",
    terrain_none: "Line 9, no obstacles",
    terrain_slope: "Line 9, slope",
    terrain_rough: "Line 9, rough",
    terrain_loose: "Line 9, loose",
    terrain_other: "Line 9, other",
    terrain_other_detail: "Line 9, detail",
    obstacles: "Obstacles",
    winds_are_from: "Winds from",
    friendlies: "Friendlies",
    enemy: "Enemy",
    medline_remarks: "Remarks",
  };
  // ATAK numbers these two answers in this order.
  const MEDEVAC_ANSWERS = {
    security: [
      "No enemy troops",
      "Possible enemy troops",
      "Enemy troops in area",
      "Enemy troops, armed escort required",
    ],
    hlz_marking: ["Panels", "Pyrotechnic", "Smoke", "None", "Other"],
  };
  // Lines where zero is an answer and not an empty count.
  const ZERO_IS_AN_ANSWER = Object.keys(MEDEVAC_ANSWERS);
  const PATIENT_FIELD = /^zmist(\d+)_(.+)$/;
  // The letters of a ZMIST report spelled out.
  const PATIENT_LABELS = { z: "zap number", m: "mechanism", i: "injuries", s: "signs", t: "treatment" };
  // Marks a report as a casualty report and says nothing about it.
  const REPORT_FLAG = "casevac";

  function lineRows(sh) {
    const lines = sh.lines || [sh.points];
    const rings = sh.closed ? lines.map((line) => [...line, line[0]]) : lines;
    const meters = rings.reduce((sum, line) => sum + MapGeo.pathMeters(line), 0);
    const count = lines.reduce((sum, line) => sum + line.length, 0);
    const rows = [[sh.closed ? "Perimeter" : "Length", MapGeo.distanceText(meters)]];
    if (sh.closed) rows.push(["Area", MapGeo.areaText(MapGeo.areaSquareMeters(sh.points))]);
    rows.push([sh.route ? "Waypoints" : "Points", String(count)]);
    return rows;
  }

  function sizeRows(sh) {
    if (sh.kind === "range-bearing") {
      return [
        ["Range", MapGeo.rangeText(sh.range, sh.units)],
        ["Bearing", MapGeo.bearingText(sh.shownBearing, sh.northRef)],
      ];
    }
    if (sh.kind === "ellipse") {
      return [
        ["Length", MapGeo.distanceText(sh.radius * 2)],
        ["Width", MapGeo.distanceText(sh.minor * 2)],
        ["Area", MapGeo.areaText(Math.PI * sh.radius * sh.minor)],
      ];
    }
    if (sh.radius) {
      return [
        ["Radius", MapGeo.distanceText(sh.radius)],
        ["Area", MapGeo.areaText(Math.PI * sh.radius ** 2)],
      ];
    }
    return lineRows(sh);
  }

  function shapeName(sh) {
    if (sh.bpha) return "BP/HA";
    return SHAPE_NAMES[sh.kind] || "Shape";
  }

  // The name and sizes of a drawing, or no rows for a point.
  function shapeRows(v) {
    if (!v.shape) return [];
    return [["Shape", shapeName(v.shape)], ...sizeRows(v.shape)];
  }

  // One line that says what a drawing is and how large.
  function shapeSummary(v) {
    const [[sizeLabel, size]] = sizeRows(v.shape);
    return shapeName(v.shape) + ", " + sizeLabel.toLowerCase() + " " + size;
  }

  function medevacLabel(key) {
    const patient = PATIENT_FIELD.exec(key);
    if (patient) return "Patient " + patient[1] + ", " + (PATIENT_LABELS[patient[2]] || patient[2]);
    return MEDEVAC_FIELDS[key] || key.replace(/_/g, " ");
  }

  function medevacAnswer(key, value) {
    if (MEDEVAC_ANSWERS[key]) return MEDEVAC_ANSWERS[key][value] || value;
    return value === "true" ? "Yes" : value;
  }

  // The filled lines of a casualty report in the order a nine-line lists them, or no rows without one.
  function medevacRows(v) {
    if (!v.medevac) return [];
    const isFilled = (key) => {
      const value = v.medevac[key];
      if (value === undefined || value === "false" || key === REPORT_FLAG) return false;
      return value !== "0" || ZERO_IS_AN_ANSWER.includes(key);
    };
    const known = Object.keys(MEDEVAC_FIELDS);
    const others = Object.keys(v.medevac).filter((key) => !known.includes(key));
    const rows = [...known, ...others]
      .filter(isFilled)
      .map((key) => [medevacLabel(key), medevacAnswer(key, v.medevac[key])]);
    return rows.length ? [["Report", "CasEvac 9-line"], ...rows] : [];
  }

  window.MapDetails = { shapeRows: shapeRows, shapeSummary: shapeSummary, medevacRows: medevacRows };
})();
