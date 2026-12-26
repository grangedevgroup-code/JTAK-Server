package org.jtak.util;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Memory for messages and requests that are being received or handled, shared by all connections. */
public final class MemoryBudget {
    /** What all connections of this server share. */
    public static final MemoryBudget SERVER = new MemoryBudget(MemoryShare.bytes(MemoryShare.REQUESTS_PERCENT), Duration.ofSeconds(30), Duration.ofSeconds(10));

    /** What all live views of video share. */
    public static final MemoryBudget LIVE_VIDEO = of(MemoryShare.bytes(MemoryShare.LIVE_VIDEO_PERCENT));

    /** What every request may use without asking. */
    public static final long SMALL_BYTES = 16L << 10;
    // An event is in memory as read, as parsed and as the text of an answer while that grows.
    private static final int COPIES_OF_ONE = 6;

    private final long mostBytes;
    private final Duration alwaysAllowed;
    private final Duration longestWait;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition freed = lock.newCondition();
    // Whoever has held memory the longest comes first.
    private final Set<Holding> holders = new LinkedHashSet<>();
    private long used;
    // Clients without a sign-in together get at most half of the memory.
    private long usedByStrangers;

    /** Thrown when there is no memory for a message or request in time. */
    public static final class ShortException extends IOException {
        private static final long serialVersionUID = 1L;

        ShortException(long bytes) {
            super("the server has no memory left for " + bytes + " bytes; try again later or give the server more memory");
        }
    }

    /** Nobody is cut off sooner than the allowed time, and nobody waits for memory longer than the longest wait. */
    MemoryBudget(long mostBytes, Duration alwaysAllowed, Duration longestWait) {
        this.mostBytes = mostBytes;
        this.alwaysAllowed = alwaysAllowed;
        this.longestWait = longestWait;
    }

    /** A budget of this size where nobody waits for memory. */
    public static MemoryBudget of(long mostBytes) {
        return new MemoryBudget(mostBytes, Duration.ZERO, Duration.ZERO);
    }

    /** Asked before something needs this much memory in all, which is refused with an error when there is not enough. */
    public interface Room {
        void resize(long bytes) throws IOException;

        /** Memory that the same connection needs for something else at the same time. */
        default Room part() {
            return this;
        }

        /** Holds memory for one event or line of this size after another, of which small ones need none. */
        default void holdOne(long size) throws IOException {
            resize(size > SMALL_BYTES ? size * COPIES_OF_ONE : 0);
        }

        /** Holds memory for one document after another, as text and as parsed. */
        default void holdDocument(byte[] document) throws IOException {
            long text = document.length > SMALL_BYTES ? (long) document.length * COPIES_OF_ONE : 0;
            long parsed = ParsedSize.of(document);
            resize(text + (parsed > SMALL_BYTES ? parsed : 0));
        }

        /** Reads one message of at most this many bytes, or less when the input ends, holding memory for as much as has arrived. */
        default byte[] read(InputStream in, int most) throws IOException {
            byte[] data = new byte[(int) Math.min(most, SMALL_BYTES)];
            int size = in.readNBytes(data, 0, data.length);
            while (size == data.length && size < most) {
                int larger = (int) Math.min(most, 2L * size);
                holdOne(larger);
                data = Arrays.copyOf(data, larger);
                size += in.readNBytes(data, size, larger - size);
            }
            return size == data.length ? data : Arrays.copyOf(data, size);
        }
    }

    /** For work that is done once and by the server itself. */
    public static final Room UNLIMITED = bytes -> { };

    /** What one connection or request holds, which has to be closed at its end. */
    public final class Holding implements Room, AutoCloseable {
        private final Runnable cutOff;
        private long bytes;
        private long since;
        private boolean isClosed;
        private boolean isStranger;

        private Holding(Runnable cutOff, boolean isStranger) {
            this.cutOff = cutOff;
            this.isStranger = isStranger;
        }

        /** Lets the client use all of the memory from now on, because it has signed in. */
        public void signedIn() {
            lock.lock();
            try {
                usedByStrangers -= isStranger ? bytes : 0;
                isStranger = false;
                freed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        // A single large message is allowed to everybody when nobody else without a sign-in holds anything.
        private boolean fits(long more) {
            boolean isShareFree = !isStranger || usedByStrangers == bytes || usedByStrangers <= mostBytes / 2 - more;
            return isShareFree && used <= mostBytes - more;
        }

        /** Holds this many bytes from now on, or fails when others do not free enough in time. */
        @Override
        public void resize(long wanted) throws IOException {
            lock.lock();
            try {
                add(wanted - bytes);
            } finally {
                lock.unlock();
            }
        }

        // Others may change what this holds while it waits for the lock again.
        private void add(long more) throws IOException {
            if (isClosed) {
                if (more > 0) {
                    throw new IOException("the connection has ended");
                }
                return;
            }
            long end = System.nanoTime() + longestWait.toNanos();
            while (more > 0 && !fits(more)) {
                cutOffSlowest(this);
                if (bytes + more > mostBytes || !Interruptible.succeeded(() -> freed.awaitNanos(end - System.nanoTime()) > 0)) {
                    throw new ShortException(bytes + more);
                }
                if (isClosed) {
                    throw new IOException("the connection has ended");
                }
            }
            change(bytes + more);
        }

        /** Holds this many bytes if they are free at once or nobody else holds any. */
        public boolean tryResize(long wanted) {
            lock.lock();
            try {
                boolean isFree = !isClosed && (used == bytes || fits(wanted - bytes));
                if (isFree) {
                    change(wanted);
                }
                return isFree;
            } finally {
                lock.unlock();
            }
        }

        /** Holds this many bytes if at least as many stay free for others, and returns whether it does. */
        public boolean resizeWithinHalf(long wanted) {
            lock.lock();
            try {
                long others = used - bytes;
                boolean isFree = !isClosed && (wanted <= bytes || wanted <= (mostBytes - others) / 2);
                if (isFree) {
                    change(wanted);
                }
                return isFree;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public Room part() {
            return new Room() {
                private long own;

                @Override
                public void resize(long wanted) throws IOException {
                    lock.lock();
                    try {
                        long more = wanted - own;
                        add(more);
                        own += more;
                    } finally {
                        lock.unlock();
                    }
                }
            };
        }

        private void change(long wanted) {
            if (bytes == 0 && wanted > 0) {
                since = System.nanoTime();
                holders.add(this);
            } else if (wanted == 0) {
                holders.remove(this);
            }
            used += wanted - bytes;
            usedByStrangers += isStranger ? wanted - bytes : 0;
            bytes = wanted;
            freed.signalAll();
        }

        @Override
        public void close() {
            lock.lock();
            try {
                change(0);
                isClosed = true;
            } finally {
                lock.unlock();
            }
        }
    }

    /** Memory for one connection or request, which is cut off when it needs too long while others wait. */
    public Holding holding(Runnable cutOff) {
        return new Holding(cutOff, false);
    }

    /** Memory for a connection that nobody has signed in on yet, which gives way to those of clients that have. */
    public Holding holdingOfStranger(Runnable cutOff) {
        return new Holding(cutOff, true);
    }

    private void cutOffSlowest(Holding waiting) {
        slowest(waiting, true).or(() -> waiting.isStranger ? Optional.empty() : slowest(waiting, false)).ifPresent(slowest -> {
            holders.remove(slowest);
            Thread.ofVirtual().name("cut-off").start(slowest.cutOff);
        });
    }

    private Optional<Holding> slowest(Holding waiting, boolean isStranger) {
        long before = System.nanoTime() - alwaysAllowed.toNanos();
        return holders.stream().filter(holding -> holding != waiting && holding.isStranger == isStranger && holding.since - before <= 0).findFirst();
    }

    /** How many bytes connections without a sign-in hold now. */
    public long usedByStrangers() {
        lock.lock();
        try {
            return usedByStrangers;
        } finally {
            lock.unlock();
        }
    }

    /** How many bytes all connections hold now. */
    public long used() {
        lock.lock();
        try {
            return used;
        } finally {
            lock.unlock();
        }
    }
}
