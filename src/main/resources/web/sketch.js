"use strict";

(function () {
  // Drawings in progress on the map, built up from taps and drags.

  // How each drawing is made, by a set number of taps, by taps until it is finished, or by dragging.
  const TOOLS = {
    rectangle: { taps: 2, isClosed: true },
    polygon: { minPoints: 3, isClosed: true },
    line: { minPoints: 2 },
    freehand: { drags: true },
    circle: { taps: 2, isClosed: true },
    ellipse: { taps: 3, isClosed: true },
    "range-ring": { taps: 2, isClosed: true },
    "range-bearing": { taps: 2 },
    route: { minPoints: 2 },
  };

  const MIN_ELLIPSE_WIDTH_METERS = 1;

  // The four corners of the box between two opposite corners, going around.
  function boxCorners(a, b) {
    return [a, [a[0], b[1]], b, [b[0], a[1]]];
  }

  // How far a point lies to the side of a line through the center along the given bearing.
  function sideOffsetMeters(center, axisBearing, point) {
    const offAxis = MapGeo.toRadians(MapGeo.bearingDegrees(center, point) - axisBearing);
    return Math.abs(MapGeo.distanceMeters(center, point) * Math.sin(offAxis));
  }

  function circleGeometry([center, edge]) {
    return { points: [center], radius: MapGeo.distanceMeters(center, edge) };
  }

  // An ellipse from its center, the end of its long axis and a point to the side, half as wide until that is placed.
  function ellipseGeometry([center, axisEnd, side]) {
    const angle = MapGeo.bearingDegrees(center, axisEnd);
    const radius = MapGeo.distanceMeters(center, axisEnd);
    const width = side ? sideOffsetMeters(center, angle, side) : radius / 2;
    return { points: [center], radius: radius, minor: Math.max(width, MIN_ELLIPSE_WIDTH_METERS), angle: angle };
  }

  // The kinds whose shape follows from two or more taps instead of being the taps themselves.
  const GEOMETRY = {
    rectangle: ([a, b]) => ({ points: boxCorners(a, b) }),
    circle: circleGeometry,
    "range-ring": circleGeometry,
    ellipse: ellipseGeometry,
    "range-bearing": ([start, end]) => ({ points: [start, end] }),
  };

  class Sketch {
    constructor(kind, look) {
      this.kind = kind;
      this.tool = TOOLS[kind];
      this.look = look;
      this.points = [];
      this.lines = [];
      this.stroke = null;
      this.hoverPoint = null;
    }

    get drags() {
      return Boolean(this.tool.drags);
    }

    // Adds a tapped point.
    tap(lat, lon) {
      if (!this.drags) this.points.push([lat, lon]);
    }

    // Says whether a tool with a set number of taps now has them all.
    isComplete() {
      return Boolean(this.tool.taps) && this.points.length >= this.tool.taps;
    }

    hover(lat, lon) {
      this.hoverPoint = [lat, lon];
    }

    startStroke(lat, lon) {
      this.stroke = [[lat, lon]];
      this.lines.push(this.stroke);
    }

    extendStroke(lat, lon) {
      if (this.stroke) this.stroke.push([lat, lon]);
    }

    endStroke() {
      const isSinglePoint = this.stroke && this.stroke.length === 1;
      if (isSinglePoint) this.lines.pop();
      this.stroke = null;
    }

    undo() {
      if (this.drags) this.lines.pop();
      else this.points.pop();
    }

    isEmpty() {
      return this.handles().length === 0;
    }

    // Says whether there is enough to save.
    isReady() {
      if (this.drags) return this.lines.length > 0;
      return this.points.length >= (this.tool.taps || this.tool.minPoints);
    }

    // The points placed so far and the pointer, so the drawing follows the pointer until the next tap.
    withHover() {
      const canFollow = this.hoverPoint && !this.drags && !this.isComplete();
      return canFollow ? [...this.points, this.hoverPoint] : this.points;
    }

    // The points and sizes of the drawing as the server takes them, or null before there is a shape.
    geometry(points = this.points) {
      if (this.drags) return this.lines.length ? { lines: this.lines.map((line) => line.slice()) } : null;
      const shaped = GEOMETRY[this.kind];
      if (shaped) return points.length >= 2 ? shaped(points) : null;
      return points.length ? { points: points.slice() } : null;
    }

    // A marker the map draws like a saved drawing, or null before there is a shape.
    preview(shownBearing) {
      const geometry = this.geometry(this.withHover());
      if (!geometry) return null;
      const hasArea = !this.tool.minPoints || geometry.points.length >= this.tool.minPoints;
      const shape = Object.assign({ kind: this.kind, route: this.kind === "route", labels: true }, this.look, geometry);
      shape.closed = Boolean(this.tool.isClosed) && hasArea;
      if (this.kind === "range-bearing") {
        const [start, end] = geometry.points;
        shape.range = MapGeo.distanceMeters(start, end);
        shape.bearing = MapGeo.bearingDegrees(start, end);
        shape.shownBearing = shownBearing(shape.bearing);
      }
      const [lat, lon] = geometry.points ? geometry.points[0] : geometry.lines[0][0];
      return { uid: "sketch", lat: lat, lon: lon, shape: shape };
    }

    // The points the map marks, which are every tap or the start of each stroke.
    handles() {
      return this.drags ? this.lines.map((line) => line[0]) : this.points;
    }
  }

  window.MapSketch = { TOOLS: TOOLS, Sketch: Sketch };
})();
