package org.jtak.core;

import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.jtak.Config;
import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.auth.SignIn;
import org.jtak.auth.VideoPass;
import org.jtak.media.Registry;
import org.jtak.media.RtspServer;
import org.jtak.media.Sdp;
import org.jtak.store.Collection;
import org.jtak.util.Closing;
import org.jtak.util.Failures;
import org.jtak.util.Folders;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.jtak.util.Outbox;

import java.io.IOException;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** The built-in live video server, its sign-in rules and the video feeds it lists for TAK clients. */
public final class LiveVideo {
    // ATAK players give up on a stream after this long without data.
    private static final int PLAYER_NETWORK_TIMEOUT_MS = 5000;
    private static final java.time.Duration LONGEST_QUIET = java.time.Duration.ofSeconds(1);
    private static final java.time.Duration STREAM_START_WAIT = java.time.Duration.ofSeconds(20);
    private static final int DEFAULT_RECORD_MINUTES = 30;
    private static final int MAX_RECORD_MINUTES = 24 * 60;
    // Ports the video server uses when its settings leave them out.
    public static final int DEFAULT_RTSP_PORT = 8554;
    public static final int DEFAULT_RTP_PORT = 8000;
    public static final int DEFAULT_RTMP_PORT = 1935;

    private static final Logger LOG = Logger.getLogger(LiveVideo.class.getName());

    public final Registry registry = new Registry();
    private final Supplier<Config> config;
    private final org.jtak.net.ConnectionGuard guard;
    private final Directory directory;
    private final VideoPass passes;
    // How long a pass works for the person who asked for the address, and for the people an address is shared with.
    private static final java.time.Duration OWN_PASS_LIFE = java.time.Duration.ofDays(7);
    private static final java.time.Duration SHARED_PASS_LIFE = java.time.Duration.ofDays(1);
    private static final java.time.Duration RECORDING_FINISH_TIME = java.time.Duration.ofSeconds(10);
    // Long enough for most files, so the page that stopped a recording can list it.
    private static final java.time.Duration RECORDING_SAVE_WAIT = java.time.Duration.ofSeconds(5);
    private final Collection videos;
    private final Supplier<String> publicHost;
    private final java.nio.file.Path recordingsDir;
    private final Map<String, Recorder> recorders = new java.util.concurrent.ConcurrentHashMap<>();
    // The groups of everyone who signed in to publish, by user name.
    private final Map<String, List<String>> publisherGroups = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<Thread> recording = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile RtspServer rtsp;
    private volatile org.jtak.media.RtmpServer rtmp;
    // Tests set this ahead to see what happens when time has passed.
    InstantSource clock = InstantSource.system();
    WriterFactory writers = org.jtak.media.Mp4Writer::new;

    /** Opens the file of a new recording. */
    interface WriterFactory {
        org.jtak.media.Mp4Writer open(java.nio.file.Path file, org.jtak.media.Live.Picture picture, Map<String, Object> details) throws IOException;
    }
    // Tests shorten these waits for recordings that are still being saved.
    java.time.Duration saveWait = RECORDING_SAVE_WAIT;
    java.time.Duration finishTime = RECORDING_FINISH_TIME;
    private volatile int rtspPort;
    private volatile int rtmpPort;

    /** What ends the recording of a stream, and what tells that its last file is saved. */
    private record Recorder(AtomicBoolean stop, CountDownLatch saved) {
    }

    public LiveVideo(Supplier<Config> config, Directory directory, VideoPass passes, Collection videos,
            Supplier<String> publicHost, java.nio.file.Path recordingsDir, org.jtak.net.ConnectionGuard guard) {
        this.passes = passes;
        this.recordingsDir = recordingsDir;
        this.guard = guard;
        this.config = config;
        this.publicHost = publicHost;
        this.directory = directory;
        this.videos = videos;
        registry.onPublish = this::published;
        registry.onUnpublish = this::unpublished;
        saveUnfinishedRecordings();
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
            LOG.warning("the video server could not open RTSP port " + port + ": " + Failures.reason(e));
            s.close();
            return;
        }
        if (rtp > 0) {
            try {
                s.listenUdp(c.bind, rtp);
            } catch (IOException e) {
                LOG.warning("video over UDP is unavailable on port " + rtp + ", TCP still works: " + Failures.reason(e));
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
                LOG.warning("RTMP ingest could not open port " + rtmpWanted + ": " + Failures.reason(e));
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
    SignIn check(String user, String pass, boolean publish, String path, String remote)
            throws RtspServer.Unauthorized, RtspServer.Forbidden {
        if (user == null || user.isEmpty()) {
            if (publish ? Json.bool(cfg(), "anonymousPublish", false) : Json.bool(cfg(), "anonymousRead", false)) {
                return SignIn.NOBODY;
            }
            throw new RtspServer.Unauthorized();
        }
        boolean withPass = !publish && user.equals(VideoPass.LOGIN) && directory.user(user) == null;
        BooleanSupplier unchanged = withPass ? () -> passHolder(pass, path) != null : directory.unchanged(user);
        Identity id = withPass ? passHolder(pass, path) : directory.authenticate(user, pass);
        if (id == null) {
            throw new RtspServer.Forbidden();
        }
        if (publish) {
            publisherGroups.put(id.name(), id.storageGroups(config.get().anonymousGroup));
            return new SignIn(id.name(), unchanged);
        }
        Registry.Stream st = registry.get(path);
        if (st != null && !visible(id, st)) {
            throw new RtspServer.Forbidden();
        }
        return new SignIn(id.name(), unchanged);
    }

    private Identity passHolder(String pass, String path) {
        VideoPass.Holder h = passes.check(pass, String.valueOf(Registry.cleanPath(path)));
        if (h == null || directory.isRevoked(h.certSerial())) {
            return null;
        }
        return current(h.user().isEmpty() ? directory.certificateUser(h.certSerial()) : h.user());
    }

    /** What a person may do now that video sign-ins allow, or null when the account is gone or disabled. */
    private Identity current(String user) {
        return directory.refreshed(new Identity(user, false, java.util.Set.of(), java.util.Set.of(), "password"));
    }

    private String ownAddress() {
        return "rtsp://" + org.jtak.util.Hosts.forUrl(publicHost.get()) + ":" + rtspPort + "/";
    }

    /** A video connection whose addresses on this server let this person watch without being asked for a sign-in. */
    public Map<String, Object> watchable(Map<String, Object> video, Identity id, String certSerial) {
        return withPasses(video, id, certSerial, OWN_PASS_LIFE, path -> true);
    }

    /** A video connection as this person shares it, whose addresses let the people who get it watch for a day when their groups receive that stream. */
    public Map<String, Object> shared(Map<String, Object> video, Identity id, String certSerial) {
        List<String> readers = Json.strings(video, "groups");
        return withPasses(video, id, certSerial, SHARED_PASS_LIFE, path -> isOpenTo(readers, path));
    }

    // Somebody could otherwise list another group's stream under a harmless name and have an administrator share it.
    private boolean isOpenTo(List<String> readers, String path) {
        Registry.Stream st = registry.get(path);
        if (st == null || st.meta("groups") == null) {
            return false;
        }
        List<String> groups = groups(st);
        return groups.isEmpty() || (!readers.isEmpty() && groups.containsAll(readers));
    }

    private Map<String, Object> withPasses(Map<String, Object> video, Identity id, String certSerial, java.time.Duration life, Predicate<String> mayOpen) {
        if (!running() || id.anonymous() || Json.bool(cfg(), "anonymousRead", false)) {
            return video;
        }
        // Certificates this server has no record of cannot be revoked, so their owner's name stands for them.
        boolean known = id.name().equalsIgnoreCase(directory.certificateUser(certSerial));
        VideoPass.Holder holder = known ? new VideoPass.Holder("", certSerial) : new VideoPass.Holder(id.name(), "");
        String own = ownAddress();
        List<Map<String, Object>> feeds = new ArrayList<>();
        for (Map<String, Object> f : Json.objects(video, "feeds")) {
            String url = Json.str(f, "url", "");
            String path = url.startsWith(own) ? Registry.cleanPath(url.substring(own.length())) : null;
            Map<String, Object> feed = new java.util.LinkedHashMap<>(f);
            String pass = path == null || !mayOpen.test(path) ? null : passes.issue(holder, path, life);
            if (pass != null) {
                String login = VideoPass.LOGIN + ":" + pass + "@";
                feed.put("url", "rtsp://" + login + url.substring("rtsp://".length()));
                feed.computeIfPresent("address", (k, address) -> login + address);
            }
            feeds.add(feed);
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>(video);
        out.put("feeds", feeds);
        return out;
    }

    /** Applies a changed, disabled or deleted account to the streams this person sends and watches. */
    public void refreshUser(String name) {
        RtspServer server = rtsp;
        if (server == null) {
            return;
        }
        Identity now = current(name);
        boolean moved = false;
        for (Registry.Stream st : registry.list()) {
            if (!st.publisher.equalsIgnoreCase(name)) {
                continue;
            }
            List<String> groups = now == null ? List.of() : now.storageGroups(config.get().anonymousGroup);
            if (now == null) {
                stop(st.name);
            } else if (!groups.equals(groups(st))) {
                publisherGroups.put(st.publisher, groups);
                st.setMeta("groups", groups);
                videos.updateIfPresent(feedUid(st.name), v -> {
                    v.put("groups", groups);
                    return v;
                });
                moved = true;
            }
        }
        boolean everyone = moved;
        server.dropViewers((user, path) -> !everyone && !user.equalsIgnoreCase(name) || mayWatch(user, path));
    }

    /** Ends the streams that a person sends and watches with an earlier password. */
    public void dropOutdated(String name) {
        RtspServer viewers = rtsp;
        org.jtak.media.RtmpServer cameras = rtmp;
        if (viewers != null) {
            viewers.dropOutdated(name);
        }
        if (cameras != null) {
            cameras.dropOutdated(name);
        }
    }

    boolean mayWatch(String user, String path) {
        Identity id = current(user);
        Registry.Stream st = registry.get(path);
        return id != null && (st == null || visible(id, st));
    }

    /** Ends the video its holder watches after a certificate is revoked, who can go on with a sign-in that still works. */
    public void certificateRevoked(String serial) {
        RtspServer server = rtsp;
        String holder = directory.certificateUser(serial);
        if (server != null && !holder.isEmpty()) {
            server.dropViewers((user, path) -> !user.equalsIgnoreCase(holder));
        }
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
        return isFor(id, g);
    }

    // Administrators see everything, and other people see what has no groups or one of theirs.
    private static boolean isFor(Identity id, List<String> groups) {
        return id.admin() || groups.isEmpty() || !Collections.disjoint(groups, id.inGroups()) || !Collections.disjoint(groups, id.outGroups());
    }

    static String feedUid(String name) {
        return "jtak-live-" + name.replace("_", "__").replace("/", "_s");
    }

    private void published(Registry.Stream st) {
        List<String> groups = publisherGroups.getOrDefault(st.publisher, List.of());
        st.setMeta("groups", groups);
        String url = ownAddress() + st.name;
        String uid = feedUid(st.name);
        videos.put(uid, Json.map("uuid", uid, "alias", st.name, "active", true, "owner", st.publisher, "groups", groups,
                "live", true, "feeds", List.of(Json.map("uuid", uid + "-feed", "alias", st.name, "url", url,
                        "rtspReliable", 1, "networkTimeout", PLAYER_NETWORK_TIMEOUT_MS, "bufferTime", -1, "active", true)),
                "updated", clock.instant().toString()));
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
                    "readers", watching(st), "bytes", st.bytesIn.get(), "packets", st.packetsIn.get(), "codecs", codecs,
                    "browser", browser, "groups", groups(st), "lastData", last == null ? "" : last.toString(),
                    "rtsp", "rtsp://" + host + ":" + rtspPort + "/" + st.name, "recording", isRecording(st.name)));
        }
        return out;
    }

    /** How many people and programs watch a stream, where a recording is not one of them. */
    private long watching(Registry.Stream st) {
        if (!(st.meta("live") instanceof org.jtak.media.Live view)) {
            return st.readers();
        }
        // Every browser and the recording share the one reader of the live view.
        return st.readers() - 1L + view.viewers() - (isRecording(st.name) ? 1 : 0);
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
        AtomicBoolean stop = new AtomicBoolean();
        Recorder recorder = new Recorder(stop, new CountDownLatch(1));
        if (recorders.putIfAbsent(st.name, recorder) != null) {
            return false;
        }
        startRecorder("record-" + st.name, () -> {
            try {
                record(st, stop);
            } finally {
                recorders.remove(st.name, recorder);
                recorder.saved().countDown();
            }
        });
        return true;
    }

    /** Stops a recording and waits a moment for its file, returning false when there is none. */
    public boolean stopRecording(String name) {
        Recorder recorder = name == null ? null : recorders.remove(name);
        if (recorder == null) {
            return false;
        }
        recorder.stop().set(true);
        if (!Interruptible.succeeded(() -> recorder.saved().await(saveWait.toMillis(), TimeUnit.MILLISECONDS))) {
            LOG.info("the last file of recording " + name + " is still being saved");
        }
        return true;
    }

    private void record(Registry.Stream st, AtomicBoolean stop) {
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
        }
        LOG.info("recording started path=" + st.name);
        try {
            org.jtak.media.Live.Viewer viewer = live.watch();
            while (viewer != null) {
                viewer = recordFile(st, live, viewer, stop);
            }
        } finally {
            LOG.info("recording stopped path=" + st.name);
        }
    }

    /** Records one file and returns the viewer that the next file starts with, or null when the recording ends. */
    private org.jtak.media.Live.Viewer recordFile(
            Registry.Stream st,
            org.jtak.media.Live live,
            org.jtak.media.Live.Viewer viewer,
            AtomicBoolean stop) {
        org.jtak.media.Live.Picture picture = live.picture();
        Instant start = clock.instant();
        long minutes = Math.clamp(Json.num(cfg(), "recordMinutes", DEFAULT_RECORD_MINUTES), 1, MAX_RECORD_MINUTES);
        Instant end = start.plus(java.time.Duration.ofMinutes(minutes));
        String stamp =
                java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
                        .withZone(java.time.ZoneOffset.UTC)
                        .format(start);
        java.nio.file.Path file = recordingFile(st.name, stamp + ".mp4");
        if (file == null) {
            LOG.warning("refused to record " + st.name + " outside the recordings folder");
            live.unwatch(viewer);
            return null;
        }
        org.jtak.media.Mp4Writer w;
        try {
            w = writers.open(file, picture, Json.map("path", st.name, "file", file.getFileName().toString(), "start", start.toString(), "publisher", st.publisher,
                    "groups", groups(st), "width", picture.info().width(), "height", picture.info().height()));
        } catch (IOException e) {
            LOG.warning("recording " + st.name + " failed: " + Failures.reason(e));
            live.unwatch(viewer);
            return null;
        }
        org.jtak.media.Live.Viewer next = null;
        try {
            BooleanSupplier isOver = () -> stop.get() || st.isClosed();
            Interruptible.call(() -> writeFragments(viewer, w, () -> isOver.getAsBoolean() || clock.instant().isAfter(end)));
            boolean isLost = !isOver.getAsBoolean() && live.isStopped();
            if (isLost) {
                LOG.warning("recording " + st.name + " stopped because its video could no longer be read; start it again");
            }
            next = isOver.getAsBoolean() || isLost ? null : live.watch();
            live.stopSending(viewer);
            writeWaiting(viewer, w);
        } catch (IOException e) {
            LOG.severe("recording " + st.name + " stopped because it could not be written; free some disk space and start it again: " + Failures.reason(e));
            if (next != null) {
                live.unwatch(next);
            }
            next = null;
        } finally {
            live.unwatch(viewer);
        }
        Instant ended = clock.instant();
        if (next == null) {
            finishFile(w, ended);
        } else {
            // Finishing copies the whole file, which can take longer than the next file can wait.
            startRecorder("finish-" + st.name, () -> finishFile(w, ended));
        }
        return next;
    }

    private static void finishFile(org.jtak.media.Mp4Writer w, Instant ended) {
        Map<String, Object> details = new java.util.LinkedHashMap<>(w.details());
        details.put("end", ended.toString());
        details.put("duration", org.jtak.util.Numbers.round(w.duration(), 3));
        try {
            w.close();
        } catch (org.jtak.media.Mp4Writer.NothingRecordedException e) {
            return;
        } catch (IOException e) {
            LOG.severe("a recording of " + details.get("path") + " could not be saved: " + Failures.reason(e));
            return;
        }
        details.put("size", w.path().toFile().length());
        saveDetails(w.path(), details);
    }

    // Runs work on recordings that closing the server waits for.
    private void startRecorder(String name, Runnable work) {
        Thread t = Thread.ofVirtual().name(name).unstarted(() -> {
            try {
                work.run();
            } finally {
                recording.remove(Thread.currentThread());
            }
        });
        recording.add(t);
        t.start();
    }

    /** Saves what is known about a recording next to its video, returning false when it could not. */
    static boolean saveDetails(java.nio.file.Path video, Map<String, Object> details) {
        try {
            java.nio.file.Files.writeString(detailsOf(video), Json.write(details));
            return true;
        } catch (IOException e) {
            LOG.warning("could not save the details of recording " + video + ", so it is not listed: " + Failures.reason(e));
            return false;
        }
    }

    private static java.nio.file.Path detailsOf(java.nio.file.Path video) {
        return video.resolveSibling(video.getFileName() + ".json");
    }

    // Where a stream keeps a recording, or null when the stream's name is not a safe path.
    private java.nio.file.Path recordingFile(String stream, String file) {
        String path = Registry.cleanPath(stream);
        return path == null ? null : recordingsDir.resolve(path).resolve(file);
    }

    // Writes what the viewer receives until the file should end, and returns the number of fragments written.
    private static int writeFragments(org.jtak.media.Live.Viewer v, org.jtak.media.Mp4Writer w, BooleanSupplier isOver) throws IOException, InterruptedException {
        int written = 0;
        while (!isOver.getAsBoolean() && !v.isDone()) {
            Outbox.Sized<byte[]> frag = v.queue.poll(LONGEST_QUIET);
            if (frag != null && frag.value.length > 0) {
                w.writeFragment(frag.value);
                written++;
            }
        }
        return written;
    }

    // Writes what a viewer received before it stopped watching.
    private static void writeWaiting(org.jtak.media.Live.Viewer v, org.jtak.media.Mp4Writer w) throws IOException {
        for (Outbox.Sized<byte[]> frag = v.queue.poll(); frag != null; frag = v.queue.poll()) {
            if (frag.value.length > 0) {
                w.writeFragment(frag.value);
            }
        }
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
        try {
            for (java.nio.file.Path p : Folders.below(recordingsDir).files().stream().filter(LiveVideo::describesRecording).toList()) {
                try {
                    out.add(Json.parseObject(java.nio.file.Files.readString(p)));
                } catch (IOException | RuntimeException e) {
                    LOG.fine("skipped bad recording details " + p);
                }
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "could not list the recordings in " + recordingsDir, e);
        }
        out.sort((a, b) -> Json.str(b, "start", "").compareTo(Json.str(a, "start", "")));
        return out;
    }

    public static boolean recordingVisible(Identity id, Map<String, Object> m) {
        return id != null && isFor(id, Json.strings(m, "groups"));
    }

    /** The saved details and file of a recording addressed as path/file.mp4, or null. */
    public Object[] findRecording(String rest) {
        String r = Registry.trimSlashes(rest);
        int i = r.lastIndexOf('/');
        if (i < 0) {
            return null;
        }
        String file = r.substring(i + 1);
        java.nio.file.Path full = file.matches("[0-9]{8}-[0-9]{6}(-[0-9]{3})?\\.mp4") ? recordingFile(r.substring(0, i), file) : null;
        if (full == null) {
            return null;
        }
        try {
            Map<String, Object> meta = Json.parseObject(java.nio.file.Files.readString(detailsOf(full)));
            return java.nio.file.Files.isRegularFile(full) ? new Object[] {meta, full} : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    public boolean deleteRecording(java.nio.file.Path full) {
        try {
            boolean a = java.nio.file.Files.deleteIfExists(full);
            java.nio.file.Files.deleteIfExists(detailsOf(full));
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
        Instant cut = clock.instant().minus(java.time.Duration.ofDays(days));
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
        Closing.quietly(rtmp);
        rtmp = null;
        Closing.quietly(rtsp);
        rtsp = null;
        registry.closeAll();
        finishRecordings();
    }

    // Waits for the recorders to write the end of their files.
    private void finishRecordings() {
        Instant deadline = Instant.now().plus(finishTime);
        // A recorder can hand its last full file to another thread while this waits.
        while (!recording.isEmpty()) {
            for (Thread t : recording) {
                java.time.Duration left = java.time.Duration.between(Instant.now(), deadline);
                if (left.isNegative() || !Interruptible.succeeded(() -> t.join(left))) {
                    LOG.warning("a recording did not finish in time; its last file may be missing");
                    return;
                }
            }
        }
    }

    // Saves the recordings that a crash or power cut ended, and removes what cannot be saved.
    private void saveUnfinishedRecordings() {
        if (!java.nio.file.Files.isDirectory(recordingsDir)) {
            return;
        }
        try {
            List<java.nio.file.Path> left = Folders.below(recordingsDir).files().stream().filter(org.jtak.media.Mp4Writer::isWorkingFile).toList();
            List<org.jtak.media.Mp4Writer> unfinished = left.stream().map(LiveVideo::unfinished).filter(java.util.Objects::nonNull).toList();
            for (java.nio.file.Path p : left) {
                if (unfinished.stream().noneMatch(w -> w.uses(p))) {
                    java.nio.file.Files.deleteIfExists(p);
                }
            }
            for (org.jtak.media.Mp4Writer w : unfinished) {
                Instant ended = w.lastWritten();
                startRecorder("finish-" + w.path(), () -> {
                    LOG.info("saving the recording " + w.path() + ", which ended when the server was stopped without warning");
                    finishFile(w, ended);
                });
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "could not save unfinished recordings in " + recordingsDir, e);
        }
    }

    private static org.jtak.media.Mp4Writer unfinished(java.nio.file.Path working) {
        try {
            return org.jtak.media.Mp4Writer.recover(working);
        } catch (IOException | RuntimeException e) {
            LOG.warning("could not save the unfinished recording " + working + ": " + Failures.reason(e));
            return null;
        }
    }
}
