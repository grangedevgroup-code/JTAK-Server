package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;

import org.jtak.net.Stoppable;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Connections the server opens itself to pass events on. */
class SubscriptionsOutTest {
    private static final int WAIT_MS = 10_000;
    private static final String LIST = "/api/subscriptions/static";
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        live = new LiveServer(c -> { });
    }

    @AfterEach
    void stop() {
        live.close();
    }

    private String add(String uid, String protocol, int port, String... groups) {
        return live.server.subscriptions.add(uid, protocol, "127.0.0.1", port, List.of(groups));
    }

    private String connected() {
        return Long.toString(live.server.subscriptions.list().stream().filter(s -> "CONNECTED".equals(s.get("state"))).count());
    }

    private void post(String uid) throws Exception {
        live.expect(200, BLUE, "POST", "/Marti/api/cot", LiveServer.event(uid, "a-f-G", 1, 2));
    }

    /** Reads from the far end until the text arrives. */
    private static void expect(Socket far, String text) throws IOException {
        far.setSoTimeout(WAIT_MS);
        StringBuilder got = new StringBuilder();
        while (!got.toString().contains(text)) {
            int next = far.getInputStream().read();
            assertTrue(next >= 0, "the connection ended after " + got);
            got.append((char) next);
        }
    }

    @Test
    void eventsAreSentOverEveryProtocol() throws Exception {
        CertAuthority.Issued far = live.server.ca.issueServer("far", List.of("127.0.0.1"), Duration.ofDays(1));
        InetAddress local = InetAddress.getLoopbackAddress();
        try (ServerSocket plain = new ServerSocket(0, 5, local); DatagramSocket udp = new DatagramSocket(new InetSocketAddress(local, 0));
                ServerSocket secure = Tls.context(far.key(), new X509Certificate[] {far.cert()}, List.of(live.server.ca.cert())).getServerSocketFactory().createServerSocket(0, 5, local)) {
            plain.setSoTimeout(WAIT_MS);
            secure.setSoTimeout(WAIT_MS);
            udp.setSoTimeout(WAIT_MS);
            assertNull(add("OUT-TCP", "TCP", plain.getLocalPort(), "Blue"));
            assertNull(add("OUT-TLS", "tls", secure.getLocalPort(), "Blue"));
            assertNull(add("OUT-UDP", "udp", udp.getLocalPort(), "Blue"));
            assertNull(add("OUT-RED", "udp", udp.getLocalPort(), "Red"));
            try (Socket tcpEnd = plain.accept(); Socket tlsEnd = secure.accept()) {
                tlsEnd.getOutputStream().write("<ping/>".getBytes(StandardCharsets.UTF_8));
                assertEquals("4", ServerTest.waitFor(this::connected, "4", WAIT_MS), "not every subscription connected");
                post("PASSED-ON");
                expect(tcpEnd, "PASSED-ON");
                expect(tlsEnd, "PASSED-ON");
                DatagramPacket packet = new DatagramPacket(new byte[65_535], 65_535);
                udp.receive(packet);
                assertTrue(new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8).contains("PASSED-ON"));
                live.get(ADMIN, LIST, "OUT-TLS", "\"state\":\"CONNECTED\"", "!RETRY");
            }
            live.until(ADMIN, LIST, "the connection closed");
        }
        assertTrue(live.server.subscriptions.remove("OUT-UDP"));
        assertFalse(live.server.subscriptions.has("OUT-UDP") || live.server.subscriptions.remove("OUT-UDP"));
    }

    @Test
    void badSubscriptionsAreRefusedAndFailuresShown() throws Exception {
        int unused = ServerTest.freePort();
        assertTrue(add(" ", "tcp", unused).contains("needs a uid"));
        assertTrue(add("OUT-1", "carrier pigeon", unused).contains("protocol must be"));
        assertTrue(add("OUT-1", "tcp", 70_000).contains("a port from 1 to 65535"));
        assertNull(add("OUT-1", "tcp", unused));
        assertTrue(add("OUT-1", "tcp", unused).contains("already exists"));
        assertNull(live.server.subscriptions.add("OUT-2", "udp", "no-such-host.invalid", unused, List.of()));
        live.until(ADMIN, LIST, "cannot resolve no-such-host.invalid");
        live.until(ADMIN, LIST, "RETRY_SCHEDULED");
        live.server.subscriptions.close();
        live.get(ADMIN, LIST, "STOPPED");
        assertEquals(2, live.server.store("subscriptions-out.jsonl").values().size());
        live.server.subscriptions.start();
        assertEquals("STOPPED", ServerTest.waitFor(() -> Json.str(live.server.subscriptions.list().getFirst(), "state", ""), "STOPPED", WAIT_MS));
    }

    @Test
    void aSubscriptionStoppedBeforeItConnectsStaysClosed() throws Exception {
        Stoppable connection = new Stoppable();
        connection.closeSocket();
        try (Socket first = new Socket(); Socket second = new Socket()) {
            connection.use(first);
            assertFalse(first.isClosed() || connection.isStopped());
            connection.stop();
            assertTrue(first.isClosed() && connection.isStopped());
            assertEquals("the connection was turned off", assertThrows(IOException.class, () -> connection.use(second)).getMessage());
            assertTrue(second.isClosed(), "a connection opened after the stop stayed open");
        }
        Stoppable stubborn = new Stoppable();
        stubborn.use(() -> {
            throw new IOException("cannot close");
        });
        stubborn.stop();
        assertTrue(stubborn.isStopped());
    }
}
