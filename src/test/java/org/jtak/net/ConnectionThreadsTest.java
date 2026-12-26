package org.jtak.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ConnectionThreadsTest {
    @ParameterizedTest
    @CsvSource({"Windows 11, false", "Windows Server 2025, false", "Linux, true", "Mac OS X, true", "FreeBSD, true"})
    void onlyWindowsNeedsOrdinaryThreads(String system, boolean isVirtual) {
        Thread thread = ConnectionThreads.named("some-connection", system).unstarted(() -> { });
        assertEquals(isVirtual, thread.isVirtual());
        assertEquals("some-connection", thread.getName());
        assertTrue(thread.isDaemon(), "an open connection keeps the server from ending");
    }

    @Test
    void thisSystemGetsItsOwnKind() {
        boolean isWindows = System.getProperty("os.name").startsWith("Windows");
        assertEquals(!isWindows, ConnectionThreads.named("own").unstarted(() -> { }).isVirtual());
    }
}
