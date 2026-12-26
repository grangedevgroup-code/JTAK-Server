package org.jtak.media;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jtak.util.Interruptible;
import org.jtak.util.MemoryBudget;
import org.jtak.util.Outbox;

/** Turns a stream's H.264 track into fragmented MP4 for browsers, as a live HLS playlist and as one endless MP4. */
public final class Live {
    // Room past one group of pictures so a slow viewer does not lose frames at once.
    private static final int QUEUE_SLACK = 256;
    private static final int SUBSCRIBER_QUEUE = 4096;
    private static final int CHECK_EVERY_MS = 5000;
    static final int TIMESCALE = 90000;
    static final long HLS_TARGET = 2L * TIMESCALE;
    static final int HLS_KEEP = 7;
    static final int GOP_LIMIT = 600;
    // The most video kept for one group of pictures, which a camera without further key frames would never end.
    static final int MAX_GROUP_BYTES = 32 << 20;
    static final Duration IDLE = Duration.ofMinutes(1);
    private static final Duration LONGEST_QUIET = Duration.ofSeconds(1);
    // A picture is in memory as collected, as a sample and as a fragment.
    private static final int PICTURE_COPIES = 3;
    public static final String NO_VIDEO = "the stream has no H.264 video";

    private final Registry.Stream stream;
    private final int track;
    private final MemoryBudget.Holding memory;
    private Registry.Subscriber sub;
    private H264.Depacketizer dep;
    private final CountDownLatch ready = new CountDownLatch(1);
    private final Object lock = new Object();
    private byte[] init;
    private String codec = "";
    private Picture picture;
    private final Set<Viewer> viewers = ConcurrentHashMap.newKeySet();
    private long seq;
    private long base;
    private H264.AccessUnit pending;
    // What large pictures need until they are fragments.
    private long inMakingBytes;
    private final List<Outbox.Sized<byte[]>> gop = new ArrayList<>();
    private long gopBytes;
    private boolean isGroupFull;
    private final Deque<Segment> segs = new ArrayDeque<>();
    private long segmentBytes;
    // The fragments of the next segment, which are those of the group of pictures and maybe earlier ones.
    private List<Outbox.Sized<byte[]>> cur = new ArrayList<>();
    private long curBytes;
    private long curDur;
    private int nextSeg;
    volatile Instant lastUsed = Instant.now();
    volatile boolean stopped;

    record Segment(int n, List<Outbox.Sized<byte[]>> fragments, long bytes, double dur) {
        byte[] data() {
            ByteBuffer joined = ByteBuffer.allocate((int) bytes);
            fragments.forEach(fragment -> joined.put(fragment.value));
            return joined.array();
        }
    }

    /** A browser watching the endless MP4, with its queue of fragments. */
    public static final class Viewer {
        public final Outbox<Outbox.Sized<byte[]>> queue = new Outbox<>(GOP_LIMIT + QUEUE_SLACK);
        volatile boolean waitKey;
        volatile boolean done;

        public boolean isDone() {
            return done;
        }
    }

    private Live(Registry.Stream stream, int track, MemoryBudget budget) {
        this.stream = stream;
        this.track = track;
        this.memory = budget.holding(() -> { });
    }

    static int h264Track(Sdp.Description d) {
        for (int i = 0; i < d.tracks.size(); i++) {
            Sdp.Track t = d.tracks.get(i);
            if (t.media.equals("video") && t.codec.equals("H264")) {
                return i;
            }
        }
        return -1;
    }

    /** The shared live view of a stream, started on first use, or throws when the stream has no H.264 video. */
    public static Live of(Registry.Stream st) {
        return of(st, MemoryBudget.LIVE_VIDEO);
    }

    static Live of(Registry.Stream st, MemoryBudget budget) {
        int track = h264Track(st.desc);
        if (track < 0) {
            throw new IllegalArgumentException(NO_VIDEO);
        }
        while (true) {
            Live fresh = new Live(st, track, budget);
            Object cur = st.metaIfAbsent("live", fresh);
            if (cur != fresh) {
                Live l = (Live) cur;
                if (!l.stopped) {
                    l.lastUsed = Instant.now();
                    return l;
                }
                st.removeMeta("live", l);
                continue;
            }
            if (!fresh.start()) {
                throw new IllegalArgumentException(Registry.NO_STREAM);
            }
            return fresh;
        }
    }

    private boolean start() {
        sub = stream.subscribe(SUBSCRIBER_QUEUE);
        if (sub == null) {
            stopped = true;
            return false;
        }
        dep = new H264.Depacketizer(this::onAu);
        byte[][] ps = stream.desc.tracks.get(track).h264Params();
        dep.sps = ps[0];
        dep.pps = ps[1];
        Thread.ofVirtual().name("live-" + stream.name).start(Interruptible.loop(this::run));
        return true;
    }

    private void run() throws InterruptedException {
        long nextCheck = System.currentTimeMillis() + CHECK_EVERY_MS;
        try {
            while (!sub.isDone()) {
                Packet p = sub.next(LONGEST_QUIET);
                if (System.currentTimeMillis() > nextCheck) {
                    nextCheck = System.currentTimeMillis() + CHECK_EVERY_MS;
                    if (viewers.isEmpty() && lastUsed.plus(IDLE).isBefore(Instant.now())) {
                        return;
                    }
                }
                if (p == null || p.rtcp() || p.track() != track) {
                    continue;
                }
                Rtp.Parsed r = Rtp.parse(p.data());
                if (r != null) {
                    dep.push(r.header(), r.payload());
                    askForPicture();
                }
            }
        } finally {
            stop();
        }
    }

    // Lets go of the camera, which ends this view.
    void leave() {
        stream.unsubscribe(sub);
    }

    private void stop() {
        leave();
        stopped = true;
        for (Viewer v : viewers) {
            v.done = true;
            // Wakes up whoever waits for the next picture.
            v.queue.offer(new Outbox.Sized<>(new byte[0], 0));
        }
        viewers.clear();
        synchronized (lock) {
            segs.clear();
            segmentBytes = 0;
            dropSegmentInMaking();
            gop.clear();
            gopBytes = 0;
        }
        memory.close();
        ready.countDown();
        stream.removeMeta("live", this);
    }

    static boolean hasType(List<byte[]> nalus, int type) {
        for (byte[] n : nalus) {
            if ((n[0] & 0x1f) == type) {
                return true;
            }
        }
        return false;
    }

    private void onAu(H264.AccessUnit au) {
        synchronized (lock) {
            if (init == null) {
                if (!au.key() || dep.sps == null || dep.pps == null) {
                    return;
                }
                H264.SpsInfo info;
                try {
                    info = H264.parseSps(dep.sps);
                } catch (IllegalArgumentException e) {
                    return;
                }
                init = Fmp4.init(dep.sps, dep.pps, info, TIMESCALE);
                codec = info.codec();
                picture = new Picture(dep.sps, dep.pps, info);
                ready.countDown();
            }
            if (pending != null) {
                long dur = (au.timestamp() - pending.timestamp()) & 0xffffffffL;
                if (dur == 0 || dur > 5L * TIMESCALE) {
                    dur = 3000;
                }
                emit(pending, (int) dur);
            }
            if (au.key() && !hasType(au.nalus(), H264.SPS)) {
                List<byte[]> withParams = new ArrayList<>(List.of(dep.sps, dep.pps));
                withParams.addAll(au.nalus());
                au = new H264.AccessUnit(au.timestamp(), withParams, true);
            }
            pending = au;
        }
    }

    // Asks for memory in steps, and leaves out a picture that there is no memory for.
    private void askForPicture() {
        synchronized (lock) {
            long bytes = dep.waitingBytes() + (pending == null ? 0 : pending.nalus().stream().mapToLong(unit -> unit.length).sum());
            long wanted = bytes / MemoryBudget.SMALL_BYTES * MemoryBudget.SMALL_BYTES * PICTURE_COPIES;
            if (wanted == inMakingBytes) {
                return;
            }
            inMakingBytes = wanted;
            if (!hasRoomFor(0)) {
                dep.clear();
                pending = null;
                inMakingBytes = 0;
                viewers.forEach(viewer -> viewer.waitKey = true);
            }
        }
    }

    // Lets go of the oldest video until this many bytes fit as well, and returns whether they do.
    private boolean hasRoomFor(long more) {
        while (!memory.resizeWithinHalf(keptBytes() + more)) {
            if (!segs.isEmpty()) {
                dropOldestSegment();
            } else if (!cur.isEmpty() || !gop.isEmpty()) {
                dropSegmentInMaking();
                gop.clear();
                gopBytes = 0;
                isGroupFull = true;
            } else {
                return false;
            }
        }
        return true;
    }

    private long keptBytes() {
        return segmentBytes + Math.max(curBytes, gopBytes) + inMakingBytes;
    }

    private void dropOldestSegment() {
        segmentBytes -= segs.removeFirst().bytes();
    }

    // The next segment starts at the next key frame.
    private void dropSegmentInMaking() {
        cur = new ArrayList<>();
        curBytes = 0;
        curDur = 0;
    }

    private void emit(H264.AccessUnit au, int dur) {
        byte[] data = Fmp4.fragment(seq++, base, List.of(new Fmp4.Sample(Fmp4.avcc(au.nalus()), dur, au.key())));
        Outbox.Sized<byte[]> frag = new Outbox.Sized<>(data, data.length);
        base += dur;
        if (au.key()) {
            startGroup();
        }
        boolean hasRoom = hasRoomFor(data.length);
        if (!hasRoom || curBytes + data.length > MAX_GROUP_BYTES) {
            dropSegmentInMaking();
        } else if (!cur.isEmpty() || au.key()) {
            cur.add(frag);
            curBytes += data.length;
            curDur += dur;
        }
        // Once a frame was left out, later ones would play with a gap, so none is kept until the next key frame.
        isGroupFull |= !hasRoom || gop.size() == GOP_LIMIT || gopBytes + data.length > MAX_GROUP_BYTES;
        if (!isGroupFull) {
            gop.add(frag);
            gopBytes += data.length;
        }
        send(frag, au.key());
    }

    private void startGroup() {
        gop.clear();
        gopBytes = 0;
        isGroupFull = false;
        if (curDur >= HLS_TARGET) {
            segs.addLast(new Segment(nextSeg++, cur, curBytes, (double) curDur / TIMESCALE));
            segmentBytes += curBytes;
            while (segs.size() > HLS_KEEP) {
                dropOldestSegment();
            }
            dropSegmentInMaking();
        }
    }

    private void send(Outbox.Sized<byte[]> frag, boolean isKey) {
        for (Viewer v : viewers) {
            if (v.waitKey) {
                if (!isKey) {
                    continue;
                }
                v.waitKey = false;
            }
            if (!v.queue.offer(frag)) {
                v.done = true;
                viewers.remove(v);
            }
        }
    }

    /** The bytes kept for new viewers and for the playlist. */
    long heldBytes() {
        synchronized (lock) {
            return keptBytes();
        }
    }

    /** Waits for the first key frame, returning an error message or empty when the view is ready. */
    public String await(Duration timeout) {
        if (!Interruptible.succeeded(() -> ready.await(timeout.toMillis(), TimeUnit.MILLISECONDS))) {
            return "no video arrived from the stream yet";
        }
        synchronized (lock) {
            return init == null ? "the stream ended" : "";
        }
    }

    public String codec() {
        synchronized (lock) {
            return codec;
        }
    }

    /** The parameter sets and picture size that every frame uses. */
    public record Picture(byte[] sps, byte[] pps, H264.SpsInfo info) {
    }

    /** What the init segment was built from, or null before the first key frame. */
    public Picture picture() {
        synchronized (lock) {
            return picture;
        }
    }

    public byte[] init() {
        synchronized (lock) {
            return init;
        }
    }

    /** Starts a viewer at the latest key frame so the picture shows at once. */
    public Viewer watch() {
        Viewer v = new Viewer();
        synchronized (lock) {
            if (stopped) {
                v.done = true;
                return v;
            }
            if (!gop.stream().allMatch(v.queue::offer)) {
                v.queue.close();
                v = new Viewer();
            }
            v.waitKey = v.queue.size() == 0;
            viewers.add(v);
        }
        lastUsed = Instant.now();
        return v;
    }

    /** How many browsers and recordings use this view. */
    public int viewers() {
        return viewers.size();
    }

    /** Whether this view has ended, after which it gives viewers nothing. */
    public boolean isStopped() {
        return stopped;
    }

    /** Ends a viewer and lets go of what waits for it. */
    public void unwatch(Viewer v) {
        stopSending(v);
        v.queue.close();
    }

    /** Gives a viewer nothing more, while it may still take what waits for it. */
    public void stopSending(Viewer v) {
        viewers.remove(v);
        v.done = true;
        lastUsed = Instant.now();
    }

    /** The HLS media playlist, or null before the first segment is complete. */
    public String playlist() {
        lastUsed = Instant.now();
        synchronized (lock) {
            if (segs.isEmpty()) {
                return null;
            }
            double target = 1;
            for (Segment s : segs) {
                target = Math.max(target, Math.ceil(s.dur()));
            }
            StringBuilder b = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:").append((int) target)
                    .append("\n#EXT-X-MEDIA-SEQUENCE:").append(segs.getFirst().n())
                    .append("\n#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-MAP:URI=\"init.mp4\"\n");
            for (Segment s : segs) {
                b.append(String.format(Locale.ROOT, "#EXTINF:%.3f,\nseg%d.m4s\n", s.dur(), s.n()));
            }
            return b.toString();
        }
    }

    public byte[] segment(int n) {
        lastUsed = Instant.now();
        Segment wanted;
        synchronized (lock) {
            wanted = segs.stream().filter(segment -> segment.n() == n).findFirst().orElse(null);
        }
        return wanted == null ? null : wanted.data();
    }
}
