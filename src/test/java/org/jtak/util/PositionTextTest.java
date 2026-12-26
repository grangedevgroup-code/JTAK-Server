package org.jtak.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PositionTextTest {
    private static final double TOLERANCE_DEGREES = 0.0001;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "38.8895, -77.0353 | 38.8895 | -77.0353",
        "38.8895 -77.0353 | 38.8895 | -77.0353",
        "38.8895N 77.0353W | 38.8895 | -77.0353",
        "N 38.8895 W 77.0353 | 38.8895 | -77.0353",
        "77.0353W, 38.8895N | 38.8895 | -77.0353",
        "38\u00b053'22\"N 77\u00b02'7\"W | 38.88944 | -77.03528",
        "38 53.37, -77 2.118 | 38.8895 | -77.0353",
        "151.21528E, 33.85667S | -33.85667 | 151.21528",
        "33 51 24 S 151 12 55 E | -33.85667 | 151.21528",
        "18S UJ 23478 06483 | 38.8895 | -77.0353",
    })
    void readsTheWaysPeopleWriteAPosition(String text, double lat, double lon) {
        Geo.Position p = PositionText.parse(text);
        assertEquals(lat, p.lat(), TOLERANCE_DEGREES);
        assertEquals(lon, p.lon(), TOLERANCE_DEGREES);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "here", "38.8895", "91, 0", "0, 181", "38 61, -77 0", "38.8895N 77.0353W 5", "1 2 3 4 5 6 7 8", "38,,-77 x"
    })
    void refusesTextThatIsNotAPosition(String text) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> PositionText.parse(text));
        assertTrue(e.getMessage().length() > 20, "the message says what to type");
    }
}
