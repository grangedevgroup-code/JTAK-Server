package org.jtak.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MissionsTest {
    @Test
    void storedTimesAreShownToTheMillisecondLikeTheOfficialServer() {
        assertEquals("2026-12-12T00:54:27.026Z", Missions.isoOf("2026-12-12T00:54:27.026875774Z"));
        assertEquals("2026-12-12T00:54:27.000Z", Missions.isoOf("2026-12-12T00:54:27Z"));
        assertEquals("", Missions.isoOf(""));
        assertEquals("not a time", Missions.isoOf("not a time"));
    }
}
