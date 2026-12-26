package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.SSLSocket;

import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.util.Closing;
import org.junit.jupiter.api.Test;

/** Devices and browsers that sign in, stop reading, and must still lose their access at once. */
class SlowPeersTest {
    private static final int WAIT_MS = 5000;
    private static final int DEVICES = 6;
    private static final int REMARK_CHARS = 64 << 10;
    private static final int SETTLED_MS = 300;
    // A WebSocket close frame without a reason, masked with zeros as every frame of a client must be.
    private static final byte[] GOODBYE_FRAME = {(byte) 0x88, (byte) 0x80, 0, 0, 0, 0};

    private static SSLSocket connect(LiveServer live, int port, CertAuthority.Issued own) throws Exception {
        SSLSocket s = (SSLSocket) Tls.context(own.key(), new X509Certificate[] {own.cert()}, List.of(live.server.ca.cert()))
                .getSocketFactory().createSocket("127.0.0.1", port);
        s.startHandshake();
        return s;
    }

    private static List<Client> connected(LiveServer live, String user) {
        return live.server.broker.clients().stream().filter(c -> c.identity().name().equals(user)).toList();
    }

    /** Sends to a client that reads nothing until its queue is full and its writer waits. */
    private static void fill(Client c, Message large) throws InterruptedException {
        long sent = -1;
        while (sent != c.sent.get()) {
            sent = c.sent.get();
            while (c.send(large)) {
                continue;
            }
            Thread.sleep(SETTLED_MS);
        }
    }

    @Test
    void aDisabledAccountLosesTheConnectionsItDoesNotRead() throws Exception {
        try (LiveServer live = new LiveServer(c -> c.queueLength = 200)) {
            CertAuthority.Issued own = live.server.ca.issueClient(BLUE, Duration.ofDays(1));
            live.server.directory.recordCert(own.cert(), BLUE, "STUCK", "test");
            List<SSLSocket> stuck = new ArrayList<>();
            try (ServerTest.TakClient healthy = live.device(ADMIN, "HEALTHY-1", "Healthy")) {
                for (int i = 0; i < DEVICES; i++) {
                    SSLSocket s = connect(live, live.config.tlsPort, own);
                    s.getOutputStream().write(ServerTest.sa("STUCK-" + i, "Stuck " + i).getBytes(StandardCharsets.UTF_8));
                    stuck.add(s);
                }
                SSLSocket browser = connect(live, live.config.httpsPort, own);
                browser.getOutputStream().write(("GET /takproto/1 HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: a2V5\r\n"
                        + "Sec-WebSocket-Version: 13\r\nAuthorization: " + ServerTest.basic(BLUE, LiveServer.PASSWORD) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                stuck.add(browser);
                int all = stuck.size();
                assertEquals("" + all, ServerTest.waitFor(() -> "" + connected(live, BLUE).size(), "" + all, WAIT_MS));

                CotEvent event = CotEvent.create("LARGE-1", "b-t-f", 60);
                event.detail.add("remarks").text = "x".repeat(REMARK_CHARS);
                Message large = Message.server(event);
                for (Client c : connected(live, BLUE)) {
                    fill(c, large);
                }

                long begin = System.nanoTime();
                live.expect(200, ADMIN, "PUT", "/api/users/" + BLUE, "{\"disabled\":true}");
                assertEquals("0", ServerTest.waitFor(() -> "" + connected(live, BLUE).size(), "0", WAIT_MS), "someone without an account is still connected");
                long tookMs = Duration.ofNanos(System.nanoTime() - begin).toMillis();
                assertTrue(tookMs < WAIT_MS, "it took " + tookMs + " ms to end the connections");
                // A browser answers a goodbye that still reached it, which lets the server close the connection.
                Closing.quietly(() -> browser.getOutputStream().write(GOODBYE_FRAME));
                for (SSLSocket s : stuck) {
                    assertTrue(isEnded(s), "a connection is still open");
                }
                healthy.send(ServerTest.sa("HEALTHY-1", "Still here"));
                assertEquals("Still here", ServerTest.waitFor(() -> live.server.broker.byUid("HEALTHY-1").callsign, "Still here", WAIT_MS));
            } finally {
                for (SSLSocket s : stuck) {
                    s.close();
                }
            }
        }
    }

    private static boolean isEnded(SSLSocket s) {
        try {
            s.setSoTimeout(WAIT_MS);
            s.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
            return true;
        } catch (java.net.SocketTimeoutException e) {
            return false;
        } catch (IOException e) {
            return true;
        }
    }
}
