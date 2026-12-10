package org.jtak.util;

/** Range checks for positions given in degrees. */
public final class Geo {
    public static final double MAX_LATITUDE_DEGREES = 90;
    public static final double MAX_LONGITUDE_DEGREES = 180;

    private Geo() {
    }

    /** Whether a latitude is a real one. */
    public static boolean isLatitude(double lat) {
        return Math.abs(lat) <= MAX_LATITUDE_DEGREES;
    }

    /** The longitude wrapped into the range from -180 to 180 degrees. */
    public static double normalizeLongitude(double lon) {
        double fullTurn = MAX_LONGITUDE_DEGREES * 2;
        return ((lon + MAX_LONGITUDE_DEGREES) % fullTurn + fullTurn) % fullTurn - MAX_LONGITUDE_DEGREES;
    }

    /** Whether a position is a finite point on the globe. */
    public static boolean isOnGlobe(double lat, double lon) {
        return Double.isFinite(lat)
                && Double.isFinite(lon)
                && isLatitude(lat)
                && Math.abs(lon) <= MAX_LONGITUDE_DEGREES;
    }
}
