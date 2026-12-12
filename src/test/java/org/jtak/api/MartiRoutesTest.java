package org.jtak.api;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MartiRoutesTest {
    @Test
    void versionInfoSplitsTheVersionLikeTheOfficialServer() {
        Map<String, Object> v = MartiRoutes.versionInfo("0.1.66");
        assertEquals(0L, v.get("major"));
        assertEquals(1L, v.get("minor"));
        assertEquals(66L, v.get("patch"));
        assertEquals("DIRECT", v.get("variant"));
        assertEquals(0L, MartiRoutes.versionInfo("dev").get("major"));
        assertEquals(2L, MartiRoutes.versionInfo("1.2").get("minor"));
        assertEquals(0L, MartiRoutes.versionInfo("1.2").get("patch"));
        assertEquals(0L, MartiRoutes.versionInfo("99999999999999999999.1.0").get("major"));
        assertEquals(3L, MartiRoutes.versionInfo("1.2.3-SNAPSHOT").get("patch"));
    }
}
