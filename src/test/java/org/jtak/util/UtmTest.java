package org.jtak.util;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class UtmTest {
    private static final double SOUTHERN_FALSE_NORTHING_METERS = 10_000_000;
    private static final double TOLERANCE_METERS = 0.01;
    private static final double TOLERANCE_DEGREES = 1e-7;

    // Expected values come from PROJ's cs2cs.
    @ParameterizedTest
    @CsvSource({
        "38.8895, -77.0353, 18, 323478.063, 4306483.242",
        "51.5007, -0.1246, 30, 699567.540, 5709427.563",
        "-33.8568, 151.2153, 56, 334900.570, 6252288.753",
        "60, 5, 32, 276979.926, 6658157.202",
        "78, 15, 33, 500000, 8658369.586",
        "0.5, 0.5, 31, 221734.222, 55318.040"
    })
    void matchesProjAndConvertsBack(double lat, double lon, int zone, double easting, double northing) {
        Utm.GridPoint p = Utm.fromPosition(lat, lon);
        assertEquals(zone, p.zone());
        assertEquals(easting, p.easting(), TOLERANCE_METERS);
        assertEquals(northing, lat < 0 ? p.northing() + SOUTHERN_FALSE_NORTHING_METERS : p.northing(), TOLERANCE_METERS);
        Utm.Position back = Utm.toPosition(p);
        assertEquals(lat, back.lat(), TOLERANCE_DEGREES);
        assertEquals(lon, back.lon(), TOLERANCE_DEGREES);
    }
}
