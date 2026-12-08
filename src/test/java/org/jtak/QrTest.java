package org.jtak;

import org.jtak.util.Qr;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QrTest {
    @Test
    void picksTheSmallestVersionAndDrawsFinders() {
        assertEquals(1, Qr.encode("hi").version());
        assertEquals(7, Qr.encode("x".repeat(120)).version());
        Qr q = Qr.encode("JTAK Server,10.0.0.14,8089,SSL");
        assertEquals(q.version() * 4 + 17, q.size());
        for (int[] c : new int[][] {{0, 0}, {q.size() - 7, 0}, {0, q.size() - 7}}) {
            assertTrue(q.get(c[0], c[1]) && q.get(c[0] + 6, c[1] + 6) && q.get(c[0] + 3, c[1] + 3));
            assertFalse(q.get(c[0] + 1, c[1] + 1));
        }
        assertTrue(q.get(8, q.size() - 8));
    }

    @Test
    void rendersSvgAndTerminal() {
        Qr q = Qr.encode("hello");
        assertTrue(q.svg().startsWith("<svg") && q.svg().endsWith("</svg>"));
        String[] rows = q.terminal().split("\n");
        assertEquals((q.size() + 8 + 1) / 2, rows.length);
        assertEquals(q.size() + 8, rows[0].length());
    }

    @Test
    void refusesTextPastVersionForty() {
        assertThrows(IllegalArgumentException.class, () -> Qr.encode("z".repeat(3000)));
    }
}
