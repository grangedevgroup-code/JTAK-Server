"use strict";

(function () {
  const TILE = 256;
  const MAX_LAT = 85.05112878;
  const MIN_ZOOM = 1;
  const MAX_ZOOM = 19;
  const EARTH_CIRCUMFERENCE_METERS = 40075016.686;

  // Where a new map opens, how far fitting a group of items may zoom, and how much of the view they may fill.
  const DEFAULT_LAT_DEGREES = 20;
  const MAX_FIT_ZOOM = 15;
  const FIT_VIEW_FRACTION = 0.8;
  const MAX_CACHED_TILES = 600;

  // Shape drawing in pixels, with a wider line for routes and selected shapes.
  const LINE_WIDTH_PX = { shape: 2, route: 3, min: 1.5, max: 10, selectedExtra: 1.5 };
  const MIN_SHAPE_RADIUS_PX = 2;
  const SHAPE_HIT_PX = 8;
  const ROUTE_COLOR = "#ffffff";
  // Dash and gap lengths as multiples of the line width, where a dot is a very short dash with round ends.
  const DASHED = { dash: 3, gap: 2 };
  const DOT_DASH_PX = 0.1;
  // The white dots on the points of a drawing in progress.
  const SKETCH_HANDLE_RADIUS_PX = 4;
  const SKETCH_HANDLE_COLOR = "#ffffff";
  // ATAK ends a range and bearing line in an open arrowhead of this length and spread.
  const ARROW_HEAD = { lengthPx: 11, spreadDegrees: 28 };
  // ATAK draws a dot at the center of these shapes, with the name above it.
  const CENTER_DOT_KINDS = new Set(["rectangle", "polygon", "circle", "ellipse", "range-ring"]);
  const WAYPOINT_LABEL_PRIORITY = 3;
  const HALF_PIXEL_PX = 0.5;

  // The color of each affiliation, which the legend shows as well.
  const AFFILIATION_COLORS = {
    friend: "#80e0ff",
    hostile: "#ff8080",
    neutral: "#aaffaa",
    unknown: "#ffff80",
    emergency: "#ff4d4f",
  };

  // Marker radii in pixels, how far past the view markers are still drawn, and the course line length.
  const MARKER_RADIUS_PX = { dot: 6, symbol: 11, emergency: 8 };
  // ATAK fits every 2525 frame into a square about this many pixels across.
  const SYMBOL_BOX_PX = 21.5;
  const SYMBOL_COURSE_COLOR = "#ffffff";
  // ATAK draws a vehicle model only once the map is closer than this, and a dot in its color at any zoom.
  const MAX_VEHICLE_METERS_PER_PX = 1.5;
  const VEHICLE_DOT_COLOR = "#ffffff";
  const POINT_HIT_PX = 14;
  const DEFAULT_SENSOR_FILL = "rgba(255,255,255,0.3)";
  const DEFAULT_SENSOR_STROKE = "#cccccc";
  const OFFSCREEN_MARGIN_PX = 50;
  const COURSE_LINE_PX = 18;
  // Items slower than this in meters per second draw no course line.
  const MIN_MOVING_SPEED_MPS = 0.5;
  // Compass courses start at north while canvas angles start at east.
  const NORTH_FROM_EAST_DEGREES = 90;

  // A pinch zooms one level in or out once the fingers move this much farther apart or closer.
  const PINCH_ZOOM_IN_RATIO = 1.5;
  const PINCH_ZOOM_OUT_RATIO = 0.66;

  function clampLat(lat) {
    return Math.max(-MAX_LAT, Math.min(MAX_LAT, lat));
  }

  function worldSize(z) {
    return TILE * Math.pow(2, z);
  }

  /* eslint-disable no-magic-numbers -- Web Mercator projection, the standard formulas for slippy map tiles. */
  function project(lat, lon, z) {
    const s = worldSize(z);
    const sin = Math.sin((clampLat(lat) * Math.PI) / 180);
    return [((lon + 180) / 360) * s, (0.5 - Math.log((1 + sin) / (1 - sin)) / (4 * Math.PI)) * s];
  }

  function unproject(x, y, z) {
    const s = worldSize(z);
    const n = Math.PI - (2 * Math.PI * y) / s;
    const lat = (180 / Math.PI) * Math.atan(0.5 * (Math.exp(n) - Math.exp(-n)));
    let lon = (x / s) * 360 - 180;
    lon = ((((lon + 180) % 360) + 360) % 360) - 180;
    return [lat, lon];
  }
  /* eslint-enable no-magic-numbers */

  class SlippyMap {
    constructor(canvas, opts) {
      opts = opts || {};
      this.canvas = canvas;
      this.ctx = canvas.getContext("2d");
      this.tileUrl = opts.tileUrl || "";
      this.tileFilter = opts.tileFilter || "none";
      this.dark = !!opts.dark;
      this.lat = opts.lat ?? DEFAULT_LAT_DEGREES;
      this.lon = opts.lon ?? 0;
      this.zoom = opts.zoom ?? 3;
      this.markers = [];
      this.tracks = [];
      this.selected = "";
      this.tiles = new Map();
      this.onselect = null;
      // The tool that takes taps, pointer moves and, when it draws by dragging, the drags that would pan the map.
      this.tool = null;
      this.toolDragging = false;
      // A drawing in progress, as a marker with a shape and the points to mark.
      this.sketch = null;
      this.usersAsSymbols = true;
      this.onmove = null;
      // Called after every redraw, so readouts can follow the view.
      this.onview = null;
      // Where the pointer is over the map in pixels, or null when it is elsewhere.
      this.pointerPx = null;
      this.pointers = new Map();
      this.dragged = false;
      this.pending = false;
      this.width = 0;
      this.height = 0;
      this.dpr = window.devicePixelRatio || 1;
      this.bind();
      this.resize();
      if (window.ResizeObserver) {
        this.observer = new ResizeObserver(() => this.resize());
        this.observer.observe(canvas);
      } else {
        window.addEventListener("resize", () => this.resize());
      }
    }

    destroy() {
      if (this.observer) this.observer.disconnect();
      this.tiles.clear();
      this.destroyed = true;
    }

    resize() {
      const r = this.canvas.getBoundingClientRect();
      this.dpr = window.devicePixelRatio || 1;
      this.width = Math.max(1, Math.round(r.width));
      this.height = Math.max(1, Math.round(r.height));
      this.canvas.width = Math.round(this.width * this.dpr);
      this.canvas.height = Math.round(this.height * this.dpr);
      this.zoom = Math.max(this.zoom, this.minZoom());
      this.keepInWorld();
      this.draw();
    }

    // The lowest zoom at which the world is at least as tall as the view.
    minZoom() {
      return Math.max(MIN_ZOOM, Math.ceil(Math.log2(this.height / TILE)));
    }

    // Moves the center so the top and bottom edges of the world never come into view.
    keepInWorld() {
      const size = worldSize(this.zoom);
      const half = Math.min(this.height / 2, size / 2);
      const [x, y] = this.center();
      const nearestY = Math.max(half, Math.min(size - half, y));
      if (nearestY !== y) [this.lat, this.lon] = unproject(x, nearestY, this.zoom);
    }

    center() {
      return project(this.lat, this.lon, this.zoom);
    }

    toScreen(lat, lon) {
      const [cx, cy] = this.center();
      const [x, y] = project(lat, lon, this.zoom);
      const s = worldSize(this.zoom);
      let dx = x - cx;
      if (dx > s / 2) dx -= s;
      if (dx < -s / 2) dx += s;
      return [this.width / 2 + dx, this.height / 2 + (y - cy)];
    }

    toLatLon(px, py) {
      const [cx, cy] = this.center();
      return unproject(cx + px - this.width / 2, cy + py - this.height / 2, this.zoom);
    }

    setView(lat, lon, zoom) {
      this.lat = clampLat(lat);
      this.lon = lon;
      if (zoom !== undefined) this.zoom = Math.max(this.minZoom(), Math.min(MAX_ZOOM, Math.round(zoom)));
      this.keepInWorld();
      this.draw();
    }

    zoomAt(delta, px, py) {
      const next = Math.max(this.minZoom(), Math.min(MAX_ZOOM, this.zoom + delta));
      if (next === this.zoom) return;
      if (px === undefined) {
        px = this.width / 2;
        py = this.height / 2;
      }
      const [lat, lon] = this.toLatLon(px, py);
      this.zoom = next;
      const [x, y] = project(lat, lon, this.zoom);
      const [clat, clon] = unproject(x - (px - this.width / 2), y - (py - this.height / 2), this.zoom);
      this.lat = clampLat(clat);
      this.lon = clon;
      this.keepInWorld();
      this.draw();
    }

    panBy(dx, dy) {
      const [cx, cy] = this.center();
      const [lat, lon] = unproject(cx - dx, cy - dy, this.zoom);
      this.lat = clampLat(lat);
      this.lon = lon;
      this.keepInWorld();
      this.draw();
    }

    fit(points, maxZoom) {
      const pts = points.filter(
        (p) => Number.isFinite(p.lat) && Number.isFinite(p.lon) && !(p.lat === 0 && p.lon === 0),
      );
      if (!pts.length) return false;
      let minLat = 90,
        maxLat = -90,
        minLon = 180,
        maxLon = -180;
      for (const p of pts) {
        minLat = Math.min(minLat, p.lat);
        maxLat = Math.max(maxLat, p.lat);
        minLon = Math.min(minLon, p.lon);
        maxLon = Math.max(maxLon, p.lon);
      }
      let z = maxZoom || MAX_FIT_ZOOM;
      for (; z > this.minZoom(); z--) {
        const [x1, y1] = project(maxLat, minLon, z);
        const [x2, y2] = project(minLat, maxLon, z);
        if (Math.abs(x2 - x1) < this.width * FIT_VIEW_FRACTION && Math.abs(y2 - y1) < this.height * FIT_VIEW_FRACTION)
          break;
      }
      this.setView((minLat + maxLat) / 2, (minLon + maxLon) / 2, z);
      return true;
    }

    setMarkers(list) {
      this.markers = list;
      this.draw();
    }

    setTracks(list) {
      this.tracks = list;
      this.draw();
    }

    setTileUrl(url) {
      this.tileUrl = url || "";
      this.tiles.clear();
      this.draw();
    }

    tileSrc(z, x, y) {
      const subs = "abc";
      return this.tileUrl
        .replace(/\{z\}/g, z)
        .replace(/\{x\}/g, x)
        .replace(/\{y\}/g, y)
        .replace(/\{-y\}/g, Math.pow(2, z) - 1 - y)
        .replace(/\{s\}/g, subs[(x + y) % subs.length]);
    }

    tile(z, x, y) {
      const key = z + "/" + x + "/" + y;
      let t = this.tiles.get(key);
      if (t) {
        this.tiles.delete(key);
        this.tiles.set(key, t);
        return t;
      }
      if (!this.tileUrl) return null;
      const img = new Image();
      t = { img: img, ok: false, failed: false };
      img.decoding = "async";
      img.referrerPolicy = "strict-origin-when-cross-origin";
      img.onload = () => {
        t.ok = true;
        this.draw();
      };
      img.onerror = () => {
        t.failed = true;
      };
      img.src = this.tileSrc(z, x, y);
      this.tiles.set(key, t);
      while (this.tiles.size > MAX_CACHED_TILES) {
        this.tiles.delete(this.tiles.keys().next().value);
      }
      return t;
    }

    draw() {
      if (this.pending || this.destroyed) return;
      this.pending = true;
      requestAnimationFrame(() => {
        this.pending = false;
        this.render();
      });
    }

    render() {
      const ctx = this.ctx;
      const w = this.width,
        h = this.height;
      ctx.setTransform(this.dpr, 0, 0, this.dpr, 0, 0);
      const pal = this.palette();
      ctx.fillStyle = pal.empty;
      ctx.fillRect(0, 0, w, h);
      ctx.filter = this.tileFilter;
      const z = this.zoom;
      const n = Math.pow(2, z);
      const [cx, cy] = this.center();
      const left = cx - w / 2,
        top = cy - h / 2;
      const x0 = Math.floor(left / TILE),
        x1 = Math.floor((left + w) / TILE);
      const y0 = Math.max(0, Math.floor(top / TILE)),
        y1 = Math.min(n - 1, Math.floor((top + h) / TILE));
      ctx.strokeStyle = pal.grid;
      ctx.lineWidth = 1;
      for (let ty = y0; ty <= y1; ty++) {
        for (let tx = x0; tx <= x1; tx++) {
          const wx = ((tx % n) + n) % n;
          const sx = Math.round(tx * TILE - left),
            sy = Math.round(ty * TILE - top);
          const t = this.tile(z, wx, ty);
          if (t && t.ok) {
            ctx.drawImage(t.img, sx, sy, TILE, TILE);
          } else {
            this.drawFallback(z, wx, ty, sx, sy);
          }
        }
      }
      ctx.filter = "none";
      if (top < 0) {
        ctx.fillStyle = pal.empty;
        ctx.fillRect(0, 0, w, -top);
      }
      if (top + h > n * TILE) {
        ctx.fillStyle = pal.empty;
        ctx.fillRect(0, n * TILE - top, w, top + h - n * TILE);
      }
      this.drawTracks();
      this.drawShapes();
      this.drawMarkers();
      if (this.onview) this.onview();
    }

    metersToPx(lat, meters) {
      return (meters * worldSize(this.zoom)) / (EARTH_CIRCUMFERENCE_METERS * Math.cos((clampLat(lat) * Math.PI) / 180));
    }

    shapePath(m) {
      const ctx = this.ctx;
      const sh = m.shape;
      ctx.beginPath();
      if (sh.radius) {
        const [x, y] = this.toScreen(m.lat, m.lon);
        const rx = Math.max(MIN_SHAPE_RADIUS_PX, this.metersToPx(m.lat, sh.radius));
        const ry = Math.max(MIN_SHAPE_RADIUS_PX, this.metersToPx(m.lat, sh.minor || sh.radius));
        ctx.ellipse(x, y, rx, ry, MapGeo.toRadians((sh.angle || 0) - NORTH_FROM_EAST_DEGREES), 0, Math.PI * 2);
        return;
      }
      for (const line of shapeLines(sh)) {
        line.forEach((p, i) => {
          const [x, y] = this.toScreen(p[0], p[1]);
          if (i === 0) ctx.moveTo(x, y);
          else ctx.lineTo(x, y);
        });
      }
      if (sh.closed) ctx.closePath();
    }

    shapeLineWidth(sh, isSelected) {
      const wanted = sh.width || (sh.route ? LINE_WIDTH_PX.route : LINE_WIDTH_PX.shape);
      const extra = isSelected ? LINE_WIDTH_PX.selectedExtra : 0;
      return Math.min(Math.max(wanted, LINE_WIDTH_PX.min), LINE_WIDTH_PX.max) + extra;
    }

    drawShapes() {
      const ctx = this.ctx;
      const pal = this.palette();
      this.shapeLabels = [];
      ctx.lineJoin = "round";
      ctx.lineCap = "round";
      for (const m of this.markers) {
        if (m.v && m.v.sensor) this.drawSensor(m, m.v.sensor);
        if (m.shape) this.drawShape(m, pal);
      }
      if (this.sketch) this.drawSketch(pal);
    }

    // Draws one drawing the way ATAK does, in its own colors.
    drawShape(m, pal) {
      const ctx = this.ctx;
      const sh = m.shape;
      const color = withAlpha(sh.stroke, 1) || (sh.route ? ROUTE_COLOR : pal.text);
      const width = this.shapeLineWidth(sh, m.uid === this.selected);
      this.shapePath(m);
      if (sh.closed && isVisible(sh.fill)) {
        ctx.fillStyle = sh.fill;
        ctx.fill();
      }
      ctx.strokeStyle = color;
      ctx.lineWidth = width;
      ctx.setLineDash(dashPattern(sh.dash, width));
      ctx.stroke();
      ctx.setLineDash([]);
      if (sh.kind === "range-bearing") this.drawRangeBearing(sh, color, width);
      if (sh.route) this.drawWaypoints(sh, color);
      if (sh.labels && sh.radius && sh.kind !== "ellipse") this.drawRadiusLabel(m);
    }

    drawSketch(pal) {
      if (this.sketch.marker) this.drawShape(this.sketch.marker, pal);
      for (const [lat, lon] of this.sketch.handles) {
        const [x, y] = this.toScreen(lat, lon);
        TakPoints.disc(this.ctx, x, y, SKETCH_HANDLE_RADIUS_PX, SKETCH_HANDLE_COLOR);
      }
    }

    // Draws the open arrowhead of a range and bearing line, and its readout once the line is long enough to hold it.
    drawRangeBearing(sh, color, width) {
      const ctx = this.ctx;
      const [start, end] = sh.points.map((p) => this.toScreen(p[0], p[1]));
      const heading = Math.atan2(end[1] - start[1], end[0] - start[0]);
      const headLength = ARROW_HEAD.lengthPx + width;
      const spread = MapGeo.toRadians(ARROW_HEAD.spreadDegrees);
      ctx.beginPath();
      for (const angle of [heading - spread, heading + spread]) {
        ctx.moveTo(end[0], end[1]);
        ctx.lineTo(end[0] - Math.cos(angle) * headLength, end[1] - Math.sin(angle) * headLength);
      }
      ctx.stroke();

      const isLeftToRight = Math.abs(heading) <= Math.PI / 2;
      const arrow = isLeftToRight ? "→ " : "← ";
      const bearing = MapGeo.bearingText(sh.shownBearing, sh.northRef);
      const text = arrow + bearing + "   " + MapGeo.rangeText(sh.range, sh.units);
      const box = TakPoints.labelBox(ctx, text, 0, 0);
      const lineLength = Math.hypot(end[0] - start[0], end[1] - start[1]);
      if (lineLength < box.x1 - box.x0 + headLength * 2) return;
      ctx.save();
      ctx.translate((start[0] + end[0]) / 2, (start[1] + end[1]) / 2);
      ctx.rotate(isLeftToRight ? heading : heading + Math.PI);
      TakPoints.drawLabel(ctx, text, 0, TakPoints.LABEL.height / 2, null);
      ctx.restore();
    }

    drawWaypoints(sh, color) {
      const r = TakPoints.RADIUS_PX.waypoint;
      sh.points.forEach((p, i) => {
        const [x, y] = this.toScreen(p[0], p[1]);
        TakPoints.disc(this.ctx, x, y, r, color);
        const name = sh.names && sh.names[i];
        const bottom = y - r - TakPoints.LABEL.gap;
        if (name) this.shapeLabels.push({ text: name, x: x, bottom: bottom, p: WAYPOINT_LABEL_PRIORITY });
      });
    }

    // Writes a circle's radius on the bottom of its ring once the ring is wider than the text, as ATAK does.
    drawRadiusLabel(m) {
      const [x, y] = this.toScreen(m.lat, m.lon);
      const r = this.metersToPx(m.lat, m.shape.radius);
      const text = MapGeo.rangeText(m.shape.radius, "metric");
      const box = TakPoints.labelBox(this.ctx, text, x, y);
      if (r < box.x1 - box.x0) return;
      TakPoints.drawLabel(this.ctx, text, x, y + r + TakPoints.LABEL.height / 2, null);
    }

    // Draws a sensor's field of view as a wedge from the sensor out to its range.
    drawSensor(m, sensor) {
      const ctx = this.ctx;
      const [x, y] = this.toScreen(m.lat, m.lon);
      const r = this.metersToPx(m.lat, sensor.range);
      const start = MapGeo.toRadians(sensor.azimuth - sensor.fov / 2 - NORTH_FROM_EAST_DEGREES);
      const end = MapGeo.toRadians(sensor.azimuth + sensor.fov / 2 - NORTH_FROM_EAST_DEGREES);
      ctx.beginPath();
      ctx.moveTo(x, y);
      ctx.arc(x, y, r, start, end);
      ctx.closePath();
      ctx.fillStyle = sensor.fill || DEFAULT_SENSOR_FILL;
      ctx.fill();
      ctx.strokeStyle = withAlpha(sensor.stroke, 1) || DEFAULT_SENSOR_STROKE;
      ctx.lineWidth = 1;
      ctx.stroke();
    }

    drawFallback(z, x, y, sx, sy) {
      const ctx = this.ctx;
      for (let dz = 1; dz <= 4 && z - dz >= 0; dz++) {
        const f = Math.pow(2, dz);
        const key = z - dz + "/" + Math.floor(x / f) + "/" + Math.floor(y / f);
        const t = this.tiles.get(key);
        if (t && t.ok) {
          const size = TILE / f;
          ctx.drawImage(t.img, (x % f) * size, (y % f) * size, size, size, sx, sy, TILE, TILE);
          return;
        }
      }
      ctx.strokeRect(sx + HALF_PIXEL_PX, sy + HALF_PIXEL_PX, TILE, TILE);
    }

    palette() {
      return this.dark
        ? {
            empty: "#1a1a1d",
            grid: "#2a2a2e",
            halo: "rgba(17,17,19,0.92)",
            text: "#f2f2f2",
            ink: "#111113",
            track: "#dad4bc",
            select: "#f2f2f2",
          }
        : {
            empty: "#e7e7e5",
            grid: "#d2d2d0",
            halo: "rgba(255,255,255,0.95)",
            text: "#161618",
            ink: "#161618",
            track: "#6e6650",
            select: "#161618",
          };
    }

    setStyle(tileFilter, dark) {
      this.tileFilter = tileFilter || "none";
      this.dark = !!dark;
      this.draw();
    }

    drawTracks() {
      const ctx = this.ctx;
      const pal = this.palette();
      ctx.lineJoin = "round";
      ctx.lineCap = "round";
      for (const tr of this.tracks) {
        if (!tr.points || tr.points.length < 2) continue;
        ctx.beginPath();
        tr.points.forEach((p, i) => {
          const [x, y] = this.toScreen(p.lat, p.lon);
          if (i === 0) ctx.moveTo(x, y);
          else ctx.lineTo(x, y);
        });
        ctx.strokeStyle = pal.halo;
        ctx.lineWidth = 5;
        ctx.stroke();
        ctx.strokeStyle = pal.track;
        ctx.lineWidth = 2;
        ctx.stroke();
      }
    }

    shape(kind, x, y, r) {
      const ctx = this.ctx;
      ctx.beginPath();
      switch (kind) {
        case "hostile":
          ctx.moveTo(x, y - r - 1);
          ctx.lineTo(x + r + 1, y);
          ctx.lineTo(x, y + r + 1);
          ctx.lineTo(x - r - 1, y);
          ctx.closePath();
          break;
        case "neutral":
          ctx.rect(x - r, y - r, r * 2, r * 2);
          break;
        case "point":
          ctx.moveTo(x - r, y - r);
          ctx.lineTo(x + r, y + r);
          ctx.moveTo(x + r, y - r);
          ctx.lineTo(x - r, y + r);
          return;
        default:
          ctx.arc(x, y, r, 0, Math.PI * 2);
      }
    }

    leader(x, y, r, course, pal) {
      const ctx = this.ctx;
      const a = ((course - NORTH_FROM_EAST_DEGREES) * Math.PI) / 180;
      ctx.beginPath();
      ctx.moveTo(x + Math.cos(a) * (r + 1), y + Math.sin(a) * (r + 1));
      ctx.lineTo(x + Math.cos(a) * (r + COURSE_LINE_PX), y + Math.sin(a) * (r + COURSE_LINE_PX));
      ctx.lineCap = "round";
      ctx.strokeStyle = pal.halo;
      ctx.lineWidth = 5;
      ctx.stroke();
      ctx.strokeStyle = pal.text;
      ctx.lineWidth = 2;
      ctx.stroke();
    }

    // Draws every point and puts each name in a box above its icon, as ATAK does, skipping names that would overlap.
    drawMarkers() {
      const ctx = this.ctx;
      const pal = this.palette();
      const fill = AFFILIATION_COLORS;
      const font = "'Atkinson Hyperlegible Next', system-ui, sans-serif";
      const rank = { emergency: 0, medevac: 0, friend: 1, hostile: 1, unknown: 2, point: 3, neutral: 4 };
      const sorted = this.markers.slice().sort((a, b) => (a.kind === "emergency") - (b.kind === "emergency"));
      const labels = this.shapeLabels.slice();
      const redraw = () => this.draw();
      for (const m of sorted) {
        if (!Number.isFinite(m.lat) || !Number.isFinite(m.lon)) continue;
        const [x, y] = this.toScreen(m.lat, m.lon);
        const margin = OFFSCREEN_MARGIN_PX;
        if (x < -margin || y < -margin || x > this.width + margin || y > this.height + margin) continue;
        const v = m.v || {};
        const priority = m.uid === this.selected ? -1 : (rank[m.kind] ?? 3);
        const nameAbove = (top) => {
          if (m.label && !v.hideLabel)
            labels.push({ text: m.label, x: x, bottom: y - top - TakPoints.LABEL.gap, p: priority });
        };
        if (m.kind === "shape") {
          const dotColor = withAlpha(m.shape.stroke, 1) || pal.text;
          if (CENTER_DOT_KINDS.has(m.shape.kind)) {
            nameAbove(TakPoints.disc(ctx, x, y, TakPoints.RADIUS_PX.center, dotColor));
          }
          continue;
        }
        if (v.model && Vehicles.find(v.model.name)) {
          const reach = this.drawVehicle(m, v.model, x, y);
          if (m.uid === this.selected) this.selectionBox(x, y, reach, pal);
          nameAbove(TakPoints.RADIUS_PX.center);
          continue;
        }
        if (m.uid === this.selected) this.selectionBox(x, y, MARKER_RADIUS_PX.symbol, pal);
        const style = TakPoints.styleOf(v, { usersAsSymbols: this.usersAsSymbols });
        const drawn = style && TakPoints.draw(ctx, style, m, x, y, redraw);
        if (drawn) {
          if (!drawn.named) nameAbove(drawn.top);
          continue;
        }
        const typ = m.type || v.type || "";
        const milsym =
          this.symbology !== "simple" &&
          (m.kind === "friend" || m.kind === "hostile" || m.kind === "neutral" || m.kind === "unknown") &&
          typ.startsWith("a-");
        let r = milsym ? MARKER_RADIUS_PX.symbol : MARKER_RADIUS_PX.dot;
        if (m.kind === "emergency") r = MARKER_RADIUS_PX.emergency;
        if (milsym) {
          const frame = MilSym.draw(ctx, typ, x, y, MilSym.fitSize(typ, SYMBOL_BOX_PX), pal.ink);
          if (frame && TakPoints.isMoving(m)) {
            TakPoints.courseWedge(ctx, x, y, TakPoints.frameReach(frame, m.course), m.course, SYMBOL_COURSE_COLOR);
          }
          nameAbove(frame ? -frame.top : r);
          continue;
        }
        this.shape(m.kind, x, y, r);
        if (m.kind === "point") {
          ctx.strokeStyle = pal.halo;
          ctx.lineWidth = 5;
          ctx.stroke();
          ctx.strokeStyle = pal.text;
          ctx.lineWidth = 2;
          ctx.stroke();
        } else {
          ctx.fillStyle = fill[m.kind] || fill.unknown;
          ctx.fill();
          ctx.strokeStyle = pal.ink;
          ctx.lineWidth = 1.5;
          ctx.stroke();
          if (m.kind === "emergency") {
            ctx.beginPath();
            ctx.arc(x, y, r + 4, 0, Math.PI * 2);
            ctx.strokeStyle = fill.emergency;
            ctx.lineWidth = 2;
            ctx.stroke();
            ctx.fillStyle = "#ffffff";
            ctx.textAlign = "center";
            ctx.textBaseline = "middle";
            ctx.font = "700 11px " + font;
            ctx.fillText("!", x, y + HALF_PIXEL_PX);
          } else if (m.kind === "unknown") {
            ctx.fillStyle = pal.ink;
            ctx.textAlign = "center";
            ctx.textBaseline = "middle";
            ctx.font = "700 9px " + font;
            ctx.fillText("?", x, y + HALF_PIXEL_PX);
          }
          if (Number.isFinite(m.course) && m.speed > MIN_MOVING_SPEED_MPS) this.leader(x, y, r, m.course, pal);
        }
        nameAbove(m.kind === "emergency" ? r + 4 : r);
      }
      labels.sort((a, b) => a.p - b.p);
      const placed = [];
      for (const l of labels) {
        const box = TakPoints.labelBox(ctx, l.text, l.x, l.bottom);
        if (placed.some((b) => box.x0 < b.x1 && box.x1 > b.x0 && box.y0 < b.y1 && box.y1 > b.y0)) continue;
        placed.push(box);
        TakPoints.drawLabel(ctx, l.text, l.x, l.bottom, null);
      }
    }

    // Draws an ATAK vehicle model from above at its real size and returns how far it reaches in pixels.
    drawVehicle(m, model, x, y) {
      const pxPerMeter = this.metersToPx(m.lat, 1);
      const reach = Vehicles.reachPx(model.name, pxPerMeter);
      if (1 / pxPerMeter <= MAX_VEHICLE_METERS_PER_PX) {
        const look = { tint: model.fill, outline: model.outline, stroke: model.stroke, weight: model.weight };
        Vehicles.draw(this.ctx, model.name, x, y, pxPerMeter, m.course, look);
      }
      const dot = TakPoints.disc(
        this.ctx,
        x,
        y,
        TakPoints.RADIUS_PX.center,
        withAlpha(model.stroke, 1) || VEHICLE_DOT_COLOR,
      );
      return Math.max(reach, dot);
    }

    // How far from its center a tap still picks a point, wider for a vehicle model drawn larger than its icon.
    hitRadius(m) {
      const model = m.v && m.v.model;
      if (!model) return POINT_HIT_PX;
      return Math.max(POINT_HIT_PX, Vehicles.reachPx(model.name, this.metersToPx(m.lat, 1)));
    }

    selectionBox(x, y, r, pal) {
      const ctx = this.ctx;
      ctx.beginPath();
      ctx.rect(x - r - 6, y - r - 6, (r + 6) * 2, (r + 6) * 2);
      ctx.strokeStyle = pal.select;
      ctx.lineWidth = 1.5;
      ctx.setLineDash([4, 3]);
      ctx.stroke();
      ctx.setLineDash([]);
    }

    hit(px, py) {
      let best = null,
        bestD = Infinity;
      for (const m of this.markers) {
        if (m.shape && !CENTER_DOT_KINDS.has(m.shape.kind)) continue;
        const [x, y] = this.toScreen(m.lat, m.lon);
        const d = Math.hypot(x - px, y - py);
        if (d <= this.hitRadius(m) && d <= bestD) {
          best = m;
          bestD = d;
        }
      }
      if (best) return best;
      bestD = SHAPE_HIT_PX ** 2;
      for (const m of this.markers) {
        const sh = m.shape;
        if (!sh) continue;
        let d = Infinity;
        if (sh.radius) {
          const [x, y] = this.toScreen(m.lat, m.lon);
          const r = this.metersToPx(m.lat, sh.radius);
          const c = Math.hypot(px - x, py - y);
          d = c <= r ? 0 : (c - r) * (c - r);
        } else {
          for (const line of shapeLines(sh)) {
            const pts = line.map((p) => this.toScreen(p[0], p[1]));
            if (sh.closed) pts.push(pts[0]);
            for (let i = 1; i < pts.length; i++) d = Math.min(d, segDist2(px, py, pts[i - 1], pts[i]));
            if (sh.closed && isVisible(sh.fill) && inPoly(px, py, pts)) d = 0;
          }
        }
        if (d <= bestD) {
          best = m;
          bestD = d;
        }
      }
      return best;
    }

    // Hands a tap to the active map tool, or selects what is under it.
    tap(px, py) {
      const [lat, lon] = this.toLatLon(px, py);
      if (this.tool) {
        this.tool.tap(lat, lon);
        return;
      }
      const m = this.hit(px, py);
      this.selected = m ? m.uid : "";
      this.draw();
      if (this.onselect) this.onselect(m, lat, lon);
    }

    endToolDrag() {
      if (!this.toolDragging) return;
      this.toolDragging = false;
      if (this.tool) this.tool.dragEnd();
    }

    local(ev) {
      const r = this.canvas.getBoundingClientRect();
      return [ev.clientX - r.left, ev.clientY - r.top];
    }

    bind() {
      const c = this.canvas;
      let last = null;
      let pinch = null;
      c.addEventListener("pointerdown", (ev) => {
        c.setPointerCapture(ev.pointerId);
        this.pointers.set(ev.pointerId, this.local(ev));
        this.dragged = false;
        if (this.pointers.size === 2) {
          this.endToolDrag();
          const [a, b] = [...this.pointers.values()];
          pinch = { d: Math.hypot(a[0] - b[0], a[1] - b[1]) };
        }
        last = this.local(ev);
        if (this.tool && this.tool.drags && this.pointers.size === 1) {
          this.toolDragging = true;
          this.tool.dragStart(...this.toLatLon(last[0], last[1]));
        }
      });
      c.addEventListener("pointerleave", () => {
        this.pointerPx = null;
      });
      c.addEventListener("pointermove", (ev) => {
        const p = this.local(ev);
        this.pointerPx = p;
        if (this.onmove) {
          const [lat, lon] = this.toLatLon(p[0], p[1]);
          this.onmove(lat, lon);
        }
        if (this.toolDragging && this.pointers.has(ev.pointerId)) {
          this.tool.drag(...this.toLatLon(p[0], p[1]));
          return;
        }
        if (this.tool && this.pointers.size === 0) this.tool.hover(...this.toLatLon(p[0], p[1]));
        if (!this.pointers.has(ev.pointerId)) return;
        this.pointers.set(ev.pointerId, p);
        if (this.pointers.size === 2 && pinch) {
          const [a, b] = [...this.pointers.values()];
          const d = Math.hypot(a[0] - b[0], a[1] - b[1]);
          const mid = [(a[0] + b[0]) / 2, (a[1] + b[1]) / 2];
          if (d / pinch.d > PINCH_ZOOM_IN_RATIO) {
            this.zoomAt(1, mid[0], mid[1]);
            pinch.d = d;
          } else if (d / pinch.d < PINCH_ZOOM_OUT_RATIO) {
            this.zoomAt(-1, mid[0], mid[1]);
            pinch.d = d;
          }
          this.dragged = true;
          return;
        }
        if (last) {
          const dx = p[0] - last[0],
            dy = p[1] - last[1];
          if (Math.abs(dx) + Math.abs(dy) > 2 || this.dragged) {
            this.dragged = true;
            c.classList.add("dragging");
            this.panBy(dx, dy);
            last = p;
          }
        }
      });
      const end = (ev) => {
        const wasDrag = this.dragged;
        this.pointers.delete(ev.pointerId);
        if (this.pointers.size < 2) pinch = null;
        c.classList.remove("dragging");
        if (this.toolDragging) {
          this.endToolDrag();
          last = null;
          return;
        }
        if (ev.type === "pointerup" && !wasDrag && this.pointers.size === 0) {
          const p = this.local(ev);
          this.tap(p[0], p[1]);
        }
        if (this.pointers.size === 0) last = null;
        else last = [...this.pointers.values()][0];
      };
      c.addEventListener("pointerup", end);
      c.addEventListener("pointercancel", end);
      let wheelAcc = 0;
      c.addEventListener(
        "wheel",
        (ev) => {
          ev.preventDefault();
          wheelAcc += ev.deltaY;
          if (Math.abs(wheelAcc) >= 60) {
            const p = this.local(ev);
            this.zoomAt(wheelAcc < 0 ? 1 : -1, p[0], p[1]);
            wheelAcc = 0;
          }
        },
        { passive: false },
      );
      c.addEventListener("dblclick", (ev) => {
        if (this.tool) return;
        const p = this.local(ev);
        this.zoomAt(ev.shiftKey ? -1 : 1, p[0], p[1]);
      });
    }
  }

  // Gives a color from the server another opacity, or returns nothing for a missing or fully clear one.
  function withAlpha(color, alpha) {
    const channels = /^rgba\((\d+,\d+,\d+),([\d.]+)\)$/.exec(color || "");
    if (!channels || Number(channels[2]) === 0) return "";
    return "rgba(" + channels[1] + "," + alpha + ")";
  }

  // Says whether a color from the server can be seen, which a fully clear one cannot.
  function isVisible(color) {
    return Boolean(withAlpha(color, 1));
  }

  // The lines a shape is drawn with, where only freehand drawings have more than one.
  function shapeLines(sh) {
    return sh.lines || [sh.points];
  }

  function dashPattern(dash, width) {
    if (dash === "dashed") return [width * DASHED.dash, width * DASHED.gap];
    if (dash === "dotted") return [DOT_DASH_PX, width * DASHED.gap];
    return [];
  }

  function segDist2(px, py, a, b) {
    const dx = b[0] - a[0],
      dy = b[1] - a[1];
    const l = dx * dx + dy * dy;
    let t = l ? ((px - a[0]) * dx + (py - a[1]) * dy) / l : 0;
    t = Math.max(0, Math.min(1, t));
    const x = a[0] + t * dx - px,
      y = a[1] + t * dy - py;
    return x * x + y * y;
  }

  function inPoly(px, py, pts) {
    let inside = false;
    for (let i = 0, j = pts.length - 1; i < pts.length; j = i++) {
      const [xi, yi] = pts[i],
        [xj, yj] = pts[j];
      if (yi > py !== yj > py && px < ((xj - xi) * (py - yi)) / (yj - yi) + xi) inside = !inside;
    }
    return inside;
  }

  SlippyMap.affiliation = function (type) {
    if (!type) return "unknown";
    if (type.startsWith("b-r-f-h-c")) return "medevac";
    if (type.startsWith("b-a-")) return "emergency";
    if (type.startsWith("a-") && type.length > 2) {
      const a = type[2];
      if (a === "f" || a === "a") return "friend";
      if (a === "h" || a === "s" || a === "j" || a === "k") return "hostile";
      if (a === "n") return "neutral";
      return "unknown";
    }
    return "point";
  };

  SlippyMap.AFFILIATION_COLORS = AFFILIATION_COLORS;

  window.SlippyMap = SlippyMap;
})();
