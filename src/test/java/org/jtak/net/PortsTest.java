package org.jtak.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** What someone is told when a port cannot be opened. */
class PortsTest {
    private static final InetSocketAddress AT = new InetSocketAddress("127.0.0.1", 8089);

    @Test
    void theReasonBecomesAdvice() {
        for (Map.Entry<String, String> e : Map.of("Address already in use", "Stop that program", "Cannot assign requested address", "Set bind to 0.0.0.0",
                "Permission denied", "administrator rights", "An attempt was made to access a socket", "administrator rights", "Odd", "could not open port 8089 (CoT): Odd").entrySet()) {
            BindException cause = new BindException(e.getKey());
            BindException told = Ports.explain(cause, AT, "CoT");
            assertTrue(told.getMessage().contains(e.getValue()) && told.getMessage().contains("port 8089 (CoT)"), told.getMessage());
            assertSame(cause, told.getCause());
        }
    }

    @Test
    void aPortTakenByAnotherProgramIsExplained() throws Exception {
        try (ServerSocket first = new ServerSocket(0); ServerSocket second = new ServerSocket()) {
            InetSocketAddress taken = new InetSocketAddress(first.getLocalPort());
            assertTrue(assertThrows(BindException.class, () -> Ports.bind(second, taken, Ports.BACKLOG, "CoT")).getMessage().contains("already in use"));
        }
    }

    @Test
    void noHostMeansEveryInterface() throws Exception {
        assertTrue(Ports.address("", 80).getAddress().isAnyLocalAddress());
        assertTrue(Ports.address(null, 80).getAddress().isAnyLocalAddress());
        assertEquals(AT, Ports.address("127.0.0.1", 8089));
    }
}
