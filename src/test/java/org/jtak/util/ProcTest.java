package org.jtak.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

@DisabledOnOs(OS.WINDOWS)
class ProcTest {
    @Test
    void returnsWhileADaemonKeepsTheOutputOpen() throws Exception {
        long start = System.nanoTime();
        Proc.Result r = Proc.run(20, "sh", "-c", "sleep 30 & echo started");
        assertTrue(System.nanoTime() - start < 10_000_000_000L, "waited on the background child");
        assertEquals(0, r.code());
        assertEquals("started", r.output().strip());
    }

    @Test
    void promptsSeeEndOfInput() throws Exception {
        Proc.Result r = Proc.run(20, "sh", "-c", "read answer || echo no-input; echo \"$ASSUME_ALWAYS_YES\"");
        assertEquals("no-input\nyes", r.output().strip());
    }

    @Test
    void timesOutAndKillsTheCommand() throws Exception {
        long start = System.nanoTime();
        Proc.Result r = Proc.run(1, "sh", "-c", "sleep 30");
        assertEquals(-1, r.code());
        assertTrue(System.nanoTime() - start < 10_000_000_000L);
    }
}
