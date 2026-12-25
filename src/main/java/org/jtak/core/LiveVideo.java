package org.jtak.core;

import org.jtak.Config;
import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.media.Registry;
import org.jtak.media.RtspServer;
import org.jtak.media.Sdp;
import org.jtak.store.Collection;
import org.jtak.util.Json;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** The built-in live video server, its sign-in rules and the video feeds it lists for TAK clients. */
public final class LiveVideo {
    // ATAK players give up on a stream after this long without data.
    private static final int PLAYER_NETWORK_TIMEOUT_MS = 5000;
    private static final java.time.Duration STREAM_START_WAIT = java.time.Duration.ofSeconds(20);
    private static final int DEFAULT_RECORD_MINUTES = 30;
    // Ports the video server uses when its settings leave them out.
    public static final int DEFAULT_RTSP_PORT = 8554;
    public static final int DEFAULT_RTP_PORT = 8000;
    public static final int DEFAULT_RTMP_PORT = 1935;

    private static final Logger LOG = Logger.getLogger(LiveVideo.class.getName());

    public final Registry registry = new Registry();
    private final Supplier<Config> config;
    private final org.jtak.net.ConnectionGuard guard;
    private final Directory directory;
    private static final java.time.Duration RECORDING_FINISH_TIME = java.time.Duration.ofSeconds(10);
    private final Collection videos;
    private final Supplier<String> publicHost;
    private final java.nio.file.Path recordingsDir;
    private final Map<String, java.util.concurrent.atomic.AtomicBoolean> recorders =
            new java.util.concurrent.ConcurrentHashMap<>();
    // The groups of everyone who signed in to publish, by user name.
    private final Map<String, List<String>> publisherGroups = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<Thread> recording = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private RtspServer rtsp;
    private org.jtak.media.RtmpServer rtmp;
    private volatile int rtspPort;
    private volatile int rtmpPort;

    public LiveVideo(Supplier<Config> config, Directory directory, Collection videos, Supplier<String> publicHost,
            java.nio.file.Path recordingsDir, org.jtak.net.ConnectionGuard guard) {
        this.recordingsDir = recordingsDir;
        this.guard = guard;
        this.config = config;
        this.publicHost = publicHost;
        this.directory = directory;
        this.videos = videos;
        registry.onPublish = this::published;
        registry.onUnpublish = this::unpublished;
        deleteUnfinishedRecordings();
    }

    private Map<String, Object> cfg() {
        return config.get().video;
    }

    public boolean enabled() {
        return Json.bool(cfg(), "enabled", true);
    }

    public boolean running() {
        return rtsp != null;
    }

    /** Opens the RTSP and RTP ports when the video server is on. */
    public synchronized void start() {
        if (!enabled() || rtsp != null) {
            return;
        }
        Config c = config.get();
        registry.maxStreams = (int) Json.num(cfg(), "maxStreams", 100);
        RtspServer s = new RtspServer(registry);
        s.auth = this::check;
        s.maxConns = c.maxClients;
        s.guard = guard;
        int port = (int) Json.num(cfg(), "rtspPort", DEFAULT_RTSP_PORT);
        int rtp = (int) Json.num(cfg(), "rtpPort", DEFAULT_RTP_PORT);
        if (port <= 0) {
            return;
        }
        try {
            rtspPort = s.listen(c.bind, port);
        } catch (IOException e) {
            LOG.warning("the video server could not open RTSP port " + port + ": " + e.getMessage());
            s.close();
            return;
        }
        if (rtp > 0) {
            try {
                s.listenUdp(c.bind, rtp);
            } catch (IOException e) {
                LOG.warning("video over UDP is unavailable on port " + rtp + ", TCP still works: " + e.getMessage());
            }
        }
        rtsp = s;
        int rtmpWanted = (int) Json.num(cfg(), "rtmpPort", DEFAULT_RTMP_PORT);
        if (rtmpWanted > 0) {
            org.jtak.media.RtmpServer r = new org.jtak.media.RtmpServer(registry);
            r.auth = this::check;
            r.guard = guard;
            try {
                rtmpPort = r.listen(c.bind, rtmpWanted);
                rtmp = r;
            } catch (IOException e) {
                LOG.warning("RTMP ingest could not open port " + rtmpWanted + ": " + e.getMessage());
            }
        }
        LOG.info("video server listening rtsp=" + rtspPort + " rtp=" + rtp + " rtmp=" + rtmpPort);
    }

    public int rtspPort() {
        return rtspPort;
    }

    public int rtmpPort() {
        return rtmpPort;
    }

    /** Signs in an RTSP client, letting anonymous readers or publishers in only when the settings allow it. */
    String check(String user, String pass, boolean publish, String path, String remote)
            throws RtspServer.Unauthorized, RtspServer.Forbidden {
        if (user == null || user.isEmpty()) {
            if (publish ? Json.bool(cfg(), "anonymousPublish", false) : Json.bool(cfg(), "anonymousRead", false)) {
                return "";
            }
            throw new RtspServer.Unauthorized();
        }
        Identity id = directory.authenticate(user, pass);
        if (id == null) {
            throw new RtspServer.Forbidden();
        }
        if (publish) {
            publisherGroups.put(id.name(), id.storageGroups(config.get().anonymousGroup));
            return id.name();
        }
        Registry.Stream st = registry.get(path);
        if (st != null && !visible(id, st)) {
            throw new RtspServer.Forbidden();
        }
        return id.name();
    }

    @SuppressWarnings("unchecked")
    public static List<String> groups(Registry.Stream st) {
        Object g = st.meta("groups");
        return g instanceof List<?> l ? (List<String>) l : List.of();
    }

    /** True when the person may watch the stream, which nobody but administrators may before its groups are known. */
    public static boolean visible(Identity id, Registry.Stream st) {
        if (st.meta("groups") == null) {
            return id != null && id.admin();
        }
        List<String> g = groups(st);
        if (id == null) {
            return g.isEmpty();
        }
        if (id.admin() || g.isEmpty()) {
            return true;
        }
        for (String x : g) {
            if (id.inGroups().contains(x) || id.outGroups().contains(x)) {
                return true;
            }
        }
        return false;
    }

    static String feedUid(String name) {
        return "jtak-live-" + name.replace("_", "__").replace("/", "_s");
    }

    private void published(Registry.Stream st) {
        List<String> groups = publisherGroups.getOrDefault(st.publisher, List.of());
        st.setMeta("groups", groups);
        String host = publicHost.get();
        String url = "rtsp://" + org.jtak.util.Hosts.forUrl(host) + ":" + rtspPort + "/" + st.name;
        String uid = feedUid(st.name);
        videos.put(uid, Json.map("uuid", uid, "alias", st.name, "active", true, "owner", st.publisher, "groups", groups,
                "live", true, "feeds", List.of(Json.map("uuid", uid + "-feed", "alias", st.name, "url", url,
                        "rtspReliable", 1, "networkTimeout", PLAYER_NETWORK_TIMEOUT_MS, "bufferTime", -1, "active", true)),
                "updated", Instant.now().toString()));
        LOG.info("live video stream available path=" + st.name + " by " + st.publisher + " from " + st.source);
        if (shouldRecord(st.name)) {
            startRecording(st);
        }
    }

    private void unpublished(Registry.Stream st) {
        videos.delete(feedUid(st.name));
    }

    /** What the dashboard lists about each stream this identity may see. */
    public List<Map<String, Object>> streams(Identity id, String host) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Registry.Stream st : registry.list()) {
            if (!visible(id, st)) {
                continue;
            }
            List<String> codecs = new ArrayList<>();
            boolean browser = false;
            for (Sdp.Track t : st.desc.tracks) {
                codecs.add(t.codec.isEmpty() ? t.media : t.codec);
                browser |= t.media.equals("video") && t.codec.equals("H264");
            }
            Instant last = st.lastPacket();
            out.add(Json.map("path", st.name, "publisher", st.publisher, "source", st.source, "started", st.started.toString(),
                    "readers", st.readers(), "bytes", st.bytesIn.get(), "packets", st.packetsIn.get(), "codecs", codecs,
                    "browser", browser, "groups", groups(st), "lastData", last == null ? "" : last.toString(),
                    "rtsp", "rtsp://" + host + ":" + rtspPort + "/" + st.name, "recording", isRecording(st.name)));
        }
        return out;
    }

    boolean shouldRecord(String name) {
        if (Json.bool(cfg(), "record", false)) {
            return true;
        }
        for (String p : Json.strings(cfg(), "recordPaths")) {
            String q = org.jtak.util.Trim.ends(p, "/ ");
            if (!q.isEmpty() && (name.equals(q) || name.startsWith(q + "/"))) {
                return true;
            }
        }
        return false;
    }

    public boolean isRecording(String name) {
        return recorders.containsKey(name);
    }

    /** Starts recording a live stream to MP4 files, returning false when it is already recording. */
    public boolean startRecording(Registry.Stream st) {
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        if (recorders.putIfAbsent(st.name, stop) != null) {
            return false;
        }
        Thread t = Thread.ofVirtual().name("record-" + st.name).unstarted(() -> {
            try {
                record(st, stop);
            } finally {
                recorders.remove(st.name, stop);
                recording.remove(Thread.currentThread());
            }
        });
        recording.add(t);
        t.start();
        return true;
    }

    public boolean stopRecording(String name) {
        java.util.concurrent.atomic.AtomicBoolean stop = name == null ? null : recorders.get(name);
        if (stop != null) {
            stop.set(true);
        }
        return stop != null;
    }

    private void record(Registry.Stream st, java.util.concurrent.atomic.AtomicBoolean stop) {
        org.jtak.media.Live live;
        try {
            live = org.jtak.media.Live.of(st);
            String wait = live.await(STREAM_START_WAIT);
            if (!wait.isEmpty()) {
                LOG.warning("stream " + st.name + " cannot be recorded: " + wait);
                return;
            }
        } catch (IllegalArgumentException e) {
            LOG.warning("stream " + st.name + " cannot be recorded: " + e.getMessage());
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        LOG.info("recording started path=" + st.name);
        try {
            while (!recordSegment(st, live, stop)) {
                LOG.fine("starting the next recording file for " + st.name);
            }
        } finally {
            LOG.info("recording stopped path=" + st.name);
        }
    }

    /** Records one file and returns true when recording should end rather than roll over to a new file. */
    private boolean recordSegment(
            Registry.Stream st,
            org.jtak.media.Live live,
            java.util.concurrent.atomic.AtomicBoolean stop) {
        Object[] params = live.params();
        if (params == null) {
            return true;
        }
        org.jtak.media.H264.SpsInfo info = (org.jtak.media.H264.SpsInfo) params[2];
        Instant start = Instant.now();
        long minutes = Math.max(1, Json.num(cfg(), "recordMinutes", DEFAULT_RECORD_MINUTES));
        Instant end = start.plus(java.time.Duration.ofMinutes(minutes));
        String stamp =
                java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
                        .withZone(java.time.ZoneOffset.UTC)
                        .format(start);
        java.nio.file.Path file = recordingsDir.resolve(st.name).resolve(stamp + ".mp4").normalize();
        if (!file.startsWith(recordingsDir.normalize())) {
            LOG.warning("refused to record " + st.name + " outside the recordings folder");
            return true;
        }
        org.jtak.media.Mp4Writer w;
        try {
            w = new org.jtak.media.Mp4Writer(file, (byte[]) params[0], (byte[]) params[1], info);
        } catch (IOException e) {
            LOG.warning("recording " + st.name + " failed: " + e.getMessage());
            return true;
        }
        org.jtak.media.Live.Viewer v = live.watch();
        boolean ended = false;
        try {
            while (true) {
                if (stop.get() || st.isClosed()) {
                    ended = true;
                    break;
                }
                if (v.isDone() || Instant.now().isAfter(end)) {
                    break;
                }
                byte[] frag = v.queue.poll(1, java.util.concurrent.TimeUnit.SECONDS);
                if (frag != null && frag.length > 0) {
                    try {
                        w.writeFragment(frag);
                    } catch (IOException e) {
                        LOG.severe("recording " + st.name + " stopped because it could not be written; free some disk space and start it again: "
                                + e.getMessage());
                        ended = true;
                        break;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ended = true;
        } finally {
            live.unwatch(v);
        }
        double dur = w.duration();
        try {
            w.close();
        } catch (org.jtak.media.Mp4Writer.NothingRecordedException e) {
            return ended;
        } catch (IOException e) {
            LOG.severe("a recording of " + st.name + " could not be saved: " + e.getMessage());
            return ended;
        }
        try {
            Map<String, Object> meta =
                    Json.map(
                            "path",
                            st.name,
                            "file",
                            file.getFileName().toString(),
                            "start",
                            start.toString(),
                            "end",
                            Instant.now().toString(),
                            "duration",
                            org.jtak.util.Numbers.round(dur, 3),
                            "size",
                            java.nio.file.Files.size(file),
                            "publisher",
                            st.publisher,
                            "groups",
                            groups(st),
                            "width",
                            info.width(),
                            "height",
                            info.height());
            java.nio.file.Files.writeString(file.resolveSibling(file.getFileName() + ".json"), Json.write(meta));
        } catch (IOException e) {
            LOG.warning("could not save recording details for " + st.name + ": " + e.getMessage());
        }
        return ended;
    }

    // True for a details file whose video is still there.
    private static boolean describesRecording(java.nio.file.Path details) {
        String name = details.getFileName().toString();
        return name.endsWith(".mp4.json") && java.nio.file.Files.isRegularFile(details.resolveSibling(name.substring(0, name.length() - ".json".length())));
    }

    /** Every saved recording, newest first. */
    public List<Map<String, Object>> recordings() {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!java.nio.file.Files.isDirectory(recordingsDir)) {
            return out;
        }
        try (var walk = java.nio.file.Files.walk(recordingsDir)) {
            for (java.nio.file.Path p : walk.filter(LiveVideo::describesRecording).toList()) {
                try {
                    out.add(Json.parseObject(java.nio.file.Files.readString(p)));
                } catch (IOException | RuntimeException e) {
                    LOG.fine("skipped bad recording details " + p);
                }
            }
        } catch (IOException | java.io.UncheckedIOException e) {
            LOG.log(Level.WARNING, "could not list the recordings in " + recordingsDir, e);
        }
        out.sort((a, b) -> Json.str(b, "start", "").compareTo(Json.str(a, "start", "")));
        return out;
    }

    public static boolean recordingVisible(Identity id, Map<String, Object> m) {
        List<String> g = Json.strings(m, "groups");
        if (id == null) {
            return false;
        }
        if (id.admin() || g.isEmpty()) {
            return true;
        }
        for (String x : g) {
            if (id.inGroups().contains(x) || id.outGroups().contains(x)) {
                return true;
            }
        }
        return false;
    }

    /** The saved details and file of a recording addressed as path/file.mp4, or null. */
    public Object[] findRecording(String rest) {
        String r = Registry.trimSlashes(rest);
        int i = r.lastIndexOf('/');
        if (i < 0) {
            return null;
        }
        String path = Registry.cleanPath(r.substring(0, i));
        String file = r.substring(i + 1);
        if (path == null || !file.matches("[0-9]{8}-[0-9]{6}(-[0-9]{3})?\\.mp4")) {
            return null;
        }
        java.nio.file.Path full = recordingsDir.resolve(path).resolve(file).normalize();
        if (!full.startsWith(recordingsDir.normalize())) {
            return null;
        }
        try {
            Map<String, Object> meta = Json.parseObject(java.nio.file.Files.readString(full.resolveSibling(file + ".json")));
            return java.nio.file.Files.isRegularFile(full) ? new Object[] {meta, full} : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    public boolean deleteRecording(java.nio.file.Path full) {
        try {
            boolean a = java.nio.file.Files.deleteIfExists(full);
            java.nio.file.Files.deleteIfExists(full.resolveSibling(full.getFileName() + ".json"));
            return a;
        } catch (IOException e) {
            // Returns false so the caller can tell the recording was not deleted.
            return false;
        }
    }

    /** Deletes recordings older than the configured number of days and returns how many went. */
    public int pruneRecordings() {
        long days = Math.min(Json.num(cfg(), "recordDays", 7), Config.MAX_SETTING_DAYS);
        if (days <= 0) {
            return 0;
        }
        Instant cut = Instant.now().minus(java.time.Duration.ofDays(days));
        int n = 0;
        for (Map<String, Object> m : recordings()) {
            try {
                if (Instant.parse(Json.str(m, "end", "")).isBefore(cut)) {
                    Object[] f = findRecording(Json.str(m, "path", "") + "/" + Json.str(m, "file", ""));
                    if (f != null && deleteRecording((java.nio.file.Path) f[1])) {
                        n++;
                    }
                }
            } catch (java.time.format.DateTimeParseException e) {
                LOG.finest("recording without an end time");
            }
        }
        return n;
    }

    /** Ends a stream and drops its publisher's connection, returning false when there is none. */
    public boolean stop(String path) {
        Registry.Stream st = registry.get(path);
        if (st == null) {
            return false;
        }
        if (st.meta("kick") instanceof Runnable kick) {
            kick.run();
        }
        registry.unpublish(st);
        return true;
    }

    public synchronized void close() {
        if (rtmp != null) {
            rtmp.close();
            rtmp = null;
        }
        if (rtsp != null) {
            try {
                rtsp.close();
            } catch (RuntimeException e) {
                LOG.log(Level.FINE, "video server close failed", e);
            }
            rtsp = null;
        }
        registry.closeAll();
        finishRecordings();
    }

    // Waits for the recorders to write the end of their files.
    private void finishRecordings() {
        Instant deadline = Instant.now().plus(RECORDING_FINISH_TIME);
        try {
            for (Thread t : recording) {
                java.time.Duration left = java.time.Duration.between(Instant.now(), deadline);
                if (left.isNegative() || !t.join(left)) {
                    LOG.warning("a recording did not finish in time; its last file may be missing");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // Removes the working files of recordings that a crash or power cut ended.
    private void deleteUnfinishedRecordings() {
        if (!java.nio.file.Files.isDirectory(recordingsDir)) {
            return;
        }
        try (java.util.stream.Stream<java.nio.file.Path> all = java.nio.file.Files.walk(recordingsDir)) {
            for (java.nio.file.Path p : all.filter(org.jtak.media.Mp4Writer::isWorkingFile).toList()) {
                java.nio.file.Files.deleteIfExists(p);
            }
        } catch (IOException | java.io.UncheckedIOException e) {
            LOG.log(Level.WARNING, "could not delete unfinished recordings in " + recordingsDir, e);
        }
    }
}
