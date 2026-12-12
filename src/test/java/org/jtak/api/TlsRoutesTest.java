package org.jtak.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TlsRoutesTest {
    @Test
    void enrollmentAnswersInXmlOnlyWhenXmlIsAskedForWithoutJsonOrAnything() {
        assertFalse(TlsRoutes.wantsXml(""));
        assertFalse(TlsRoutes.wantsXml("application/json"));
        assertFalse(TlsRoutes.wantsXml("*/*"));
        assertFalse(TlsRoutes.wantsXml("application/xml, */*"));
        assertFalse(TlsRoutes.wantsXml("text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"));
        assertFalse(TlsRoutes.wantsXml("application/xml, application/json"));
        assertTrue(TlsRoutes.wantsXml("application/xml"));
        assertTrue(TlsRoutes.wantsXml("text/xml, application/xml"));
    }
}
