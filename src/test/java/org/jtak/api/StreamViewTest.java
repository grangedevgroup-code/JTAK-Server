package org.jtak.api;

import java.util.Map;
import java.util.Set;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How the live connections of the web pages describe an event. */
class StreamViewTest {
    @Test
    void anUnknownHeightIsLeftOutInsteadOfShownAsAHugeOne() {
        CotEvent e = CotEvent.create("D-1", "a-f-G", 600);
        Map<String, Object> unknown = StreamSocketRoutes.view(new Message(e, null, Set.of("Blue")), false);
        assertNull(unknown.get("hae"));
        assertFalse(unknown.containsKey("xml"));
        e.hae = 12.5;
        Map<String, Object> known = StreamSocketRoutes.view(new Message(e, null, Set.of("Blue")), true);
        assertEquals(12.5, known.get("hae"));
        assertTrue(known.get("xml").toString().contains("D-1"));
    }
}
