package org.jtak.net;

import org.jtak.TestPorts;
import org.jtak.util.TlsPair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConnectionGuardTest {
    private static final int REOPEN_ROUNDS = 40;
    private static final int SHORT_WAIT_MILLIS = 500;
    private static final long SETTLE_MILLIS = 30_000;
    private static final int SLOW_READS = 8;
    // No computer has this much memory for one thread.
    private static final long NO_SUCH_STACK_BYTES = 1L << 60;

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
    void aConnectionThatEndsFreesOnePlaceOfItsAddress() throws Exception {
        ConnectionGuard guard = new ConnectionGuard(() -> 2, () -> -1, () -> 60);
        CountDownLatch done = new CountDownLatch(1);
        try (ServerSocket ss = listener()) {
            serve(guard, ss, s -> {
                guard.ready(s);
                try (s) {
                    s.getInputStream().read();
                } catch (IOException e) {
                    done.countDown();
                }
            });
            Socket first = connect(ss);
            try (Socket second = connect(ss)) {
                waitForOpen(guard, 2);
                first.close();
                waitForOpen(guard, 1);
                try (Socket next = connect(ss); Socket tooMany = connect(ss)) {
                    assertTrue(!closedByServer(next), "the place of a closed connection stayed taken");
                    assertTrue(closedByServer(tooMany), "a closed connection freed more than one place");
                    assertTrue(!closedByServer(second), "an admitted connection was closed");
                }
            }
        }
        assertEquals(1, done.getCount(), "a connection broke");
    }

    @Test
    void refusesConnectionsPastTheTotalCapAndAdmitsAgainOnceOneEnds() throws Exception {
        ConnectionGuard guard = new ConnectionGuard(() -> 0, () -> 3, () -> 60);
        List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();
        guard.onRefused = told::add;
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
            Socket fifth = connect(ss);
            clients.add(fifth);
            assertTrue(closedByServer(fifth), "a fifth connection passed a total cap of three");
            assertEquals(1, told.size(), "administrators are told about every refused connection");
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

    /** A computer short of memory or threads refuses a new thread with an OutOfMemoryError, which must cost one connection and not the port. */
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "Windows starts a thread whatever stack it asks for")
    void goesOnWhenTheSystemHasNoThreadForAConnection() throws Exception {
        ConnectionGuard guard = ConnectionGuard.uncapped();
        CountDownLatch served = new CountDownLatch(1);
        Thread.Builder.OfPlatform threads = Thread.ofPlatform().daemon().stackSize(NO_SUCH_STACK_BYTES);
        try (ServerSocket listener = listener()) {
            Thread.ofVirtual().start(() -> guard.accept(listener, "test port", threads, s -> served.countDown()));
            try (Socket refused = connect(listener)) {
                refused.setSoTimeout(10_000);
                assertTrue(closedByServer(refused), "a connection that nobody serves stays open");
            }
            waitForOpen(guard, 0);
            threads.stackSize(0);
            try (Socket next = connect(listener)) {
                assertTrue(served.await(10, TimeUnit.SECONDS), "the port stopped working for " + next);
            }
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

    /** How much the system takes for a client that reads nothing, before and after its sign-in. */
    private static long[] keptForASilentClient(boolean isContainer) throws Exception {
        ConnectionGuard guard = ConnectionGuard.uncapped();
        guard.buffers = new SystemBuffers(isContainer);
        long[] kept = new long[2];
        CountDownLatch done = new CountDownLatch(1);
        try (ServerSocket ss = listener()) {
            serve(guard, ss, s -> {
                try (s) {
                    kept[0] = s.getSendBufferSize();
                    guard.signedIn(s);
                    kept[1] = s.getSendBufferSize();
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                } finally {
                    done.countDown();
                }
            });
            try (Socket client = connect(ss)) {
                assertTrue(done.await(SETTLE_MILLIS, TimeUnit.MILLISECONDS));
                assertEquals(-1, client.getInputStream().read());
            }
        }
        return kept;
    }

    @Test
    void inAContainerTheSystemKeepsLittleForAClient() throws Exception {
        long[] kept = keptForASilentClient(true);
        assertTrue(kept[0] <= 128 << 10, "a client without a sign-in gets " + kept[0]);
        assertTrue(kept[1] > kept[0] && kept[1] <= 400 << 10, "a client that signed in gets " + kept[1]);
    }

    @Test
    void outsideOfAContainerTheSystemChoosesTheBuffers() throws Exception {
        long[] kept = keptForASilentClient(false);
        assertEquals(kept[0], kept[1]);
    }

    @Test
    void aClientThatIsGoneAlreadyIsNoFault() throws Exception {
        Socket gone = new Socket();
        gone.close();
        assertDoesNotThrow(() -> new SystemBuffers(true).forStranger(gone));
    }

    @Test
    void whenTheServerIsFullTheLongestSilentConnectionMakesRoom() throws Exception {
        ConnectionGuard guard = new ConnectionGuard(() -> 0, () -> 3, () -> 60);
        CountDownLatch done = new CountDownLatch(1);
        List<Socket> clients = new ArrayList<>();
        try (ServerSocket ss = listener()) {
            AtomicInteger served = new AtomicInteger();
            serve(guard, ss, s -> {
                if (served.incrementAndGet() == 1) {
                    guard.signedIn(s);
                }
                guard.ready(s);
                try (s) {
                    while (s.getInputStream().read() >= 0) {
                        guard.heardFrom(s);
                    }
                } catch (IOException e) {
                    return;
                }
            });
            clients.add(connect(ss));
            waitForOpen(guard, 1);
            Socket talking = connect(ss);
            clients.add(talking);
            waitForOpen(guard, 2);
            Socket silent = connect(ss);
            clients.add(silent);
            waitForOpen(guard, 3);
            Socket early = connect(ss);
            clients.add(early);
            assertTrue(closedByServer(early), "a connection that is new itself was replaced");
            guard.replacedAfter = java.time.Duration.ZERO;
            talking.getOutputStream().write(1);
            Thread.sleep(200);
            Socket newest = connect(ss);
            clients.add(newest);
            assertTrue(closedByServer(silent), "a silent connection kept its place on a full server");
            waitForOpen(guard, 3);
            for (Socket open : List.of(clients.getFirst(), talking, newest)) {
                open.setSoTimeout(200);
                assertThrows(java.net.SocketTimeoutException.class, () -> open.getInputStream().read(), "a connection that should stay was closed");
            }
        } finally {
            done.countDown();
            for (Socket c : clients) {
                c.close();
            }
        }
    }

    @Test
    void halfOfThePlacesAreKeptForClientsThatSignIn() throws Exception {
        int[] total = {0};
        ConnectionGuard guard = new ConnectionGuard(() -> 0, () -> total[0], () -> 60);
        // Six places of 80 KB each are 28 percent of this much memory.
        guard.memory = 1_760_000;
        assertEquals(6, guard.totalCap());
        CountDownLatch done = new CountDownLatch(1);
        List<Socket> clients = new ArrayList<>();
        try (ServerSocket ss = listener()) {
            serve(guard, ss, holdUntil(guard, done));
            for (int i = 0; i < 3; i++) {
                clients.add(connect(ss));
            }
            waitForOpen(guard, 3);
            clients.add(connect(ss));
            assertTrue(closedByServer(clients.getLast()), "more than half of the places went to clients that did not sign in");
            total[0] = 6;
            clients.add(connect(ss));
            waitForOpen(guard, 4);
        } finally {
            done.countDown();
            for (Socket c : clients) {
                c.close();
            }
        }
    }

    @Test
    void aTotalOfZeroFollowsTheMemoryAndTheFileDescriptorLimit() {
        assertEquals(3670, ConnectionGuard.capForMemory(1 << 30));
        assertEquals(1, ConnectionGuard.capForMemory(1));
        ConnectionGuard guard = new ConnectionGuard(() -> 0, () -> 0, () -> 60);
        assertTrue(guard.totalCap() > 0 && guard.totalCap() <= ConnectionGuard.capForMemory(Runtime.getRuntime().maxMemory()));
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

    /** A reply that nobody reads must not hold a connection forever, and a slow reader must get all of it. */
    @Test
    void aReplyThatNobodyReadsEndsTheConnection() throws Exception {
        ConnectionGuard guard = ConnectionGuard.uncapped();
        guard.writeAllowanceMillis = SHORT_WAIT_MILLIS;
        try (TlsPair stuck = new TlsPair(); TlsPair slow = new TlsPair()) {
            Thread writer = TlsPair.fill(guard.limited(stuck.near, stuck.near.getOutputStream()));
            assertTrue(writer.join(Duration.ofMillis(SETTLE_MILLIS)), "the write still waits");
            assertTrue(stuck.isNearEnded(), "the connection stays open");

            byte[] reply = new byte[SLOW_READS * (4 << 20)];
            Thread sender = Thread.ofVirtual().start(() -> {
                try (OutputStream out = guard.limited(slow.near, slow.near.getOutputStream())) {
                    out.write(1);
                    out.write(reply);
                    out.flush();
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            for (int i = 0; i < SLOW_READS; i++) {
                assertEquals(reply.length / SLOW_READS, slow.far.getInputStream().readNBytes(reply.length / SLOW_READS).length);
                Thread.sleep(SHORT_WAIT_MILLIS / 4);
            }
            assertEquals(1, slow.far.getInputStream().readNBytes(1).length);
            assertTrue(sender.join(Duration.ofMillis(SETTLE_MILLIS)));
            assertTrue(!slow.near.isClosed(), "a slow reader was cut off");
        }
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

    @Test
    void anInterruptedListenerStopsRetrying() throws Exception {
        CountDownLatch failed = new CountDownLatch(1);
        try (ServerSocket broken = new ServerSocket() {
            @Override
            public Socket accept() throws IOException {
                failed.countDown();
                throw new IOException("Too many open files");
            }
        }) {
            Thread listening = Thread.ofVirtual().start(() -> ConnectionGuard.uncapped().accept(broken, "test port", Thread.ofVirtual(), s -> { }));
            assertTrue(failed.await(SETTLE_MILLIS, TimeUnit.MILLISECONDS));
            listening.interrupt();
            assertTrue(listening.join(java.time.Duration.ofMillis(SETTLE_MILLIS)), "the interrupted listener goes on");
        }
    }

    @Test
    void aListenerThatDoesNotEndIsReported() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch over = new CountDownLatch(1);
        ServerSocket stuck = new ServerSocket() {
            @Override
            public Socket accept() throws IOException {
                waiting.countDown();
                org.jtak.util.Interruptible.finished(over::await);
                throw new IOException("closed");
            }
        };
        ConnectionGuard guard = ConnectionGuard.uncapped();
        serve(guard, stuck, s -> { });
        assertTrue(waiting.await(SETTLE_MILLIS, TimeUnit.MILLISECONDS));
        try (org.jtak.util.KeptLog log = new org.jtak.util.KeptLog(ConnectionGuard.class)) {
            guard.stop(stuck);
            assertTrue(log.has("is still closing"), log.lines::toString);
        } finally {
            over.countDown();
        }
    }
}
