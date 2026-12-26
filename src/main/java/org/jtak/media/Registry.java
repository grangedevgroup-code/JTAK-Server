package org.jtak.media;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jtak.util.Outbox;

/** The live video streams being published on this server, by path. */
public final class Registry {
    private static final int MAX_PATH_CHARS = 200;
    // What a waiting packet takes besides its data.
    private static final int PACKET_OVERHEAD_BYTES = 100;
    public static final String NO_STREAM = "no stream is being published at that path";

    public volatile int maxStreams;
    public volatile Consumer<Stream> onPublish;
    public volatile Consumer<Stream> onUnpublish;
    public volatile BiConsumer<Stream, byte[]> onMetadata;
    private final Map<String, Stream> streams = new LinkedHashMap<>();

    /** A reader's queue of packets, which drops packets instead of slowing the publisher. */
    public static final class Subscriber {
        private final Outbox<Outbox.Sized<Packet>> queue;
        public final AtomicLong dropped = new AtomicLong();
        public final CountDownLatch done = new CountDownLatch(1);

        Subscriber(int buffer) {
            queue = new Outbox<>(buffer);
        }

        void close() {
            done.countDown();
            queue.close();
        }

        /** The next packet, or null when none came in this time or the stream has ended. */
        public Packet next(Duration limit) throws InterruptedException {
            Outbox.Sized<Packet> next = queue.poll(limit);
            return next == null ? null : next.value;
        }

        /** How many packets wait to be asked for. */
        public int waiting() {
            return queue.size();
        }

        public boolean isDone() {
            return done.getCount() == 0;
        }
    }

    /** One published stream and the readers subscribed to it. */
    public static final class Stream {
        public final String name;
        public final Sdp.Description desc;
        public final String publisher;
        public final String source;
        public final Instant started = Instant.now();
        public final AtomicLong packetsIn = new AtomicLong();
        public final AtomicLong bytesIn = new AtomicLong();
        private final Set<Subscriber> subs = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean closed = new AtomicBoolean();
        public final CountDownLatch done = new CountDownLatch(1);
        private final Map<String, Object> meta = new ConcurrentHashMap<>();
        private volatile long lastPacket;
        private final int klvTrack;
        private final BiConsumer<Stream, byte[]> klvSink;
        private final java.io.ByteArrayOutputStream klvBuf = new java.io.ByteArrayOutputStream();

        Stream(String name, Sdp.Description desc, String publisher, String source, BiConsumer<Stream, byte[]> klvSink) {
            this.name = name;
            this.desc = desc;
            this.publisher = publisher;
            this.source = source;
            this.klvTrack = klvSink == null ? -1 : java.util.stream.IntStream.range(0, desc.tracks.size())
                    .filter(i -> desc.tracks.get(i).codec.equalsIgnoreCase("SMPTE336M")).findFirst().orElse(-1);
            this.klvSink = klvSink;
        }

        /** Hands a packet to every reader without waiting on slow ones. */
        public void write(Packet p) {
            packetsIn.incrementAndGet();
            bytesIn.addAndGet(p.data().length);
            lastPacket = System.currentTimeMillis();
            if (p.track() == klvTrack && !p.rtcp()) {
                klv(p.data());
            }
            Outbox.Sized<Packet> packet = new Outbox.Sized<>(p, PACKET_OVERHEAD_BYTES + p.data().length);
            for (Subscriber s : subs) {
                if (!s.queue.offer(packet)) {
                    s.dropped.incrementAndGet();
                }
            }
        }

        private void klv(byte[] pkt) {
            Rtp.Parsed r = Rtp.parse(pkt);
            if (r == null) {
                return;
            }
            byte[] out = null;
            synchronized (klvBuf) {
                klvBuf.writeBytes(r.payload());
                if (r.header().marker() || klvBuf.size() > 1 << 16) {
                    out = klvBuf.toByteArray();
                    klvBuf.reset();
                }
            }
            if (out != null && out.length > 0) {
                klvSink.accept(this, out);
            }
        }

        public Instant lastPacket() {
            long t = lastPacket;
            return t == 0 ? null : Instant.ofEpochMilli(t);
        }

        /** Adds a reader with this many packets of buffer, or returns null when the stream has ended. */
        public Subscriber subscribe(int buffer) {
            Subscriber s = new Subscriber(buffer);
            subs.add(s);
            if (closed.get()) {
                subs.remove(s);
                return null;
            }
            return s;
        }

        public void unsubscribe(Subscriber s) {
            subs.remove(s);
            s.close();
        }

        public int readers() {
            return subs.size();
        }

        public boolean isClosed() {
            return closed.get();
        }

        public Object meta(String k) {
            return meta.get(k);
        }

        public void setMeta(String k, Object v) {
            meta.put(k, v);
        }

        /** Removes a value only while it is still the one given. */
        public void removeMeta(String k, Object v) {
            meta.remove(k, v);
        }

        public Object metaIfAbsent(String k, Object v) {
            Object old = meta.putIfAbsent(k, v);
            return old == null ? v : old;
        }

        void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            done.countDown();
            for (Subscriber s : subs) {
                s.close();
            }
            subs.clear();
        }
    }

    /** The text without leading or trailing slashes, in linear time for any input. */
    public static String trimSlashes(String p) {
        if (p == null) {
            return "";
        }
        int a = 0;
        int b = p.length();
        while (a < b && p.charAt(a) == '/') {
            a++;
        }
        while (b > a && p.charAt(b - 1) == '/') {
            b--;
        }
        return p.substring(a, b);
    }

    /** The path in canonical form, or null when it has characters or segments streams may not use. */
    public static String cleanPath(String p) {
        String s = trimSlashes(p);
        if (s.isEmpty() || s.length() > MAX_PATH_CHARS) {
            return null;
        }
        for (String seg : s.split("/", -1)) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
                return null;
            }
        }
        return s.matches("[A-Za-z0-9_.~/-]+") ? s : null;
    }

    /** Starts a stream at a free path, or throws with the reason it cannot. */
    public Stream publish(String path, Sdp.Description desc, String publisher, String source) {
        String name = cleanPath(path);
        if (name == null) {
            throw new IllegalArgumentException("stream paths use letters, numbers, dashes, dots, underscores and slashes");
        }
        Stream s;
        synchronized (streams) {
            if (streams.containsKey(name)) {
                throw new IllegalStateException("another stream is already being published at that path");
            }
            if (maxStreams > 0 && streams.size() >= maxStreams) {
                throw new IllegalStateException("the server has reached its stream limit");
            }
            s = new Stream(name, desc, publisher, source, onMetadata);
            streams.put(name, s);
        }
        Consumer<Stream> cb = onPublish;
        if (cb != null) {
            cb.accept(s);
        }
        return s;
    }

    public void unpublish(Stream s) {
        synchronized (streams) {
            streams.remove(s.name, s);
        }
        s.close();
        Consumer<Stream> cb = onUnpublish;
        if (cb != null) {
            cb.accept(s);
        }
    }

    public Stream get(String path) {
        String name = cleanPath(path);
        if (name == null) {
            return null;
        }
        synchronized (streams) {
            return streams.get(name);
        }
    }

    public List<Stream> list() {
        List<Stream> out;
        synchronized (streams) {
            out = new ArrayList<>(streams.values());
        }
        out.sort(Comparator.comparing(s -> s.name));
        return out;
    }

    public void closeAll() {
        for (Stream s : list()) {
            unpublish(s);
        }
    }
}
