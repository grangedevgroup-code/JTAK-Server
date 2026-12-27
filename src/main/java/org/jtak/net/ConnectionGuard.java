package org.jtak.net;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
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
import org.jtak.util.Closing;
import org.jtak.util.Interruptible;
import org.jtak.util.MemoryShare;
import org.jtak.util.Turns;

// Caps the connections open per address and in total, and closes connections that stall before they are ready.
public final class ConnectionGuard {
    private static final Logger LOG = Logger.getLogger(ConnectionGuard.class.getName());
    public static final int DEFAULT_HANDSHAKE_SECONDS = 60;
    // Most file descriptors kept free for stores, logs and outgoing links when the cap follows the system limit.
    private static final long RESERVED_DESCRIPTORS = 1024;
    // Fraction of a small descriptor limit kept free, as a divisor, so a limit of 1024 still admits 768 connections.
    private static final long RESERVED_SHARE_DIVISOR = 4;
    /** The size of the buffers of a connection, which nobody has to sign in for. */
    public static final int BUFFER_BYTES = 16 << 10;
    // About what a connection takes with its buffers and encryption while nothing is sent.
    private static final long CONNECTION_BYTES = 80 << 10;
    // A client that needs longer than this to say something makes room for new ones when the server is full.
    private static final Duration REPLACED_AFTER = Duration.ofSeconds(5);
    private static final long WARNING_GAP_MILLIS = 10_000;
    private static final long MIN_CHECK_MILLIS = 10;
    private static final long MAX_CHECK_MILLIS = 1000;
    private static final long FIRST_ACCEPT_RETRY_MILLIS = 50;
    private static final long LAST_ACCEPT_RETRY_MILLIS = 1000;
    private static final long STOP_WAIT_SECONDS = 5;
    private static final long NANOS_PER_MILLI = 1_000_000;
    // Long enough for a radio link of 1200 bits per second to take one chunk.
    private static final long WRITE_ALLOWANCE_MILLIS = 120_000;
    private static final int WRITE_CHUNK_BYTES = 16 * 1024;
    private static final long MILLIS_PER_SECOND = 1000;

    private final IntSupplier perAddress;
    private final IntSupplier total;
    private final IntSupplier handshakeSeconds;
    private final Map<InetAddress, Integer> byAddress = new ConcurrentHashMap<>();
    private final AtomicInteger open = new AtomicInteger();
    private final Map<ServerSocket, CountDownLatch> accepting = new ConcurrentHashMap<>();
    private final Map<Socket, Long> due = new ConcurrentHashMap<>();
    // Connections that nobody has signed in on, with the time each was last heard from.
    private final Map<Socket, Long> strangers = new ConcurrentHashMap<>();
    private final AtomicLong refused = new AtomicLong();
    private final AtomicLong lastWarning = new AtomicLong();
    private boolean watching;
    volatile long writeAllowanceMillis = WRITE_ALLOWANCE_MILLIS;
    volatile Duration replacedAfter = REPLACED_AFTER;
    volatile SystemBuffers buffers = SystemBuffers.ofThisComputer();
    volatile long memory = Runtime.getRuntime().maxMemory();
    // Told why a connection was refused, at most once per warning gap.
    public volatile Consumer<String> onRefused;

    // A total of zero follows the file descriptor limit and the memory, and a negative total or a per-address of zero means no cap.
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
        if (!Interruptible.succeeded(() -> ended.await(STOP_WAIT_SECONDS, TimeUnit.SECONDS))) {
            LOG.warning("port " + listener.getLocalPort() + " is still closing");
        }
    }

    private void acceptAll(ServerSocket listener, String name, Thread.Builder threads, Consumer<Socket> serve) {
        long retry = 0;
        while (!listener.isClosed()) {
            try {
                acceptNext(listener, threads, serve);
                retry = 0;
            } catch (IOException | OutOfMemoryError e) {
                if (listener.isClosed()) {
                    return;
                }
                retry = Math.clamp(retry * 2, FIRST_ACCEPT_RETRY_MILLIS, LAST_ACCEPT_RETRY_MILLIS);
                LOG.log(Level.WARNING, name + " could not accept a connection, retrying in " + retry + " ms", e);
                if (!Interruptible.pause(retry)) {
                    return;
                }
            }
        }
    }

    // Serves the next connection, or closes it when the system refuses its thread, which Java reports as an OutOfMemoryError.
    private void acceptNext(ServerSocket listener, Thread.Builder threads, Consumer<Socket> serve) throws IOException {
        Socket s = listener.accept();
        if (!admit(s)) {
            Closing.quietly(s);
            return;
        }
        boolean isStarted = false;
        try {
            expect(s);
            strangers.put(s, System.nanoTime());
            buffers.forStranger(s);
            threads.start(() -> {
                try {
                    serve.accept(s);
                } finally {
                    end(s);
                }
            });
            isStarted = true;
        } finally {
            if (!isStarted) {
                end(s);
                Closing.quietly(s);
            }
        }
    }

    private void end(Socket s) {
        ready(s);
        strangers.remove(s);
        release(s);
    }

    // Counts a new connection, or counts nothing and returns false when it would pass a cap.
    boolean admit(Socket s) {
        InetAddress from = s.getInetAddress();
        int all = open.incrementAndGet();
        int fromHere = byAddress.merge(from, 1, Integer::sum);
        int capHere = perAddress.getAsInt();
        long capAll = totalCap();
        boolean overHere = capHere > 0 && fromHere > capHere;
        boolean isFull = capAll > 0 && all > capAll;
        // Half of the places are kept for clients that sign in, unless an operator has set how many connections there may be.
        long capStrangers = total.getAsInt() == 0 ? Math.max(1, capAll / 2) : Long.MAX_VALUE;
        if (overHere || (isFull || strangers.size() >= capStrangers) && !closeLongestSilent()) {
            release(s);
            String why = "the server has its maximum of " + (isFull ? capAll + " connections" : capStrangers + " connections without a sign-in")
                    + " (limits.maxConnections, or what its memory and open file limit allow)";
            warnRefused(overHere ? from.getHostAddress() + " has its maximum of " + capHere + " connections (limits.maxConnectionsPerAddress)" : why);
            return false;
        }
        return true;
    }

    // Closes the connection without a sign-in that has been silent the longest, or returns false when all of them are recent.
    private boolean closeLongestSilent() {
        long now = System.nanoTime();
        Map.Entry<Socket, Long> longest = strangers.entrySet().stream().min(Comparator.comparingLong(e -> e.getValue() - now)).orElse(null);
        boolean isClosing = longest != null && now - longest.getValue() >= replacedAfter.toNanos()
                && strangers.remove(longest.getKey(), longest.getValue());
        if (isClosing) {
            Thread.ofVirtual().name("connection-guard").start(() -> Closing.quietly(longest.getKey()));
        }
        return isClosing;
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
        long byMemory = capForMemory(memory);
        long byDescriptors = ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.UnixOperatingSystemMXBean u
                ? capForDescriptors(u.getMaxFileDescriptorCount()) : 0;
        return byDescriptors > 0 ? Math.min(byDescriptors, byMemory) : byMemory;
    }

    static long capForMemory(long bytes) {
        return Math.max(1, MemoryShare.of(bytes, MemoryShare.CONNECTIONS_PERCENT) / CONNECTION_BYTES);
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
        expect(s, Math.max(1, handshakeSeconds.getAsInt()) * MILLIS_PER_SECOND);
    }

    private void expect(Socket s, long millis) {
        due.put(s, System.nanoTime() + millis * NANOS_PER_MILLI);
        watch();
    }

    // Output that ends the connection when the other side stops reading, so nobody holds one open by never taking a reply.
    public OutputStream limited(Socket s, OutputStream out) {
        Turns turns = new Turns();
        return new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] data, int from, int length) throws IOException {
                for (int sent = 0; sent < length; sent += WRITE_CHUNK_BYTES) {
                    expect(s, writeAllowanceMillis);
                    try {
                        out.write(data, from + sent, Math.min(WRITE_CHUNK_BYTES, length - sent));
                    } finally {
                        ready(s);
                    }
                    turns.next();
                }
            }

            @Override
            public void flush() throws IOException {
                out.flush();
            }
        };
    }

    // Ends the handshake allowance for a connection that has proven it is a working client.
    public void ready(Socket s) {
        due.remove(s);
    }

    // Keeps a connection whose client has signed in, also when the server is full.
    public void signedIn(Socket s) {
        ready(s);
        if (strangers.remove(s) != null) {
            buffers.forSignedIn(s);
        }
    }

    // Notes a sign of life from a connection that nobody has to sign in on.
    public void heardFrom(Socket s) {
        strangers.computeIfPresent(s, (known, last) -> System.nanoTime());
    }

    private synchronized void watch() {
        if (!watching) {
            watching = true;
            Thread.ofVirtual().name("connection-guard").start(Interruptible.loop(this::closeStalled));
        }
    }

    private void closeStalled() throws InterruptedException {
        long check = Math.clamp(handshakeSeconds.getAsInt() * MILLIS_PER_SECOND / 4, MIN_CHECK_MILLIS, MAX_CHECK_MILLIS);
        while (true) {
            Thread.sleep(check);
            long now = System.nanoTime();
            // A connection that became ready in this moment is no longer listed and stays open.
            List<Socket> stalled = due.entrySet().stream().filter(e -> now - e.getValue() >= 0)
                    .filter(e -> due.remove(e.getKey(), e.getValue())).map(Map.Entry::getKey).toList();
            stalled.forEach(s -> LOG.fine("closing a stalled connection from " + s.getInetAddress()));
            Closing.all(stalled, Closing::quietly);
            synchronized (this) {
                if (due.isEmpty()) {
                    watching = false;
                    return;
                }
            }
        }
    }

    private void warnRefused(String why) {
        long count = refused.incrementAndGet();
        long now = System.currentTimeMillis();
        long last = lastWarning.getAndUpdate(before -> now - before >= WARNING_GAP_MILLIS ? now : before);
        if (now - last >= WARNING_GAP_MILLIS) {
            LOG.warning("refused a connection because " + why + "; " + count + " refused so far");
            Consumer<String> tell = onRefused;
            if (tell != null) {
                tell.accept(why + "; " + count + " refused so far");
            }
        }
    }
}
