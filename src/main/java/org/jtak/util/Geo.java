package org.jtak.util;

/** Range checks, distances and bearings for positions given in degrees. */
public final class Geo {
    public static final double MAX_LATITUDE_DEGREES = 90;
    public static final double MAX_LONGITUDE_DEGREES = 180;
    // The WGS84 ellipsoid that GPS positions use.
    static final double SEMI_MAJOR_METERS = 6378137;
    static final double FLATTENING = 1 / 298.257223563;
    static final double ECCENTRICITY_SQUARED = FLATTENING * (2 - FLATTENING);
    // The mean radius of the Earth, used for every distance and bearing.
    private static final double EARTH_RADIUS_METERS = 6371008.8;
    private static final double FULL_TURN_DEGREES = 360;

    /** A place in degrees. */
    public record Position(double lat, double lon) {
    }

    private Geo() {
    }

    /** Whether a latitude is a real one. */
    private static boolean isLatitude(double lat) {
        return Math.abs(lat) <= MAX_LATITUDE_DEGREES;
    }

    /** The longitude wrapped into the range from -180 to 180 degrees. */
    public static double normalizeLongitude(double lon) {
        return normalizeBearing(lon + MAX_LONGITUDE_DEGREES) - MAX_LONGITUDE_DEGREES;
    }

    /** The compass bearing wrapped into the range from 0 up to 360 degrees. */
    public static double normalizeBearing(double degrees) {
        return (degrees % FULL_TURN_DEGREES + FULL_TURN_DEGREES) % FULL_TURN_DEGREES;
    }

    /** Whether a position is a finite point on the globe. */
    public static boolean isOnGlobe(double lat, double lon) {
        return Double.isFinite(lat)
                && Double.isFinite(lon)
                && isLatitude(lat)
                && Math.abs(lon) <= MAX_LONGITUDE_DEGREES;
    }

    /** The great circle distance in meters between two positions. */
    public static double distanceMeters(Position a, Position b) {
        double halfLat = Math.toRadians(b.lat() - a.lat()) / 2;
        double halfLon = Math.toRadians(b.lon() - a.lon()) / 2;
        double h = Math.pow(Math.sin(halfLat), 2)
                + Math.cos(Math.toRadians(a.lat())) * Math.cos(Math.toRadians(b.lat())) * Math.pow(Math.sin(halfLon), 2);
        return 2 * EARTH_RADIUS_METERS * Math.asin(Math.sqrt(Math.min(1, h)));
    }

    /** The true bearing in degrees at which a great circle leaves one position toward another. */
    public static double bearingDegrees(Position from, Position to) {
        double fromLat = Math.toRadians(from.lat());
        double toLat = Math.toRadians(to.lat());
        double lonChange = Math.toRadians(to.lon() - from.lon());
        double east = Math.sin(lonChange) * Math.cos(toLat);
        double north = Math.cos(fromLat) * Math.sin(toLat) - Math.sin(fromLat) * Math.cos(toLat) * Math.cos(lonChange);
        return normalizeBearing(Math.toDegrees(Math.atan2(east, north)));
    }

    /** The position reached by going a distance along a true bearing. */
    public static Position destination(Position from, double meters, double bearingDegrees) {
        double arc = meters / EARTH_RADIUS_METERS;
        double bearing = Math.toRadians(bearingDegrees);
        double fromLat = Math.toRadians(from.lat());
        double sinLat = Math.sin(fromLat) * Math.cos(arc) + Math.cos(fromLat) * Math.sin(arc) * Math.cos(bearing);
        double lonChange = Math.atan2(
                Math.sin(bearing) * Math.sin(arc) * Math.cos(fromLat),
                Math.cos(arc) - Math.sin(fromLat) * sinLat);
        double lon = normalizeLongitude(from.lon() + Math.toDegrees(lonChange));
        return new Position(Math.toDegrees(Math.asin(sinLat)), lon);
    }
}
