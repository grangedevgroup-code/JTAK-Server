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
    private static final Logger LOG = Logger.getLogger(LiveVideo.class.getName());

    public final Registry registry = new Registry();
    private final Supplier<Config> config;
    private final Directory directory;
    private final Collection videos;
    private final Supplier<String> publicHost;
    private RtspServer rtsp;
    private org.jtak.media.RtmpServer rtmp;
    private volatile int rtspPort;
    private volatile int rtmpPort;

    public LiveVideo(Supplier<Config> config, Directory directory, Collection videos, Supplier<String> publicHost) {
        this.config = config;
        this.publicHost = publicHost;
        this.directory = directory;
        this.videos = videos;
        registry.onPublish = this::published;
        registry.onUnpublish = this::unpublished;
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
        int port = (int) Json.num(cfg(), "rtspPort", 8554);
        int rtp = (int) Json.num(cfg(), "rtpPort", 8000);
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
        int rtmpWanted = (int) Json.num(cfg(), "rtmpPort", 1935);
        if (rtmpWanted > 0) {
            org.jtak.media.RtmpServer r = new org.jtak.media.RtmpServer(registry);
            r.auth = this::check;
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
            if (publish ? Json.bool(cfg(), "anonymousPublish", false) : Json.bool(cfg(), "anonymousRead", true)) {
                return "";
            }
            throw new RtspServer.Unauthorized();
        }
        Identity id = directory.authenticate(user, pass);
        if (id == null) {
            throw new RtspServer.Forbidden();
        }
        if (!publish) {
            Registry.Stream st = registry.get(path);
            if (st != null && !visible(id, st)) {
                throw new RtspServer.Forbidden();
            }
        }
        return id.name();
    }

    @SuppressWarnings("unchecked")
    public static List<String> groups(Registry.Stream st) {
        Object g = st.meta("groups");
        return g instanceof List<?> l ? (List<String>) l : List.of();
    }

    public static boolean visible(Identity id, Registry.Stream st) {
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
        return "jtak-live-" + name.replace('/', '-');
    }

    private void published(Registry.Stream st) {
        Directory.User u = directory.user(st.publisher);
        List<String> groups = u == null ? List.of() : new ArrayList<>(u.inGroups());
        st.setMeta("groups", groups);
        String host = publicHost.get();
        String url = "rtsp://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + rtspPort + "/" + st.name;
        String uid = feedUid(st.name);
        videos.put(uid, Json.map("uuid", uid, "alias", st.name, "active", true, "owner", st.publisher, "groups", groups,
                "live", true, "feeds", List.of(Json.map("uuid", uid + "-feed", "alias", st.name, "url", url,
                        "rtspReliable", 1, "networkTimeout", 5000, "bufferTime", -1, "active", true)),
                "updated", Instant.now().toString()));
        LOG.info("live video stream available path=" + st.name + " by " + st.publisher + " from " + st.source);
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
                    "rtsp", "rtsp://" + host + ":" + rtspPort + "/" + st.name));
        }
        return out;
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
    }
}
