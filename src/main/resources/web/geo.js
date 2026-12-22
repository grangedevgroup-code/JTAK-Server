"use strict";

(function () {
  // Distances, bearings, areas and grid references on the earth, and the text the map shows for them.

  // The mean earth radius, so lengths match the ones the server measures.
  const EARTH_RADIUS_METERS = 6371008.8;
  const HALF_TURN_DEGREES = 180;
  const FULL_TURN_DEGREES = 360;

  const METERS_PER_KM = 1000;
  const METERS_PER_MILE = 1609.344;
  const METERS_PER_FOOT = 0.3048;
  const METERS_PER_NAUTICAL_MILE = 1852;
  const SQUARE_METERS_PER_HECTARE = 10000;
  const SQUARE_METERS_PER_ACRE = 4046.8564224;

  // Numbers below these keep two decimals and one decimal, and larger ones are whole.
  const TWO_DECIMALS_BELOW = 10;
  const ONE_DECIMAL_BELOW = 100;

  // ATAK marks a bearing with the north it is measured from, which is true north unless stated.
  const NORTH_LETTERS = { magnetic: "M", grid: "G" };
  const TRUE_NORTH_LETTER = "T";

  const WGS84_RADIUS_METERS = 6378137;
  const WGS84_FLATTENING = 1 / 298.257223563;
  const UTM_SCALE = 0.9996;

  function toRadians(degrees) {
    return (degrees * Math.PI) / HALF_TURN_DEGREES;
  }

  function toDegrees(radians) {
    return (radians * HALF_TURN_DEGREES) / Math.PI;
  }

  function normalizeDegrees(degrees) {
    return ((degrees % FULL_TURN_DEGREES) + FULL_TURN_DEGREES) % FULL_TURN_DEGREES;
  }

  // Great circle distance between two [lat, lon] points, by the haversine formula.
  function distanceMeters(from, to) {
    const halfLat = toRadians(to[0] - from[0]) / 2;
    const halfLon = toRadians(to[1] - from[1]) / 2;
    const cosines = Math.cos(toRadians(from[0])) * Math.cos(toRadians(to[0]));
    const haversine = Math.sin(halfLat) ** 2 + cosines * Math.sin(halfLon) ** 2;
    return 2 * EARTH_RADIUS_METERS * Math.asin(Math.sqrt(Math.min(1, haversine)));
  }

  // True bearing from one [lat, lon] point toward another.
  function bearingDegrees(from, to) {
    const fromLat = toRadians(from[0]);
    const toLat = toRadians(to[0]);
    const lonStep = toRadians(to[1] - from[1]);
    const east = Math.sin(lonStep) * Math.cos(toLat);
    const north = Math.cos(fromLat) * Math.sin(toLat) - Math.sin(fromLat) * Math.cos(toLat) * Math.cos(lonStep);
    return normalizeDegrees(toDegrees(Math.atan2(east, north)));
  }

  function pathMeters(points) {
    return points.slice(1).reduce((total, point, i) => total + distanceMeters(points[i], point), 0);
  }

  // Two opposite corners of the box that holds a circle.
  function cornersAround([lat, lon], radiusMeters) {
    const latSpan = toDegrees(radiusMeters / EARTH_RADIUS_METERS);
    const lonSpan = latSpan / Math.cos(toRadians(lat));
    return [
      [lat - latSpan, lon - lonSpan],
      [lat + latSpan, lon + lonSpan],
    ];
  }

  // Area inside a ring of [lat, lon] points on a sphere, by the trapezoid rule on the sines of the latitudes.
  function areaSquareMeters(points) {
    const strip = (from, to) => {
      const width = toRadians(to[1] - from[1]);
      return width * (2 + Math.sin(toRadians(from[0])) + Math.sin(toRadians(to[0])));
    };
    const total = points.reduce((sum, point, i) => sum + strip(point, points[(i + 1) % points.length]), 0);
    return Math.abs((total * EARTH_RADIUS_METERS ** 2) / 2);
  }

  /* eslint-disable no-magic-numbers -- The standard transverse Mercator series and the MGRS letter tables. */
  function utmZone(lat, lon) {
    const isSouthernNorway = lat >= 56 && lat < 64 && lon >= 3 && lon < 12;
    if (isSouthernNorway) return 32;
    const isSvalbard = lat >= 72 && lon >= 0 && lon < 42;
    if (isSvalbard) return [31, 33, 35, 37][Math.floor((lon + 3) / 12)];
    return Math.min(60, Math.floor((lon + 180) / 6) + 1);
  }

  function meridianArcMeters(latRadians, e2) {
    const e4 = e2 ** 2;
    const e6 = e2 ** 3;
    return (
      WGS84_RADIUS_METERS *
      ((1 - e2 / 4 - (3 * e4) / 64 - (5 * e6) / 256) * latRadians -
        ((3 * e2) / 8 + (3 * e4) / 32 + (45 * e6) / 1024) * Math.sin(2 * latRadians) +
        ((15 * e4) / 256 + (45 * e6) / 1024) * Math.sin(4 * latRadians) -
        ((35 * e6) / 3072) * Math.sin(6 * latRadians))
    );
  }

  function toUtm(lat, lon) {
    const zone = utmZone(lat, lon);
    const e2 = WGS84_FLATTENING * (2 - WGS84_FLATTENING);
    const ep2 = e2 / (1 - e2);
    const latRadians = toRadians(lat);
    const n = WGS84_RADIUS_METERS / Math.sqrt(1 - e2 * Math.sin(latRadians) ** 2);
    const t = Math.tan(latRadians) ** 2;
    const c = ep2 * Math.cos(latRadians) ** 2;
    const a = Math.cos(latRadians) * toRadians(lon - (zone * 6 - 183));
    const eastSeries = a + ((1 - t + c) * a ** 3) / 6 + ((5 - 18 * t + t ** 2 + 72 * c - 58 * ep2) * a ** 5) / 120;
    const northSeries =
      a ** 2 / 2 +
      ((5 - t + 9 * c + 4 * c ** 2) * a ** 4) / 24 +
      ((61 - 58 * t + t ** 2 + 600 * c - 330 * ep2) * a ** 6) / 720;
    const north = UTM_SCALE * (meridianArcMeters(latRadians, e2) + n * Math.tan(latRadians) * northSeries);
    return { zone: zone, east: UTM_SCALE * n * eastSeries + 500000, north: lat < 0 ? north + 10000000 : north };
  }

  // Writes a position as an MGRS reference to the meter, or nothing near the poles where UTM does not reach.
  function toMgrs(lat, lon) {
    const isCovered = Number.isFinite(lat) && Number.isFinite(lon) && lat >= -80 && lat <= 84;
    if (!isCovered) return "";
    const { zone, east, north } = toUtm(lat, normalizeDegrees(lon + 180) - 180);
    const band = "CDEFGHJKLMNPQRSTUVWXX"[Math.floor((lat + 80) / 8)];
    const column = ["STUVWXYZ", "ABCDEFGH", "JKLMNPQR"][zone % 3][Math.floor(east / 100000) - 1];
    const rowShift = zone % 2 === 0 ? 5 : 0;
    const row = "ABCDEFGHJKLMNPQRSTUV"[(Math.floor(north / 100000) + rowShift) % 20];
    const digits = (meters) => String(Math.floor(meters % 100000)).padStart(5, "0");
    return zone + band + " " + column + row + " " + digits(east) + " " + digits(north);
  }
  /* eslint-enable no-magic-numbers */

  function shortNumber(value) {
    if (value < TWO_DECIMALS_BELOW) return value.toFixed(2);
    if (value < ONE_DECIMAL_BELOW) return value.toFixed(1);
    return Math.round(value).toLocaleString("en-US");
  }

  function distanceText(meters) {
    if (meters < METERS_PER_KM) return Math.round(meters) + " m";
    return shortNumber(meters / METERS_PER_KM) + " km";
  }

  function areaText(squareMeters) {
    const hectares = squareMeters / SQUARE_METERS_PER_HECTARE;
    const acres = shortNumber(squareMeters / SQUARE_METERS_PER_ACRE) + " acres";
    if (hectares < 1) return Math.round(squareMeters).toLocaleString("en-US") + " m² (" + acres + ")";
    return shortNumber(hectares) + " ha (" + acres + ")";
  }

  // Writes a range in the units its sender picked, with the two decimals ATAK shows.
  function rangeText(meters, units) {
    if (units === "nautical") return (meters / METERS_PER_NAUTICAL_MILE).toFixed(2) + " NM";
    if (units === "english") {
      if (meters < METERS_PER_MILE) return Math.round(meters / METERS_PER_FOOT) + " ft";
      return (meters / METERS_PER_MILE).toFixed(2) + " mi";
    }
    if (meters < METERS_PER_KM) return Math.round(meters) + " m";
    return (meters / METERS_PER_KM).toFixed(2) + " km";
  }

  function bearingText(degrees, north) {
    return (Math.round(degrees) % FULL_TURN_DEGREES) + "°" + (NORTH_LETTERS[north] || TRUE_NORTH_LETTER);
  }

  window.MapGeo = {
    toRadians: toRadians,
    normalizeDegrees: normalizeDegrees,
    distanceMeters: distanceMeters,
    bearingDegrees: bearingDegrees,
    pathMeters: pathMeters,
    cornersAround: cornersAround,
    areaSquareMeters: areaSquareMeters,
    toMgrs: toMgrs,
    distanceText: distanceText,
    areaText: areaText,
    rangeText: rangeText,
    bearingText: bearingText,
  };
})();
