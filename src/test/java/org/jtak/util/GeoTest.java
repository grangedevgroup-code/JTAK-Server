package org.jtak.util;

import org.jtak.util.Geo.Position;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Distances, bearings and positions against values worked out elsewhere. */
class GeoTest {
    private static final double DEGREE_TOLERANCE = 1e-9;
    private static final double QUARTER_OF_THE_GLOBE_METERS = 10_007_557.22;
    private static final double SECOND_OF_ARC = 1.0 / 3600;

    private static double degrees(int whole, int minutes, int seconds) {
        return whole + minutes / 60.0 + seconds * SECOND_OF_ARC;
    }

    @Test
    void aBearingAndDistanceMatchAPublishedExample() {
        Position landsEnd = new Position(degrees(50, 3, 59), -degrees(5, 42, 53));
        Position johnOGroats = new Position(degrees(58, 38, 38), -degrees(3, 4, 12));
        assertEquals(degrees(9, 7, 11), Geo.bearingDegrees(landsEnd, johnOGroats), SECOND_OF_ARC);
        assertEquals(968_900, Geo.distanceMeters(landsEnd, johnOGroats), 100);
    }

    @Test
    void aDestinationMatchesAPublishedExample() {
        Position start = new Position(degrees(53, 19, 14), -degrees(1, 43, 47));
        Position end = Geo.destination(start, 124_800, degrees(96, 1, 18));
        assertEquals(degrees(53, 11, 18), end.lat(), SECOND_OF_ARC);
        assertEquals(degrees(0, 8, 0), end.lon(), 2 * SECOND_OF_ARC);
    }

    @Test
    void goingThereArrivesThere() {
        Position[] places = {new Position(47.6062, -122.3321), new Position(-33.8568, 151.2153), new Position(0, 0), new Position(64.1, -21.9), new Position(-54.8, -68.3)};
        for (Position from : places) {
            for (Position to : places) {
                Position reached = Geo.destination(from, Geo.distanceMeters(from, to), Geo.bearingDegrees(from, to));
                assertEquals(to.lat(), reached.lat(), DEGREE_TOLERANCE, from + " to " + to);
                assertEquals(to.lon(), reached.lon(), DEGREE_TOLERANCE, from + " to " + to);
            }
        }
        assertEquals(QUARTER_OF_THE_GLOBE_METERS, Geo.distanceMeters(new Position(0, 0), new Position(0, 90)), 0.01);
    }

    @Test
    void degreesAreWrapped() {
        double[][] longitudes = {{0, 0}, {179, 179}, {181, -179}, {-181, 179}, {540, -180}, {-180, -180}, {180, -180}, {359, -1}};
        for (double[] pair : longitudes) {
            assertEquals(pair[1], Geo.normalizeLongitude(pair[0]), DEGREE_TOLERANCE, pair[0] + " degrees");
        }
        assertEquals(350, Geo.normalizeBearing(-10), DEGREE_TOLERANCE);
        assertEquals(0, Geo.normalizeBearing(360), DEGREE_TOLERANCE);
    }

    @Test
    void onlyRealPositionsAreOnTheGlobe() {
        for (double[] real : new double[][] {{0, 0}, {90, 180}, {-90, -180}}) {
            assertTrue(Geo.isOnGlobe(real[0], real[1]));
        }
        for (double[] wrong : new double[][] {{90.0001, 0}, {-90.0001, 0}, {0, 180.0001}, {0, -180.0001}, {Double.NaN, 0}, {0, Double.NaN}, {0, Double.POSITIVE_INFINITY}}) {
            assertFalse(Geo.isOnGlobe(wrong[0], wrong[1]));
        }
    }
}
