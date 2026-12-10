package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.http.WebSocket;
import org.jtak.util.Json;
import org.jtak.util.LogBuffer;
import org.jtak.util.Qr;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.PUBLIC;
import static org.jtak.api.Api.SIGNED_IN;

/** Dashboard endpoints for markers, QR codes, enrollment codes, devices and live status views. */
final class DashApiRoutes {
    private static final long MAX_SHARE_MINUTES = 365L * 24 * 60;

    private static final int FRAGMENT_WAIT_SECONDS = 15;
    // A snapshot waits this long for a frame, checking on this beat.
    private static final int SNAPSHOT_WAIT_MS = 6000;
    private static final int SNAPSHOT_CHECK_MS = 200;
    private static final int MAX_DATA_CHARS = 2000;
    private static final int MAX_EXPORT_HOURS = 24 * 30;
    private static final int MAX_LOG_SOCKET_MESSAGE_BYTES = 4096;
    // The live log sends up to this many lines at a time, checking for more on this beat.
    private static final int LOG_BATCH_LINES = 500;
    private static final int LOG_POLL_MS = 500;
    private static final String CLUSTER_KEY_MISMATCH = "this server is not in the cluster or the cluster key does not match;"
            + " join with a fresh join code from a node that is already in the cluster";

    private final Api api;

    DashApiRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("DELETE", "/api/devices/{uid}", ADMIN, q -> {
            api.server.history.forget(q.param("uid"));
            return Response.json(Json.map("ok", true));
        });
        r.add("POST", "/api/markers", SIGNED_IN, this::marker);
        r.add("GET", "/api/qr", SIGNED_IN, this::qr);
        r.add("POST", "/api/connect/enroll", SIGNED_IN, this::enroll);
        r.add("GET", "/api/datafeeds", ADMIN, q -> Response.json(api.server.inputs.feeds()));
        r.add("GET", "/api/federation", ADMIN, q -> Response.json(Json.map("connections", api.server.federation.connections(),
                "seen", api.server.federation.seenFederates())));
        r.add("GET", "/api/peers", ADMIN, q -> Response.json(api.server.links.status()));
        r.add("GET", "/api/links", ADMIN, q -> Response.json(api.server.links.status()));
        r.add("POST", "/api/links/invite", ADMIN, q -> linkCall(() -> {
            Map<String, Object> b = Json.parseObject(q.bodyText());
            return api.server.links.invite(Json.str(b, "name", ""), Json.strings(b, "groups"));
        }));
        r.add("POST", "/api/links/join", ADMIN, q -> linkCall(() -> {
            Map<String, Object> b = Json.parseObject(q.bodyText());
            return api.server.links.join(Json.str(b, "code", ""), Json.str(b, "name", ""), Json.strings(b, "groups"));
        }));
        r.add("DELETE", "/api/links/{name}", ADMIN, q -> api.server.links.remove(q.param("name"))
                ? Response.json(Json.map("ok", true)) : Response.json(404, Json.map("error", "no link with that name")));
        r.add("GET", "/api/feeds", ADMIN, q -> Response.json(feeds()));
        r.add("GET", "/api/performance", ADMIN, q -> Response.json(Json.map("interval", 10, "current", api.server.metrics.now(),
                "history", api.server.metrics.series(), "system", api.server.system.snapshot())));
        r.add("GET", "/api/logs/stream", ADMIN, this::logStream);
        r.add("GET", "/locate", PUBLIC, q -> WebRoutes.asset("locate.html"));
        r.add("GET", "/.well-known/acme-challenge/{token}", PUBLIC, q -> {
            String v = api.server.letsEncrypt.challenge(q.param("token"));
            return v == null ? Response.text(404, "no such challenge") : Response.text(200, v);
        });
        r.add("GET", "/api/letsencrypt", ADMIN, q -> Response.json(api.server.letsEncrypt.status()));
        r.add("GET", "/api/update", ADMIN, q -> Response.json(api.server.updates.status()));
        r.add("GET", "/api/telegram", ADMIN, q -> Response.json(api.server.telegram.status()));
        r.add("GET", "/api/cluster", ADMIN, q -> Response.json(api.server.cluster.status()));
        r.add("GET", "/api/metrics/cloudwatch", ADMIN, q -> Response.json(api.server.cloudWatch.status()));
        r.add("GET", "/api/meshtastic", ADMIN, q -> Response.json(api.server.mesh.status()));
        r.add("POST", "/api/cluster/invite", ADMIN, q -> linkCall(() -> Json.map("code", api.server.cluster.invite())));
        r.add("POST", "/api/cluster/join", ADMIN, q -> linkCall(() -> {
            api.server.cluster.join(Json.str(Json.parseObject(q.bodyText()), "code", ""));
            boolean agent = api.server.agentFiles.agentStatus() != null;
            if (agent) {
                api.server.agentFiles.request("restart", Map.of(), Api.who(q).name());
            }
            return Json.map("ok", true, "restarting", agent, "message", agent ? "Joined. The server is restarting with the cluster's certificate authority."
                    : "Joined. Restart JTAK Server to finish; it will then use the cluster's certificate authority.");
        }));
        r.add("POST", "/api/cluster/leave", ADMIN, q -> {
            api.server.cluster.leave();
            return Response.json(Json.map("ok", true));
        });
        r.add(
                "GET",
                "/api/cluster/ws",
                PUBLIC,
                q ->
                        api.server.cluster.authorized(q.header("authorization"))
                                ? org.jtak.http.WebSocket.accept(
                                        q, null, 64 << 20, api.server.cluster::accept)
                                : Response.text(403, CLUSTER_KEY_MISMATCH));
        r.add("GET", "/api/cluster/blob/{hash}", PUBLIC, q -> {
            if (!api.server.cluster.authorized(q.header("authorization"))) {
                return Response.text(403, CLUSTER_KEY_MISMATCH);
            }
            java.nio.file.Path p = api.server.cluster.blob("files", q.param("hash"));
            return p == null ? Response.text(404, "no such file") : Response.file(p, "application/octet-stream");
        });
        r.add("GET", "/api/cluster/blob/{dir}/{hash}", PUBLIC, q -> {
            if (!api.server.cluster.authorized(q.header("authorization"))) {
                return Response.text(403, CLUSTER_KEY_MISMATCH);
            }
            java.nio.file.Path p = api.server.cluster.blob(q.param("dir"), q.param("hash"));
            return p == null ? Response.text(404, "no such file") : Response.file(p, "application/octet-stream");
        });
        r.add(
                "GET",
                "/api/video/streams",
                SIGNED_IN,
                q -> {
                    Map<String, Object> v = api.config().video;
                    String host = api.hostOf(q);
                    return Response.json(
                            Json.map(
                                    "enabled",
                                    api.server.liveVideo.running(),
                                    "rtspPort",
                                    api.server.liveVideo.rtspPort(),
                                    "rtpPort",
                                    Json.num(v, "rtpPort", org.jtak.core.LiveVideo.DEFAULT_RTP_PORT),
                                    "rtmpPort",
                                    api.server.liveVideo.rtmpPort(),
                                    "rtmpURL",
                                    api.server.liveVideo.rtmpPort() > 0
                                            ? "rtmp://"
                                                    + host
                                                    + ":"
                                                    + api.server.liveVideo.rtmpPort()
                                                    + "/live"
                                            : "",
                                    "streams",
                                    api.server.liveVideo.streams(Api.who(q), host),
                                    "publishURL",
                                    "rtsp://"
                                            + host
                                            + ":"
                                            + api.server.liveVideo.rtspPort()
                                            + "/live/NAME"));
                });
        r.add("GET", "/api/video/live/{path*}", SIGNED_IN, this::live);
        r.add("GET", "/api/video/recordings", SIGNED_IN, q -> {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> m : api.server.liveVideo.recordings()) {
                if (org.jtak.core.LiveVideo.recordingVisible(Api.who(q), m)) {
                    out.add(m);
                }
            }
            return Response.json(out);
        });
        r.add("GET", "/api/video/recordings/{rest*}", SIGNED_IN, q -> {
            Object[] f = api.server.liveVideo.findRecording(q.param("rest"));
            @SuppressWarnings("unchecked")
            Map<String, Object> meta = f == null ? null : (Map<String, Object>) f[0];
            if (meta == null || !org.jtak.core.LiveVideo.recordingVisible(Api.who(q), meta)) {
                return Response.json(404, Json.map("error", "recording not found"));
            }
            Response r2 = Response.ranged((java.nio.file.Path) f[1], "video/mp4", q.header("range"));
            if (!q.query("download", "").isEmpty()) {
                r2.attachment(Json.str(meta, "path", "").replace('/', '-') + "-" + Json.str(meta, "file", ""));
            }
            return r2;
        });
        r.add("DELETE", "/api/video/recordings/{rest*}", ADMIN, q -> {
            Object[] f = api.server.liveVideo.findRecording(q.param("rest"));
            if (f == null) {
                return Response.json(404, Json.map("error", "recording not found"));
            }
            if (!api.server.liveVideo.deleteRecording((java.nio.file.Path) f[1])) {
                String why = "could not delete the recording file; check its permissions";
                return Response.json(500, Json.map("error", why));
            }
            return Response.empty(204);
        });
        r.add("POST", "/api/video-record/{path*}", ADMIN, q -> {
            org.jtak.media.Registry.Stream st = api.server.liveVideo.registry.get(q.param("path"));
            if (st == null) {
                return Response.json(404, Json.map("error", "no live stream at that path"));
            }
            return api.server.liveVideo.startRecording(st) ? Response.json(Json.map("ok", true, "recording", true))
                    : Response.json(409, Json.map("error", "that stream is already recording"));
        });
        r.add("DELETE", "/api/video-record/{path*}", ADMIN, q -> api.server.liveVideo.stopRecording(
                org.jtak.media.Registry.cleanPath(q.param("path"))) ? Response.json(Json.map("ok", true, "recording", false))
                : Response.json(404, Json.map("error", "that stream is not recording")));
        r.add("DELETE", "/api/video/streams/{path*}", ADMIN, q -> api.server.liveVideo.stop(q.param("path"))
                ? Response.empty(204) : Response.json(404, Json.map("error", "no live stream at that path")));
        r.add("POST", "/api/telegram", ADMIN, q -> {
            try {
                api.server.telegram.test(api.config().name);
                return Response.json(api.server.telegram.status());
            } catch (IOException e) {
                return Response.json(502, Json.map("error", e.getMessage()));
            }
        });
        r.add("POST", "/api/update/check", ADMIN, q -> {
            api.server.updates.check();
            return Response.json(api.server.updates.status());
        });
        r.add("POST", "/api/update/install", ADMIN, q -> {
            try {
                return Response.json(Json.map("ok", true, "version", api.server.updates.install(Api.who(q).name())));
            } catch (IOException e) {
                return Response.json(409, Json.map("error", e.getMessage()));
            }
        });
        r.add("POST", "/api/letsencrypt", ADMIN, q -> {
            if (!api.server.letsEncrypt.enabled()) {
                return Response.json(400, Json.map("error", "turn on Let's Encrypt first"));
            }
            Thread.ofVirtual().name("letsencrypt").start(() -> api.server.letsEncrypt.renew(true));
            return Response.json(202, Json.map("ok", true));
        });
    }

    private interface LinkCall {
        Map<String, Object> run() throws Exception;
    }

    private static Response linkCall(LinkCall c) throws Exception {
        try {
            return Response.json(c.run());
        } catch (IllegalArgumentException e) {
            return Response.json(400, Json.map("error", e.getMessage()));
        }
    }

    /** Serves a live stream to browsers as an HLS playlist with fragments, or as one endless fragmented MP4. */
    private Response live(Request q) throws Exception {
        String rest = q.param("path");
        int slash = rest.lastIndexOf('/');
        if (slash < 0) {
            return Response.json(404, Json.map("error", "not found"));
        }
        String file = rest.substring(slash + 1);
        org.jtak.media.Registry.Stream st = api.server.liveVideo.registry.get(rest.substring(0, slash));
        if (st == null || !org.jtak.core.LiveVideo.visible(Api.who(q), st)) {
            return Response.json(404, Json.map("error", "no live stream at that path"));
        }
        org.jtak.media.Live l;
        try {
            l = org.jtak.media.Live.of(st);
        } catch (IllegalArgumentException e) {
            return Response.json(415, Json.map("error", e.getMessage()));
        }
        String wait = l.await(java.time.Duration.ofSeconds(8));
        if (!wait.isEmpty()) {
            return Response.json(503, Json.map("error", wait));
        }
        if (file.equals("live.mp4")) {
            String codec = l.codec();
            org.jtak.media.Live view = l;
            Response r = new Response(200).type("video/mp4; codecs=\"" + codec + "\"").header("X-Codec", codec)
                    .header("Cache-Control", "no-store");
            r.writer = out -> {
                out.write(view.init());
                out.flush();
                org.jtak.media.Live.Viewer v = view.watch();
                try {
                    while (!v.isDone()) {
                        byte[] frag = v.queue.poll(FRAGMENT_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                        if (frag == null || frag.length == 0) {
                            continue;
                        }
                        out.write(frag);
                        if (v.queue.isEmpty()) {
                            out.flush();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    view.unwatch(v);
                }
            };
            return r;
        }
        if (file.equals("index.m3u8")) {
            String pl = l.playlist();
            long deadline = System.currentTimeMillis() + SNAPSHOT_WAIT_MS;
            while (pl == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(SNAPSHOT_CHECK_MS);
                pl = l.playlist();
            }
            if (pl == null) {
                return Response.json(503, Json.map("error", "the first segment is not ready yet"));
            }
            return Response.bytes(200, "application/vnd.apple.mpegurl", pl.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                    .header("Cache-Control", "no-store");
        }
        if (file.equals("init.mp4")) {
            return Response.bytes(200, "video/mp4", l.init()).header("Cache-Control", "no-store");
        }
        if (file.matches("seg\\d{1,9}\\.m4s")) {
            byte[] seg = l.segment(Integer.parseInt(file.substring(3, file.length() - 4)));
            return seg == null ? Response.json(404, Json.map("error", "segment expired"))
                    : Response.bytes(200, "video/iso.segment", seg).header("Cache-Control", "no-store");
        }
        return Response.json(404, Json.map("error", "not found"));
    }

    private List<Map<String, Object>> feeds() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> f : api.server.inputs.feeds()) {
            out.add(Json.map("name", Json.str(f, "name", ""), "type", Json.str(f, "type", ""),
                    "enabled", !Json.bool(f, "disabled", false), "status", f));
        }
        return out;
    }

    private Response marker(Request q) throws IOException {
        Identity id = Api.who(q);
        Map<String, Object> b = Json.parseObject(q.bodyText());
        double lat = Json.dbl(b, "lat", Double.NaN);
        double lon = Json.dbl(b, "lon", Double.NaN);
        if (!org.jtak.util.Geo.isOnGlobe(lat, lon)) {
            return Response.json(400, Json.map("error", "latitude or longitude out of range"));
        }
        long minutes = Json.num(b, "minutes", 0);
        if (minutes <= 0 || minutes > MAX_SHARE_MINUTES) {
            minutes = 24 * 60;
        }
        String uid = Json.str(b, "uid", "").strip();
        if (!uid.matches("[A-Za-z0-9._:-]{1,128}")) {
            uid = CotEvent.newUid();
        }
        String type = Json.str(b, "type", "").strip();
        if (!type.matches("[a-zA-Z0-9-]{1,40}")) {
            type = "a-u-G";
        }
        CotEvent e = CotEvent.create(uid, type, minutes * 60);
        e.how = "h-g-i-g-o";
        e.lat = lat;
        e.lon = lon;
        e.hae = Json.dbl(b, "hae", 0);
        String name = Json.str(b, "name", "").strip();
        e.detail.add("contact").attr("callsign", name.isEmpty() ? "Marker" : name);
        String remarks = Json.str(b, "remarks", "");
        if (!remarks.isBlank()) {
            e.detail.add("remarks").text = remarks;
        }
        String color = Json.str(b, "color", "").strip();
        if (color.matches("-?[0-9]{1,11}")) {
            e.detail.add("color").attr("argb", color);
        }
        e.detail.add("link").attr("uid", "JTAK-" + api.config().nodeId).attr("relation", "p-p").attr("type", "a-f-G-U-C");
        e.detail.add("archive");
        Message m = new Message(e, null, new LinkedHashSet<>(api.writeGroups(id)));
        m.everyone = id.admin();
        api.server.broker.publish(m);
        return Response.json(Json.map("ok", true, "uid", uid));
    }

    private Response qr(Request q) {
        String data = q.query("data", "");
        if (data.isEmpty() || data.length() > MAX_DATA_CHARS) {
            return Response.json(400, Json.map("error", "data parameter is required (up to 2000 characters)"));
        }
        Qr code;
        try {
            code = Qr.encode(data);
        } catch (IllegalArgumentException e) {
            return Response.json(400, Json.map("error", e.getMessage()));
        }
        if ("png".equals(q.query("format", ""))) {
            return Response.bytes(200, "image/png", code.png(8, 4));
        }
        return Response.bytes(200, "image/svg+xml", code.svg().getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .header("Content-Security-Policy", "sandbox; default-src 'none'");
    }

    private Response enroll(Request q) throws IOException {
        Identity id = Api.who(q);
        String text = q.bodyText();
        Map<String, Object> b = text.isBlank() ? Map.of() : Json.parseObject(text);
        String user = Json.str(b, "user", "").isBlank() ? id.name() : Json.str(b, "user", "").strip();
        if (!user.equalsIgnoreCase(id.name()) && !id.admin()) {
            return Response.json(403, Json.map("error", "you can only create enrollment codes for yourself"));
        }
        if (api.server.directory.user(user) == null) {
            return Response.json(404, Json.map("error", "no such user"));
        }
        String host = Json.str(b, "host", "").isBlank() ? api.hostOf(q) : Json.str(b, "host", "").strip();
        if (!org.jtak.util.Hosts.isNameOrAddress(host)) {
            return Response.json(400, Json.map("error", org.jtak.util.Hosts.INVALID));
        }
        long hours = Json.num(b, "hours", 24);
        if (hours <= 0 || hours > MAX_EXPORT_HOURS) {
            hours = 24;
        }
        org.jtak.auth.Tokens.Created t = api.server.tokens.createEnrollment(user, Duration.ofHours(hours));
        String atak = Packages.enrollLink(api.config(), host, user, t.token());
        String itak = Packages.itakString(api.config(), host, false);
        return Response.json(Json.map("user", user, "token", t.token(), "expires", Json.str(t.info(), "expires", ""),
                "atak", atak, "itak", itak, "atakQR", Qr.encode(atak).svg(), "itakQR", Qr.encode(itak).svg()));
    }

    private Response logStream(Request q) {
        return WebSocket.accept(q, null, MAX_LOG_SOCKET_MESSAGE_BYTES, ws -> {
            Thread reader = Thread.ofVirtual().start(() -> {
                try {
                    while (ws.read() != null) {
                        continue;
                    }
                } catch (IOException e) {
                    ws.close(1000);
                }
                ws.close(1000);
            });
            List<Map<String, Object>> tail = LogBuffer.get().since(0, Integer.MAX_VALUE);
            long seq = tail.isEmpty() ? 0 : Json.num(tail.getLast(), "seq", 0);
            try {
                while (!ws.isClosed()) {
                    for (Map<String, Object> line : LogBuffer.get().since(seq, LOG_BATCH_LINES)) {
                        seq = Json.num(line, "seq", seq);
                        ws.sendText(Json.write(line));
                    }
                    Thread.sleep(LOG_POLL_MS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                reader.interrupt();
            }
        });
    }
}
