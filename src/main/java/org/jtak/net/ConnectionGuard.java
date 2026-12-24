package org.jtak.net;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

// Caps the connections open per address and in total, and closes connections that stall before they are ready.
public final class ConnectionGuard {
    private static final Logger LOG = Logger.getLogger(ConnectionGuard.class.getName());
    public static final int DEFAULT_HANDSHAKE_SECONDS = 60;
    // Most file descriptors kept free for stores, logs and outgoing links when the cap follows the system limit.
    private static final long RESERVED_DESCRIPTORS = 1024;
    // Fraction of a small descriptor limit kept free, as a divisor, so a limit of 1024 still admits 768 connections.
    private static final long RESERVED_SHARE_DIVISOR = 4;
    private static final long WARNING_GAP_MILLIS = 10_000;
    private static final long MIN_CHECK_MILLIS = 10;
    private static final long MAX_CHECK_MILLIS = 1000;
    private static final long FIRST_ACCEPT_RETRY_MILLIS = 50;
    private static final long LAST_ACCEPT_RETRY_MILLIS = 1000;
    private static final long STOP_WAIT_SECONDS = 5;
    private static final long NANOS_PER_MILLI = 1_000_000;
    private static final long MILLIS_PER_SECOND = 1000;

    private final IntSupplier perAddress;
    private final IntSupplier total;
    private final IntSupplier handshakeSeconds;
    private final Map<InetAddress, Integer> byAddress = new ConcurrentHashMap<>();
    private final AtomicInteger open = new AtomicInteger();
    private final Map<ServerSocket, CountDownLatch> accepting = new ConcurrentHashMap<>();
    private final Map<Socket, Long> due = new ConcurrentHashMap<>();
    private final AtomicLong refused = new AtomicLong();
    private final AtomicLong lastWarning = new AtomicLong();
    private boolean watching;
    // Told why a connection was refused, at most once per warning gap.
    public volatile Consumer<String> onRefused;

    // A total of zero follows the file descriptor limit, and a negative total or a per-address of zero means no cap.
    public ConnectionGuard(IntSupplier perAddress, IntSupplier total, IntSupplier handshakeSeconds) {
        this.perAddress = perAddress;
        this.total = total;
        this.handshakeSeconds = handshakeSeconds;
    }

    // A guard with no caps that closes connections still not ready after the default handshake allowance.
    public static ConnectionGuard uncapped() {
        return new ConnectionGuard(() -> 0, () -> -1, () -> DEFAULT_HANDSHAKE_SECONDS);
    }

    // Accepts connections until the listener closes, serving each one the caps admit on its own thread.
    public void accept(ServerSocket listener, String name, Thread.Builder threads, Consumer<Socket> serve) {
        CountDownLatch ended = new CountDownLatch(1);
        accepting.put(listener, ended);
        try {
            acceptAll(listener, name, threads, serve);
        } finally {
            accepting.remove(listener);
            ended.countDown();
        }
    }

    // Closes a listener and waits until its port is free to open again.
    public void stop(ServerSocket listener) throws IOException {
        CountDownLatch ended = accepting.get(listener);
        listener.close();
        if (ended == null) {
            return;
        }
        try {
            if (!ended.await(STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                LOG.warning("port " + listener.getLocalPort() + " is still closing");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void acceptAll(ServerSocket listener, String name, Thread.Builder threads, Consumer<Socket> serve) {
        long retry = 0;
        while (!listener.isClosed()) {
            Socket s;
            try {
                s = listener.accept();
                retry = 0;
            } catch (IOException e) {
                if (listener.isClosed()) {
                    return;
                }
                retry = Math.clamp(retry * 2, FIRST_ACCEPT_RETRY_MILLIS, LAST_ACCEPT_RETRY_MILLIS);
                LOG.log(Level.WARNING, name + " could not accept a connection, retrying in " + retry + " ms", e);
                if (!pause(retry)) {
                    return;
                }
                continue;
            }
            if (!admit(s)) {
                closeQuietly(s);
                continue;
            }
            expect(s);
            threads.start(() -> {
                try {
                    serve.accept(s);
                } finally {
                    ready(s);
                    release(s);
                }
            });
        }
    }

    // Counts a new connection, or counts nothing and returns false when it would pass a cap.
    boolean admit(Socket s) {
        InetAddress from = s.getInetAddress();
        int all = open.incrementAndGet();
        int fromHere = byAddress.merge(from, 1, Integer::sum);
        int capHere = perAddress.getAsInt();
        long capAll = totalCap();
        boolean overHere = capHere > 0 && fromHere > capHere;
        if (overHere || capAll > 0 && all > capAll) {
            release(s);
            warnRefused(from, overHere, overHere ? capHere : capAll);
            return false;
        }
        return true;
    }

    private void release(Socket s) {
        open.decrementAndGet();
        byAddress.computeIfPresent(s.getInetAddress(), (k, v) -> v <= 1 ? null : v - 1);
    }

    // How many admitted connections are open now.
    public int open() {
        return open.get();
    }

    // The largest number of connections admitted at once, or zero for no cap.
    long totalCap() {
        int set = total.getAsInt();
        if (set != 0) {
            return Math.max(0, set);
        }
        return ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.UnixOperatingSystemMXBean u
                ? capForDescriptors(u.getMaxFileDescriptorCount()) : 0;
    }

    // The connection cap for a descriptor limit, keeping a quarter of it free up to RESERVED_DESCRIPTORS.
    static long capForDescriptors(long limit) {
        if (limit <= 0) {
            return 0;
        }
        long reserved = Math.min(RESERVED_DESCRIPTORS, limit / RESERVED_SHARE_DIVISOR);
        return Math.max(1, limit - reserved);
    }

    // Closes the socket unless ready is called for it within the handshake allowance.
    public void expect(Socket s) {
        long millis = Math.max(1, handshakeSeconds.getAsInt()) * MILLIS_PER_SECOND;
        due.put(s, System.nanoTime() + millis * NANOS_PER_MILLI);
        watch();
    }

    // Ends the handshake allowance for a connection that has proven it is a working client.
    public void ready(Socket s) {
        due.remove(s);
    }

    private synchronized void watch() {
        if (!watching) {
            watching = true;
            Thread.ofVirtual().name("connection-guard").start(this::closeStalled);
        }
    }

    private void closeStalled() {
        long check = Math.clamp(handshakeSeconds.getAsInt() * MILLIS_PER_SECOND / 4, MIN_CHECK_MILLIS, MAX_CHECK_MILLIS);
        while (pause(check)) {
            long now = System.nanoTime();
            for (Map.Entry<Socket, Long> e : due.entrySet()) {
                if (now - e.getValue() >= 0 && due.remove(e.getKey(), e.getValue())) {
                    LOG.fine("closed a stalled connection from " + e.getKey().getInetAddress());
                    closeQuietly(e.getKey());
                }
            }
            synchronized (this) {
                if (due.isEmpty()) {
                    watching = false;
                    return;
                }
            }
        }
        synchronized (this) {
            watching = false;
        }
    }

    private void warnRefused(InetAddress from, boolean overHere, long cap) {
        long count = refused.incrementAndGet();
        long now = System.currentTimeMillis();
        long last = lastWarning.get();
        if (now - last >= WARNING_GAP_MILLIS && lastWarning.compareAndSet(last, now)) {
            String why = overHere
                    ? from.getHostAddress() + " has its maximum of " + cap + " connections (limits.maxConnectionsPerAddress)"
                    : "the server has its maximum of " + cap + " connections (limits.maxConnections)";
            LOG.warning("refused a connection because " + why + "; " + count + " refused so far");
            Consumer<String> tell = onRefused;
            if (tell != null) {
                tell.accept(why + "; " + count + " refused so far");
            }
        }
    }

    // Waits, returning false when the thread is interrupted.
    private static boolean pause(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException e) {
            LOG.log(Level.FINE, "could not close a socket", e);
        }
    }
}
