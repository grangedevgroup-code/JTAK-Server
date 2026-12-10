package org.jtak.media;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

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
    static final Duration IDLE = Duration.ofMinutes(1);
    public static final String NO_VIDEO = "the stream has no H.264 video";

    private final Registry.Stream stream;
    private final int track;
    private Registry.Subscriber sub;
    private H264.Depacketizer dep;
    private final CountDownLatch ready = new CountDownLatch(1);
    private final Object lock = new Object();
    private byte[] init;
    private String codec = "";
    private byte[] spsUsed;
    private byte[] ppsUsed;
    private H264.SpsInfo info;
    private final Set<Viewer> viewers = ConcurrentHashMap.newKeySet();
    private long seq;
    private long base;
    private H264.AccessUnit pending;
    private boolean started;
    private final List<byte[]> gop = new ArrayList<>();
    private final Deque<Segment> segs = new ArrayDeque<>();
    private ByteArrayOutputStream cur = new ByteArrayOutputStream();
    private long curDur;
    private int nextSeg;
    private volatile Instant lastUsed = Instant.now();
    private volatile boolean stopped;

    record Segment(int n, byte[] data, double dur) {
    }

    /** A browser watching the endless MP4, with its queue of fragments. */
    public static final class Viewer {
        public final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(GOP_LIMIT + QUEUE_SLACK);
        volatile boolean waitKey;
        volatile boolean done;

        public boolean isDone() {
            return done;
        }
    }

    private Live(Registry.Stream stream, int track) {
        this.stream = stream;
        this.track = track;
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
        int track = h264Track(st.desc);
        if (track < 0) {
            throw new IllegalArgumentException(NO_VIDEO);
        }
        while (true) {
            Live fresh = new Live(st, track);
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
        Thread.ofVirtual().name("live-" + stream.name).start(this::run);
        return true;
    }

    private void run() {
        long nextCheck = System.currentTimeMillis() + CHECK_EVERY_MS;
        try {
            while (!sub.isDone()) {
                Packet p = sub.queue.poll(1, TimeUnit.SECONDS);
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
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            stop();
        }
    }

    private void stop() {
        stream.unsubscribe(sub);
        stopped = true;
        for (Viewer v : viewers) {
            v.done = true;
            v.queue.offer(new byte[0]);
        }
        viewers.clear();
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
                this.info = info;
                spsUsed = dep.sps;
                ppsUsed = dep.pps;
                ready.countDown();
            }
            if (!started) {
                if (!au.key()) {
                    return;
                }
                started = true;
            }
            if (pending != null) {
                long dur = (au.timestamp() - pending.timestamp()) & 0xffffffffL;
                if (dur == 0 || dur > 5L * TIMESCALE) {
                    dur = 3000;
                }
                emit(pending, (int) dur);
            }
            if (au.key() && dep.sps != null && dep.pps != null && !hasType(au.nalus(), H264.SPS)) {
                List<byte[]> withParams = new ArrayList<>(List.of(dep.sps, dep.pps));
                withParams.addAll(au.nalus());
                au = new H264.AccessUnit(au.timestamp(), withParams, true);
            }
            pending = au;
        }
    }

    private void emit(H264.AccessUnit au, int dur) {
        byte[] frag = Fmp4.fragment(seq++, base, List.of(new Fmp4.Sample(Fmp4.avcc(au.nalus()), dur, au.key())));
        base += dur;
        if (au.key()) {
            gop.clear();
            if (curDur >= HLS_TARGET && cur.size() > 0) {
                segs.addLast(new Segment(nextSeg++, cur.toByteArray(), (double) curDur / TIMESCALE));
                while (segs.size() > HLS_KEEP) {
                    segs.removeFirst();
                }
                cur = new ByteArrayOutputStream();
                curDur = 0;
            }
        }
        if (cur.size() > 0 || au.key()) {
            cur.writeBytes(frag);
            curDur += dur;
        }
        if (gop.size() < GOP_LIMIT) {
            gop.add(frag);
        }
        for (Viewer v : viewers) {
            if (v.waitKey) {
                if (!au.key()) {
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

    /** Waits for the first key frame, returning an error message or empty when the view is ready. */
    public String await(Duration timeout) throws InterruptedException {
        if (!ready.await(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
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

    /** The parameter sets and picture size the init segment was built from, or null before the first key frame. */
    public Object[] params() {
        synchronized (lock) {
            return init == null ? null : new Object[] {spsUsed, ppsUsed, info};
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
            if (gop.isEmpty()) {
                v.waitKey = true;
            } else {
                for (byte[] f : gop) {
                    v.queue.offer(f);
                }
            }
            viewers.add(v);
        }
        lastUsed = Instant.now();
        return v;
    }

    public void unwatch(Viewer v) {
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
        synchronized (lock) {
            for (Segment s : segs) {
                if (s.n() == n) {
                    return s.data();
                }
            }
            return null;
        }
    }
}
