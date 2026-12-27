package org.jtak.util;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** What waits for one receiver, limited so that receivers who do not read cannot use up the memory of the server. */
public final class Outbox<T extends Outbox.Item> {
    // Every receiver may fill half of what is still free, so a few that stopped reading leave room for the others.
    private static final int SHARE_OF_FREE = 2;
    // Large items get less, so that small ones still fit behind them.
    private static final int SHARE_FOR_LARGE = 3;
    private static final long LARGE_BYTES = 64L << 10;
    // A receiver may always have this much waiting in small items, so one that keeps up gets them even when memory is short.
    static final long ALWAYS_BYTES = 64L << 10;
    private static final long RECHECK_NANOS = Duration.ofMillis(200).toNanos();
    private static final Memory SERVER = new Memory(MemoryShare.bytes(MemoryShare.ON_ITS_WAY_PERCENT));

    /** Something that can wait for several receivers at once. */
    public abstract static class Item {
        final AtomicInteger receivers = new AtomicInteger();

        /** About how many bytes it takes in memory, which must stay the same. */
        protected abstract long memory();
    }

    /** A value whose size is known. */
    public static final class Sized<V> extends Item {
        public final V value;
        private final long bytes;

        public Sized(V value, long bytes) {
            this.value = value;
            this.bytes = bytes;
        }

        @Override
        protected long memory() {
            return bytes;
        }
    }

    /** The memory that several receivers share, where an item that waits for many of them counts once. */
    static final class Memory {
        private final long most;
        private final AtomicLong used = new AtomicLong();

        Memory(long most) {
            this.most = most;
        }

        long used() {
            return used.get();
        }
    }

    private final int mostItems;
    private final Memory memory;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition arrived = lock.newCondition();
    private final Condition roomMade = lock.newCondition();
    private final Deque<T> queue = new ArrayDeque<>();
    // The item being written, which stays in memory until the receiver has read it.
    private T taken;
    private long own;
    private long ownSmall;
    private boolean closed;

    public Outbox(int mostItems) {
        this(mostItems, SERVER);
    }

    Outbox(int mostItems, Memory memory) {
        this.mostItems = mostItems;
        this.memory = memory;
    }

    /** Adds an item, or returns false when too much is waiting already. */
    public boolean offer(T item) {
        lock.lock();
        try {
            return addIfRoom(item);
        } finally {
            lock.unlock();
        }
    }

    /** Adds an item as soon as there is room, or returns false when that takes too long. */
    public boolean offer(T item, Duration limit) throws InterruptedException {
        long end = System.nanoTime() + limit.toNanos();
        lock.lockInterruptibly();
        try {
            boolean isAdded = addIfRoom(item);
            long left = end - System.nanoTime();
            while (!isAdded && !closed && left > 0) {
                roomMade.awaitNanos(Math.min(left, RECHECK_NANOS));
                isAdded = addIfRoom(item);
                left = end - System.nanoTime();
            }
            return isAdded;
        } finally {
            lock.unlock();
        }
    }

    private boolean addIfRoom(T item) {
        boolean isAdded = !closed && queue.size() < mostItems && hasRoom(item);
        if (isAdded) {
            own += item.memory();
            ownSmall += ifSmall(item);
            if (item.receivers.getAndIncrement() == 0) {
                memory.used.addAndGet(item.memory());
            }
            queue.add(item);
            arrived.signal();
        }
        return isAdded;
    }

    // Small items are measured only against other small ones, and a receiver with nothing waiting may get an item that is larger than its share.
    private boolean hasRoom(T item) {
        long free = memory.most - memory.used.get();
        if (item.memory() <= LARGE_BYTES) {
            return ownSmall + item.memory() <= Math.max(ALWAYS_BYTES, free / SHARE_OF_FREE);
        }
        boolean isOnlyOne = own == 0 && (item.receivers.get() > 0 || item.memory() <= free);
        return isOnlyOne || own + item.memory() <= free / SHARE_FOR_LARGE;
    }

    private static long ifSmall(Item item) {
        return item.memory() > LARGE_BYTES ? 0 : item.memory();
    }

    /** The next item, which counts as waiting until the one after it is asked for, or null when none came in this time. */
    public T poll(Duration limit) throws InterruptedException {
        long left = limit.toNanos();
        lock.lockInterruptibly();
        try {
            written();
            while (queue.isEmpty() && !closed && left > 0) {
                left = arrived.awaitNanos(left);
            }
            taken = queue.poll();
            return taken;
        } finally {
            lock.unlock();
        }
    }

    /** The next item if one is waiting already, or null. */
    public T poll() {
        lock.lock();
        try {
            written();
            taken = queue.poll();
            return taken;
        } finally {
            lock.unlock();
        }
    }

    /** How many items wait to be asked for. */
    public int size() {
        lock.lock();
        try {
            return queue.size();
        } finally {
            lock.unlock();
        }
    }

    /** Lets go of everything that waits and takes nothing more. */
    public void close() {
        lock.lock();
        try {
            closed = true;
            written();
            queue.forEach(this::letGo);
            queue.clear();
            arrived.signalAll();
            roomMade.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void written() {
        if (taken != null) {
            letGo(taken);
            taken = null;
            roomMade.signal();
        }
    }

    private void letGo(T item) {
        own -= item.memory();
        ownSmall -= ifSmall(item);
        if (item.receivers.decrementAndGet() == 0) {
            memory.used.addAndGet(-item.memory());
        }
    }
}
