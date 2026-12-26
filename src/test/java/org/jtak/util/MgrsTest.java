package org.jtak.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MgrsTest {
    private static final double ONE_METER_IN_DEGREES = 0.00001;

    @ParameterizedTest
    @CsvSource({
        "38.8895, -77.0353, 18S UJ 23482 06483",
        "51.5007, -0.1246, 30U XC 99567 09427",
        "-33.8568, 151.2153, 56H LH 34900 52288",
        "60.3913, 5.3221, 32V KN 97357 01195",
        "78.2232, 15.6267, 33X WG 14141 83333",
        "0.5, 3.5, 31N EA 55637 55270",
    })
    void formatsAndReadsBackTheSamePlace(double lat, double lon, String squareLetters) {
        String reference = Mgrs.format(lat, lon);
        assertEquals(squareLetters.substring(0, "18S UJ".length()), reference.substring(0, "18S UJ".length()));
        Geo.Position p = Mgrs.parse(reference);
        assertEquals(lat, p.lat(), ONE_METER_IN_DEGREES);
        assertEquals(lon, p.lon(), ONE_METER_IN_DEGREES / Math.cos(Math.toRadians(lat)));
    }

    @ParameterizedTest
    @CsvSource({
        "18SUJ2347806483",
        "18s uj 23478 06483",
        "30U XC 99567 09427",
        "56H LH 34900 52288",
        "32V KM 76979 58157",
        "33X WG 00000 58369",
        "31N BA 21734 55318",
    })
    void keepsAReferenceWrittenByAnotherTool(String reference) {
        Geo.Position p = Mgrs.parse(reference);
        String again = Mgrs.format(p.lat(), p.lon());
        assertEquals(reference.replace(" ", "").toUpperCase(), again.replace(" ", ""));
    }

    @Test
    void readsTheMiddleOfACoarseSquare() {
        Geo.Position square = Mgrs.parse("18S UJ 23 06");
        Geo.Position corner = Mgrs.parse("18S UJ 23000 06000");
        double halfDiagonalMeters = 1000 / Math.sqrt(2);
        assertEquals(halfDiagonalMeters, Geo.distanceMeters(square, corner), 2);
    }

    @Test
    void refusesReferencesThatNameNoPlace() {
        assertThrows(IllegalArgumentException.class, () -> Mgrs.parse("61S UJ 23478 06483"));
        assertThrows(IllegalArgumentException.class, () -> Mgrs.parse("18S UJ 234 06"));
        assertThrows(IllegalArgumentException.class, () -> Mgrs.parse("18S AJ 23478 06483"));
        assertThrows(IllegalArgumentException.class, () -> Mgrs.parse("18S UJ 234789 064839"));
    }

    @Test
    void hasNoReferenceNearThePoles() {
        assertEquals("", Mgrs.format(85, 10));
        assertEquals("", Mgrs.format(-81, 10));
        assertEquals("", Mgrs.format(10, 200));
        assertEquals("", Mgrs.format(Double.NaN, 10));
        assertTrue(Mgrs.looksLikeReference("18S UJ 23478 06483"));
        assertFalse(Mgrs.looksLikeReference("38.8895, -77.0353"));
    }
}
