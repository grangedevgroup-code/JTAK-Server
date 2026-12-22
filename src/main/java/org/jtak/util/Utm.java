package org.jtak.util;

import java.util.List;

/** Converts positions between degrees and the UTM grid on the WGS84 ellipsoid. */
public final class Utm {
    private static final double SEMI_MAJOR_METERS = Geo.SEMI_MAJOR_METERS;
    private static final double ECCENTRICITY_SQUARED = Geo.ECCENTRICITY_SQUARED;
    private static final double SECOND_ECCENTRICITY_SQUARED = ECCENTRICITY_SQUARED / (1 - ECCENTRICITY_SQUARED);
    static final double SOUTH_LIMIT_DEGREES = -80;
    static final double NORTH_LIMIT_DEGREES = 84;
    private static final double SCALE = 0.9996;
    private static final double FALSE_EASTING_METERS = 500_000;
    private static final int ZONE_WIDTH_DEGREES = 6;
    private static final int ZONE_COUNT = 60;
    // The central meridian of zone 0, which would sit one zone west of the first.
    private static final int ZONE_ZERO_MERIDIAN_DEGREES = -183;

    // The zones widened to cover southwest Norway and Svalbard.
    private static final List<WideZone> WIDE_ZONES = List.of(
            new WideZone(32, 56, 64, 3, 12),
            new WideZone(31, 72, 90, 0, 9),
            new WideZone(33, 72, 90, 9, 21),
            new WideZone(35, 72, 90, 21, 33),
            new WideZone(37, 72, 90, 33, 42));

    /** A zone that covers more than its regular six degrees between two latitudes. */
    private record WideZone(int zone, double south, double north, double west, double east) {
        boolean covers(double lat, double lon) {
            return lat >= south && lat < north && lon >= west && lon < east;
        }
    }

    /** A place on the grid of one zone, with northing negative south of the equator. */
    public record GridPoint(int zone, double easting, double northing) {
    }

    private Utm() {
    }

    /** Whether the grid covers a latitude, which it does everywhere but near the poles. */
    public static boolean covers(double lat) {
        return lat >= SOUTH_LIMIT_DEGREES && lat <= NORTH_LIMIT_DEGREES;
    }

    /** The UTM zone of a position, with the exceptions around Norway and Svalbard. */
    public static int zone(double lat, double lon) {
        double wrapped = Geo.normalizeLongitude(lon);
        for (WideZone wide : WIDE_ZONES) {
            if (wide.covers(lat, wrapped)) {
                return wide.zone();
            }
        }
        int regular = (int) ((wrapped + Geo.MAX_LONGITUDE_DEGREES) / ZONE_WIDTH_DEGREES) + 1;
        return Math.min(regular, ZONE_COUNT);
    }

    /** The grid point of a position in its own zone. */
    @SuppressWarnings("checkstyle:magicnumber")
    public static GridPoint fromPosition(double lat, double lon) {
        int zone = zone(lat, lon);
        double phi = Math.toRadians(lat);
        double fromMeridian = Math.toRadians(Geo.normalizeLongitude(lon - centralMeridian(zone)));
        double n = SEMI_MAJOR_METERS / Math.sqrt(1 - ECCENTRICITY_SQUARED * Math.pow(Math.sin(phi), 2));
        double t = Math.pow(Math.tan(phi), 2);
        double c = SECOND_ECCENTRICITY_SQUARED * Math.pow(Math.cos(phi), 2);
        double a = Math.cos(phi) * fromMeridian;
        double east = a
                + (1 - t + c) * Math.pow(a, 3) / 6
                + (5 - 18 * t + t * t + 72 * c - 58 * SECOND_ECCENTRICITY_SQUARED) * Math.pow(a, 5) / 120;
        double north = a * a / 2
                + (5 - t + 9 * c + 4 * c * c) * Math.pow(a, 4) / 24
                + (61 - 58 * t + t * t + 600 * c - 330 * SECOND_ECCENTRICITY_SQUARED) * Math.pow(a, 6) / 720;
        return new GridPoint(
                zone,
                SCALE * n * east + FALSE_EASTING_METERS,
                SCALE * (meridianArc(phi) + n * Math.tan(phi) * north));
    }

    /** The position of a grid point. */
    @SuppressWarnings("checkstyle:magicnumber")
    public static Geo.Position toPosition(GridPoint p) {
        double phi = footpointLatitude(p.northing() / SCALE);
        double c = SECOND_ECCENTRICITY_SQUARED * Math.pow(Math.cos(phi), 2);
        double t = Math.pow(Math.tan(phi), 2);
        double curvature = 1 - ECCENTRICITY_SQUARED * Math.pow(Math.sin(phi), 2);
        double n = SEMI_MAJOR_METERS / Math.sqrt(curvature);
        double r = SEMI_MAJOR_METERS * (1 - ECCENTRICITY_SQUARED) / Math.pow(curvature, 1.5);
        double d = (p.easting() - FALSE_EASTING_METERS) / (n * SCALE);
        double latSeries = d * d / 2
                - (5 + 3 * t + 10 * c - 4 * c * c - 9 * SECOND_ECCENTRICITY_SQUARED) * Math.pow(d, 4) / 24
                + (61 + 90 * t + 298 * c + 45 * t * t - 252 * SECOND_ECCENTRICITY_SQUARED - 3 * c * c)
                        * Math.pow(d, 6) / 720;
        double lonSeries = d
                - (1 + 2 * t + c) * Math.pow(d, 3) / 6
                + (5 - 2 * c + 28 * t - 3 * c * c + 8 * SECOND_ECCENTRICITY_SQUARED + 24 * t * t)
                        * Math.pow(d, 5) / 120;
        double lat = Math.toDegrees(phi - n * Math.tan(phi) / r * latSeries);
        double lon = centralMeridian(p.zone()) + Math.toDegrees(lonSeries / Math.cos(phi));
        return new Geo.Position(lat, Geo.normalizeLongitude(lon));
    }

    private static double centralMeridian(int zone) {
        return zone * ZONE_WIDTH_DEGREES + ZONE_ZERO_MERIDIAN_DEGREES;
    }

    /** The angle in degrees from true north to the grid's north at a position. */
    public static double gridConvergence(double lat, double lon) {
        double fromMeridian = Math.toRadians(Geo.normalizeLongitude(lon - centralMeridian(zone(lat, lon))));
        return Math.toDegrees(Math.atan(Math.tan(fromMeridian) * Math.sin(Math.toRadians(lat))));
    }

    /** The northing of a latitude on a zone's central meridian, negative south of the equator. */
    static double meridianNorthing(double lat) {
        return SCALE * meridianArc(Math.toRadians(lat));
    }

    /** The distance in meters along the meridian from the equator to a latitude in radians. */
    @SuppressWarnings("checkstyle:magicnumber")
    private static double meridianArc(double phi) {
        double e2 = ECCENTRICITY_SQUARED;
        double e4 = e2 * e2;
        double e6 = e4 * e2;
        double c0 = 1 - e2 / 4 - 3 * e4 / 64 - 5 * e6 / 256;
        double c2 = 3 * e2 / 8 + 3 * e4 / 32 + 45 * e6 / 1024;
        double c4 = 15 * e4 / 256 + 45 * e6 / 1024;
        double c6 = 35 * e6 / 3072;
        return SEMI_MAJOR_METERS
                * (c0 * phi - c2 * Math.sin(2 * phi) + c4 * Math.sin(4 * phi) - c6 * Math.sin(6 * phi));
    }

    /** The latitude in radians whose meridian arc has the given length in meters. */
    @SuppressWarnings("checkstyle:magicnumber")
    private static double footpointLatitude(double arc) {
        double e2 = ECCENTRICITY_SQUARED;
        double e4 = e2 * e2;
        double mu = arc / (SEMI_MAJOR_METERS * (1 - e2 / 4 - 3 * e4 / 64 - 5 * e4 * e2 / 256));
        double e1 = (1 - Math.sqrt(1 - e2)) / (1 + Math.sqrt(1 - e2));
        return mu
                + (3 * e1 / 2 - 27 * Math.pow(e1, 3) / 32) * Math.sin(2 * mu)
                + (21 * e1 * e1 / 16 - 55 * Math.pow(e1, 4) / 32) * Math.sin(4 * mu)
                + 151 * Math.pow(e1, 3) / 96 * Math.sin(6 * mu)
                + 1097 * Math.pow(e1, 4) / 512 * Math.sin(8 * mu);
    }
}
