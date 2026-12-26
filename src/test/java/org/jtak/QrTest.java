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

    /** The marks that keep a large code readable follow one rule in every version but this one. */
    @Test
    void versionThirtyTwoHasItsOwnPlacesForTheMarks() {
        Qr q = java.util.stream.IntStream.iterate(1400, n -> n + 1).mapToObj(n -> Qr.encode("z".repeat(n))).filter(c -> c.version() == 32).findFirst().orElseThrow();
        for (int x : new int[] {34, 60, 86, 112}) {
            for (int y : new int[] {34, 60, 86, 112}) {
                assertTrue(q.get(x, y) && !q.get(x + 1, y) && !q.get(x, y - 1) && q.get(x + 2, y) && q.get(x, y - 2), "no mark at " + x + " " + y);
            }
        }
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
        int mostBytes = 2331;
        assertEquals(40, Qr.encode("z".repeat(mostBytes)).version());
        for (int tooMany : new int[] {mostBytes + 1, 3000}) {
            assertThrows(IllegalArgumentException.class, () -> Qr.encode("z".repeat(tooMany)));
        }
    }
}
