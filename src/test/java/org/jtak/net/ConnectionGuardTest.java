package org.jtak.net;

import org.jtak.TestPorts;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConnectionGuardTest {
    private static final int REOPEN_ROUNDS = 40;
    private static final int SHORT_WAIT_MILLIS = 500;
    private static final long SETTLE_MILLIS = 5000;

    private static ServerSocket listener() throws IOException {
        ServerSocket s = new ServerSocket();
        s.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        return s;
    }

    private static Socket connect(ServerSocket to) throws IOException {
        Socket s = new Socket(InetAddress.getLoopbackAddress(), to.getLocalPort());
        s.setSoTimeout(SHORT_WAIT_MILLIS);
        return s;
    }

    private static void serve(ConnectionGuard guard, ServerSocket ss, Consumer<Socket> serve) {
        Thread.ofVirtual().start(() -> guard.accept(ss, "test port", Thread.ofVirtual(), serve));
    }

    // True when the server closed the connection, false when it is still open and silent.
    private static boolean closedByServer(Socket s) throws IOException {
        try {
            return s.getInputStream().read() < 0;
        } catch (SocketTimeoutException e) {
            return false;
        } catch (SocketException e) {
            return true;
        }
    }

    private static void waitForOpen(ConnectionGuard guard, int count) throws InterruptedException {
        long end = System.currentTimeMillis() + SETTLE_MILLIS;
        while (guard.open() != count && System.currentTimeMillis() < end) {
            Thread.sleep(10);
        }
        assertEquals(count, guard.open());
    }

    // Serves a connection by marking it ready and holding it open until the test releases it.
    private static Consumer<Socket> holdUntil(ConnectionGuard guard, CountDownLatch done) {
        return s -> {
            guard.ready(s);
            try (s) {
                done.await();
            } catch (IOException | InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
    }

    @Test
    void refusesConnectionsPastTheCapForOneAddress() throws Exception {
        ConnectionGuard guard = new ConnectionGuard(() -> 2, () -> -1, () -> 60);
        CountDownLatch done = new CountDownLatch(1);
        List<Socket> clients = new ArrayList<>();
        try (ServerSocket ss = listener()) {
            serve(guard, ss, holdUntil(guard, done));
            clients.add(connect(ss));
            clients.add(connect(ss));
            waitForOpen(guard, 2);
            Socket third = connect(ss);
            clients.add(third);
            assertTrue(closedByServer(third), "a third connection from one address was admitted");
            assertTrue(!closedByServer(clients.get(0)), "an admitted connection was closed");
        } finally {
            done.countDown();
            for (Socket c : clients) {
                c.close();
            }
        }
    }

    @Test
    void refusesConnectionsPastTheTotalCapAndAdmitsAgainOnceOneEnds() throws Exception {
        ConnectionGuard guard = new ConnectionGuard(() -> 0, () -> 3, () -> 60);
        CountDownLatch done = new CountDownLatch(1);
        List<Socket> clients = new ArrayList<>();
        try (ServerSocket ss = listener()) {
            AtomicInteger served = new AtomicInteger();
            serve(guard, ss, s -> {
                if (served.incrementAndGet() == 1) {
                    try (s) {
                        return;
                    } catch (IOException e) {
                        return;
                    }
                }
                holdUntil(guard, done).accept(s);
            });
            Socket first = connect(ss);
            assertTrue(closedByServer(first), "the first connection was not served and closed");
            first.close();
            waitForOpen(guard, 0);
            for (int i = 0; i < 3; i++) {
                clients.add(connect(ss));
            }
            waitForOpen(guard, 3);
            Socket fourth = connect(ss);
            clients.add(fourth);
            assertTrue(closedByServer(fourth), "a fourth connection passed a total cap of three");
            assertEquals(3, guard.open());
        } finally {
            done.countDown();
            for (Socket c : clients) {
                c.close();
            }
        }
    }

    @Test
    void closesAConnectionThatTricklesBytesWithoutBecomingReady() throws Exception {
        ConnectionGuard guard = new ConnectionGuard(() -> 0, () -> -1, () -> 1);
        try (ServerSocket ss = listener()) {
            serve(guard, ss, s -> {
                try (s; InputStream in = s.getInputStream()) {
                    while (in.read() >= 0) {
                        continue;
                    }
                } catch (IOException e) {
                    return;
                }
            });
            long start = System.nanoTime();
            try (Socket c = connect(ss)) {
                boolean closed = false;
                for (int i = 0; i < 40 && !closed; i++) {
                    try {
                        c.getOutputStream().write('x');
                        closed = closedByServer(c);
                    } catch (IOException e) {
                        closed = true;
                    }
                }
                long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                assertTrue(closed, "a connection that never became ready stayed open for " + millis + " ms");
                assertTrue(millis >= 900, "the connection closed before its allowance ran out, after " + millis + " ms");
            }
            waitForOpen(guard, 0);
        }
    }

    @Test
    void aReadyConnectionOutlivesTheAllowance() throws Exception {
        ConnectionGuard guard = new ConnectionGuard(() -> 0, () -> -1, () -> 1);
        CountDownLatch done = new CountDownLatch(1);
        try (ServerSocket ss = listener(); Socket c = connect(ss)) {
            serve(guard, ss, holdUntil(guard, done));
            waitForOpen(guard, 1);
            Thread.sleep(2000);
            assertTrue(!closedByServer(c), "a ready connection was closed by the handshake allowance");
        } finally {
            done.countDown();
        }
    }

    @Test
    void keepsAcceptingAfterAcceptFailsWithoutSpinning() throws Exception {
        AtomicInteger failures = new AtomicInteger();
        long[] firstFailure = new long[1];
        long[] lastFailure = new long[1];
        ServerSocket flaky = new ServerSocket() {
            @Override
            public Socket accept() throws IOException {
                int n = failures.incrementAndGet();
                if (n <= 4) {
                    long now = System.nanoTime();
                    if (n == 1) {
                        firstFailure[0] = now;
                    }
                    lastFailure[0] = now;
                    throw new IOException("Too many open files");
                }
                return super.accept();
            }
        };
        flaky.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        ConnectionGuard guard = ConnectionGuard.uncapped();
        CountDownLatch served = new CountDownLatch(1);
        try (flaky) {
            serve(guard, flaky, s -> {
                served.countDown();
                try {
                    s.close();
                } catch (IOException e) {
                    return;
                }
            });
            Socket c = connect(flaky);
            try {
                assertTrue(served.await(10, TimeUnit.SECONDS), "the listener stopped accepting after accept failed");
            } finally {
                c.close();
            }
            long pausedMillis = TimeUnit.NANOSECONDS.toMillis(lastFailure[0] - firstFailure[0]);
            assertTrue(pausedMillis >= 300, "the accept loop retried without pausing: " + pausedMillis + " ms");
        }
    }

    @Test
    void aTotalOfZeroFollowsTheFileDescriptorLimit() {
        ConnectionGuard guard = new ConnectionGuard(() -> 0, () -> 0, () -> 60);
        boolean unix = java.lang.management.ManagementFactory.getOperatingSystemMXBean()
                instanceof com.sun.management.UnixOperatingSystemMXBean;
        assertEquals(unix, guard.totalCap() > 0);
        assertEquals(0, new ConnectionGuard(() -> 0, () -> -1, () -> 60).totalCap());
        assertEquals(7, new ConnectionGuard(() -> 0, () -> 7, () -> 60).totalCap());
    }

    @Test
    void aSmallDescriptorLimitStillAdmitsMostOfItsConnections() {
        assertEquals(768, ConnectionGuard.capForDescriptors(1024));
        assertEquals(96, ConnectionGuard.capForDescriptors(128));
        assertEquals(3072, ConnectionGuard.capForDescriptors(4096));
        assertEquals(1_047_552, ConnectionGuard.capForDescriptors(1_048_576));
        assertEquals(1, ConnectionGuard.capForDescriptors(1));
        assertEquals(0, ConnectionGuard.capForDescriptors(0));
    }

    @Test
    void aStoppedPortCanBeOpenedAgainAtOnce() throws Exception {
        int port = TestPorts.free();
        for (int round = 0; round < REOPEN_ROUNDS; round++) {
            try (org.jtak.http.HttpServer web = org.jtak.http.HttpServer.plain("127.0.0.1", port,
                    q -> org.jtak.http.Response.text(200, "here"), () -> 0, ConnectionGuard.uncapped())) {
                web.start();
                try (java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient()) {
                    java.net.URI page = java.net.URI.create("http://127.0.0.1:" + port + "/");
                    assertEquals("here", client.send(java.net.http.HttpRequest.newBuilder(page).build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString()).body());
                }
            }
        }
    }
}
