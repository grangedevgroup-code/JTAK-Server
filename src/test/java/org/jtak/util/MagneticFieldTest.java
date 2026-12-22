package org.jtak.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class MagneticFieldTest {
    private static final double PUBLISHED_ROUNDING_DEGREES = 0.01;
    private static final double METERS_PER_KM = 1000;

    @Test
    void matchesTheValuesPublishedWithTheModel() throws Exception {
        for (String line : publishedValues()) {
            String[] columns = line.strip().split("\\s+");
            double year = Double.parseDouble(columns[0]);
            double heightMeters = Double.parseDouble(columns[1]) * METERS_PER_KM;
            Geo.Position p = new Geo.Position(Double.parseDouble(columns[2]), Double.parseDouble(columns[3]));
            double expected = Double.parseDouble(columns[4]);
            assertEquals(expected, MagneticField.declinationForYear(p, heightMeters, year), PUBLISHED_ROUNDING_DEGREES, line);
        }
    }

    @Test
    void agreesWithTheBearingAtakShows() {
        Geo.Position washington = new Geo.Position(38.8890549, -77.0368314);
        Instant when = Instant.parse("2026-11-28T00:00:00Z");
        double magnetic = MagneticField.magneticBearing(115.914, washington, 0, when);
        assertEquals(127, Math.round(magnetic));
    }

    @Test
    void treatsAnUnknownHeightAsSeaLevel() {
        Geo.Position p = new Geo.Position(38.8890549, -77.0368314);
        Instant when = Instant.parse("2026-11-28T00:00:00Z");
        double unknownHeightMeters = 9999999;
        assertEquals(MagneticField.declination(p, 0, when), MagneticField.declination(p, unknownHeightMeters, when));
    }

    private static List<String> publishedValues() throws Exception {
        try (InputStream in = MagneticFieldTest.class.getResourceAsStream("declination.txt")) {
            List<String> lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
            assertFalse(lines.isEmpty());
            return lines;
        }
    }
}
