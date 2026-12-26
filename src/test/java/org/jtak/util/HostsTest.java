package org.jtak.util;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which hosts can be given to another computer. */
class HostsTest {
    @Test
    void onlyNamesOfTheSameComputerAreLoopback() {
        for (String own : List.of("localhost", "LocalHost", "127.0.0.1", "127.1.2.3", "::1")) {
            assertTrue(Hosts.isLoopback(own), own);
        }
        assertEquals(List.of("[::1]", "[::1]", "tak.example.org"), java.util.stream.Stream.of("::1", "[::1]", "tak.example.org").map(Hosts::forUrl).toList());
        assertEquals("", Hosts.remoteOf(new java.net.Socket()));
        for (String other : List.of("tak.example.org", "10.0.0.5", "localhost.example.org", "fd00::1")) {
            assertFalse(Hosts.isLoopback(other), other);
        }
    }

    @Test
    void namesAndAddressesAreToldFromOtherText() {
        for (String name : List.of("tak.example.org", "10.0.0.5", "a", "tak-1")) {
            assertTrue(Hosts.isDnsName(name) && Hosts.isNameOrAddress(name), name);
        }
        assertTrue(Hosts.isNameOrAddress("fd00::1"));
        assertFalse(Hosts.isDnsName("fd00::1"));
        for (String other : List.of("", "a b", "a/b", "a\nb", "a;b", "x".repeat(254))) {
            assertFalse(Hosts.isDnsName(other), other);
            assertFalse(Hosts.isNameOrAddress(other), other);
        }
    }

    @Test
    void oneComputerIsRecognizedByEverySpelling() {
        assertEquals("tak.example.org", Hosts.comparable(" TAK.Example.org "));
        assertEquals(Hosts.comparable("fd00::1"), Hosts.comparable("FD00:0:0:0:0:0:0:1"));
        assertFalse(Hosts.comparable("fd00::1").equals(Hosts.comparable("fd00::2")));
        assertEquals("not:an:address", Hosts.comparable("Not:an:address"));
        assertEquals("10.0.0.5", Hosts.networkOf("10.0.0.5"));
        assertEquals("fd00000000000001", Hosts.networkOf("fd00:0:0:1:2:3:4:5"));
        assertEquals(Hosts.networkOf("fd00:0:0:1::9"), Hosts.networkOf("fd00:0:0:1:2:3:4:5"));
        assertEquals("not:an:address", Hosts.networkOf("not:an:address"));
        assertTrue(!Hosts.ownName().isEmpty());
    }

    @Test
    void theOtherEndOfAConnectionIsShown() throws Exception {
        try (java.net.ServerSocket server = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
                java.net.Socket near = new java.net.Socket(server.getInetAddress(), server.getLocalPort())) {
            assertTrue(Hosts.remoteOf(near).endsWith("127.0.0.1:" + server.getLocalPort()), Hosts.remoteOf(near));
        }
    }
}
