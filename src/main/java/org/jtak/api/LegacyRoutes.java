package org.jtak.api;

import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.http.HttpException;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.Collection;
import org.jtak.store.History;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.USER;

/** Older TAK Server servlets and the smaller Marti endpoints such as KML, CoT queries and client logs. */
final class LegacyRoutes {
    private static final int MAX_KML_POINTS = 100_000;
    private static final int MAX_QUERY_ROWS = 100_000;
    private static final int DEFAULT_QUERY_ROWS = 10_000;
    private static final double EARTH_RADIUS_METERS = 6_371_000;
    // A send job stops after an hour, and replay waits at most ten minutes between two events.
    private static final long MAX_SEND_MS = Duration.ofHours(1).toMillis();
    private static final long MAX_REPLAY_GAP_MS = Duration.ofMinutes(10).toMillis();
    private static final int SEND_READ_TIMEOUT_MS = 30_000;
    private static final int SEND_CONNECT_TIMEOUT_MS = 10_000;

    private static final int MAX_SAVED_SEARCHES = 200;
    private static final int COPY_BUFFER_BYTES = 8192;
    private static final Logger LOG = Logger.getLogger(LegacyRoutes.class.getName());
    private static final String KML = "application/vnd.google-earth.kml+xml";
    private static final int MAX_CLIENT_LOGS = 5000;
    private static final int MAX_UNPACKED_LOG_BYTES = 64 << 20;

    private final Api api;
    private final Collection clientLogs;
    private final Collection signal;
    private final Path logDir;
    private final Map<String, Map<String, Object>> searches = new ConcurrentHashMap<>();

    LegacyRoutes(Api api) {
        this.api = api;
        try {
            clientLogs = api.server.store("client-logs.jsonl");
            signal = api.server.store("signal-prekeys.jsonl");
            logDir = api.server.dataDir.resolve("client-logs");
            Files.createDirectories(logDir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void register(Router r) {
        for (String m : List.of("GET", "POST")) {
            r.add(m, "/Marti/LatestKML", USER, this::latestKml);
            r.add(m, "/Marti/TracksKML", USER, this::tracksKml);
            r.add(m, "/Marti/ExportMissionKML", USER, this::tracksKml);
            r.add(m, "/Marti/CotQueryServlet", ADMIN, this::cotQuery);
            r.add(m, "/Marti/GetTime", USER, q -> {
                Instant now = Instant.now();
                return Response.json(Json.map("time", now.toEpochMilli(), "iso", now.toString()));
            });
            r.add(m, "/Marti/GetCotData", USER, this::getCotData);
        }
        r.add("GET", "/Marti/api/cot/search", ADMIN, q -> Response.apiResult("com.bbn.marti.cot.search.model.CotSearch", searchList()));
        r.add("GET", "/Marti/api", ADMIN, q -> Response.apiResult("com.bbn.marti.cot.search.model.CotSearch", searchList()));
        r.add("POST", "/Marti/DBAdmin", ADMIN, this::dbAdmin);

        r.add("POST", "/Marti/ErrorLog", USER, this::logUpload);
        r.add("GET", "/Marti/ErrorLog", ADMIN, this::logGet);
        r.add("DELETE", "/Marti/ErrorLog", ADMIN, this::logDelete);
        r.add("GET", "/api/client-logs", ADMIN, this::logGet);
        r.add("GET", "/api/client-logs/{id}", ADMIN, this::logGet);
        r.add("DELETE", "/api/client-logs/{id}", ADMIN, this::logDelete);

        r.add("POST", "/Marti/api/signal/identity", USER, this::signalPost);
        r.add("GET", "/Marti/api/signal/identity", USER, this::signalNext);
        r.add("GET", "/Marti/api/signal/identity/preKeyCount", USER, q -> {
            Map<String, Object> b = bundleFor(q.query("clientUid", ""));
            return b == null ? Response.empty(404) : Response.json(Json.objects(b, "preKeys").size());
        });
        r.add("GET", "/Marti/api/signal/identity/metadata", USER, q -> {
            Map<String, Object> b = bundleFor(q.query("clientUid", ""));
            return b == null ? Response.empty(404) : Response.json(Json.map("uid", Json.str(b, "uid", ""),
                    "deviceId", Json.num(b, "deviceId", 0), "registrationId", Json.num(b, "registrationId", 0),
                    "identityKey", Json.str(b, "identityKey", ""), "preKeyCount", Json.objects(b, "preKeys").size(),
                    "kyberPreKeyCount", Json.objects(b, "kyberPreKeys").size()));
        });

        r.add("PUT", "/Marti/api/groups/active", USER, q -> setActive(q, Api.who(q).name(), activeBody(q)));
        r.add("PUT", "/Marti/api/groups/activebits", USER, this::activeBits);
        r.add("PUT", "/Marti/api/groups/activeForce", ADMIN, q -> {
            String user = q.query("username", "");
            if (api.server.directory.user(user) == null) {
                return Response.json(404, Json.map("error", "no such user"));
            }
            return setActive(q, user, activeBody(q));
        });
        r.add("GET", "/Marti/api/util/isLdapAdmin", USER, q -> Response.json(Api.who(q).admin()
                && api.server.directory.ldap().enabled()));
        r.add("GET", "/Marti/api/cadownload", Api.PUBLIC, this::caDownload);

        r.add("POST", "/Marti/api/subscriptions/add", ADMIN, this::subscriptionAdd);
        r.add("GET", "/Marti/api/subscription/{uid}", USER, this::subscriptionOne);
        r.add("PUT", "/Marti/api/subscriptions/{uid}/filter", ADMIN, this::filterPut);
        r.add("DELETE", "/Marti/api/subscriptions/{uid}/filter", ADMIN, q -> {
            Client c = client(q.param("uid"));
            if (c == null) {
                return Response.json(404, Json.map("error", "no connected client with that uid"));
            }
            c.geoFilter = null;
            return Response.empty(200);
        });
    }

    private static Map<String, String> params(Request q) throws IOException {
        return AuthVideoRoutes.formParams(q);
    }

    private Client client(String uid) {
        Client c = api.server.broker.byUid(uid);
        return c != null ? c : api.server.broker.byId(uid);
    }

    private static boolean typeMatches(String type, List<String> prefixes) {
        for (String p : prefixes) {
            if (type.startsWith(p.endsWith("*") ? p.substring(0, p.length() - 1) : p)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> list(String s) {
        List<String> out = new ArrayList<>();
        for (String p : s.split(",")) {
            if (!p.isBlank()) {
                out.add(p.strip());
            }
        }
        return out;
    }

    private static String color(String type) {
        if (type.startsWith("a-f") || type.startsWith("a-a")) {
            return "ffffff00";
        }
        if (type.startsWith("a-h") || type.startsWith("a-s") || type.startsWith("a-j") || type.startsWith("a-k")) {
            return "ff0000ff";
        }
        return type.startsWith("a-n") ? "ff00ff00" : "ff00ffff";
    }

    private Response latestKml(Request q) throws IOException {
        Map<String, String> p = params(q);
        long secago = 0;
        if (!p.getOrDefault("secago", "").isEmpty()) {
            try {
                secago = Long.parseLong(p.get("secago"));
            } catch (NumberFormatException e) {
                secago = -1;
            }
            if (secago < 0) {
                return Response.text(400, "Illegal value for parameter \"secago\"");
            }
        }
        List<String> types = list(p.getOrDefault("cotType", ""));
        Identity id = Api.who(q);
        Instant now = Instant.now();
        String base = (q.secure ? "https://" : "http://") + q.header("host");
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><kml xmlns=\"http://www.opengis.net/kml/2.2\"><Document><name>")
                .append(Xml.escape(api.config().name)).append(" latest</name>");
        List<Message> msgs = new ArrayList<>(api.server.broker.latest());
        msgs.sort(Comparator.comparing(m -> m.event.uid));
        for (Message m : msgs) {
            CotEvent e = m.event;
            if (!(id.admin() || m.everyone || m.readableBy(id))
                    || secago > 0 && e.time.isBefore(now.minusSeconds(secago))
                    || !types.isEmpty() && !typeMatches(e.type, types) || e.lat == 0 && e.lon == 0) {
                continue;
            }
            String name = e.callsign().isEmpty() ? e.uid : e.callsign();
            b.append("<Placemark><name>").append(Xml.escape(name)).append("</name><description>")
                    .append(Xml.escape(e.type + " " + CotEvent.fmtTime(e.time))).append("</description><Style><IconStyle><color>")
                    .append(color(e.type)).append("</color><Icon><href>")
                    .append(Xml.escape(base + "/Marti/api/iconimage?cotType=" + java.net.URLEncoder.encode(e.type, StandardCharsets.UTF_8)))
                    .append("</href></Icon></IconStyle></Style><Point><coordinates>").append(e.lon).append(',').append(e.lat)
                    .append(',').append(e.hae == CotEvent.UNKNOWN ? 0 : e.hae).append("</coordinates></Point></Placemark>");
        }
        b.append("</Document></kml>");
        return Response.bytes(200, KML, b.toString().getBytes(StandardCharsets.UTF_8)).attachment("LatestKML.kml");
    }

    private Response tracksKml(Request q) throws IOException {
        Map<String, String> p = params(q);
        Instant now = Instant.now();
        Instant end = time(p.getOrDefault("endTime", ""), now);
        Instant start = time(p.getOrDefault("startTime", ""), end.minus(Duration.ofDays(1)));
        List<String> uids = list(p.getOrDefault("uid", ""));
        Identity id = Api.who(q);
        List<History.Entry> hits = api.server.history.search(start, end,
                rec -> (uids.isEmpty() || uids.contains(Json.str(rec, "uid", "")))
                        && Api.visible(id, Json.strings(rec, "groups"), null), MAX_KML_POINTS);
        return Response.bytes(200, KML, OpsRoutes.tracksKml(hits).getBytes(StandardCharsets.UTF_8)).attachment("export.kml");
    }

    private static Instant time(String s, Instant def) {
        return Api.requestTime(s, def);
    }

    private static double num(Map<String, String> p, String k) {
        try {
            return Double.parseDouble(p.getOrDefault(k, "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static double meters(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dp = Math.toRadians(lat2 - lat1);
        double dl = Math.toRadians(lon2 - lon1);
        double a =
                Math.sin(dp / 2) * Math.sin(dp / 2)
                        + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        double earthRadiusMeters = EARTH_RADIUS_METERS;
        return 2 * earthRadiusMeters * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    /** Sends matching history to a TCP or UDP endpoint, optionally replayed at its original pace. */
    private Response cotQuery(Request q) throws IOException {
        Map<String, String> p = params(q);
        String host = p.getOrDefault("hostName", "");
        String proto = p.getOrDefault("protocol", "tcp").toLowerCase(Locale.ROOT);
        int port;
        try {
            port = Integer.parseInt(p.getOrDefault("port", ""));
        } catch (NumberFormatException e) {
            port = 0;
        }
        if (host.isBlank() || port <= 0 || port > org.jtak.net.Ports.MAX_PORT) {
            return Response.text(400, "Invalid port number");
        }
        Instant now = Instant.now();
        String minS = p.getOrDefault("minimumStartTime", "");
        String maxS = p.getOrDefault("maximumStartTime", "");
        Instant start = time(minS, now.minus(Duration.ofDays(Math.max(1, api.config().historyDays))));
        Instant end = time(maxS, now);
        if (!minS.isBlank() && CotEvent.time(minS.strip()) == null
                || !maxS.isBlank() && CotEvent.time(maxS.strip()) == null) {
            return Response.text(400, "Invalid date format. An example of the  correct date format is: 2001-03-29T16:41:03.5Z");
        }
        int limit = (int) num(p, "maximumResults");
        if (limit <= 0 || limit > MAX_QUERY_ROWS) {
            limit = DEFAULT_QUERY_ROWS;
        }
        String uid = p.getOrDefault("uid", "");
        Identity id = Api.who(q);
        List<History.Entry> hits =
                api.server.history.search(
                        start,
                        end,
                        rec ->
                                (uid.isEmpty() || uid.equals(Json.str(rec, "uid", "")))
                                        && Api.visible(id, Json.strings(rec, "groups"), null),
                        limit);
        if ("true".equals(p.get("latestByUid"))) {
            Map<String, History.Entry> last = new LinkedHashMap<>();
            for (History.Entry e : hits) {
                last.put(e.event().uid, e);
            }
            hits = new ArrayList<>(last.values());
        }
        List<String> types = list(p.getOrDefault("cotType", ""));
        String area = p.getOrDefault("searchArea", "").toLowerCase(Locale.ROOT);
        List<CotEvent> keep = new ArrayList<>();
        for (History.Entry h : hits) {
            CotEvent e = h.event();
            if (!types.isEmpty() && !typeMatches(e.type, types)) {
                continue;
            }
            if (area.equals("rectangle") && (e.lat > num(p, "rectangleTop") || e.lat < num(p, "rectangleBottom")
                    || e.lon < num(p, "rectangleLeft") || e.lon > num(p, "rectangleRight"))) {
                continue;
            }
            if (area.equals("circle") && meters(e.lat, e.lon, num(p, "centerLatitude"), num(p, "centerLongitude")) > num(p, "radius")) {
                continue;
            }
            keep.add(e);
        }
        keep.sort(Comparator.comparing(e -> e.time));
        String searchId = CotEvent.newUid();
        Map<String, Object> s = new ConcurrentHashMap<>(Json.map("id", searchId, "status", "SUBMITTED", "message", "",
                "count", keep.size(), "bytesSent", 0L, "timestamp", now.toString(), "active", true,
                "target", proto + "://" + host + ":" + port));
        searches.put(searchId, s);
        if (searches.size() > MAX_SAVED_SEARCHES) {
            searches.values().stream().filter(x -> !Json.bool(x, "active", false))
                    .min(Comparator.comparing(x -> Json.str(x, "timestamp", "")))
                    .ifPresent(x -> searches.remove(Json.str(x, "id", "")));
        }
        boolean replay = "true".equals(p.get("replayMode"));
        double speed = num(p, "replaySpeed") > 0 ? num(p, "replaySpeed") : 1;
        int fport = port;
        Thread.ofVirtual().name("cot-query-" + searchId).start(() -> deliver(s, proto, host, fport, keep, replay, speed));
        LOG.info("CoT query " + searchId + " sends " + keep.size() + " events to " + s.get("target") + " for " + id.name());
        return Response.ok(searchId);
    }

    private void deliver(
            Map<String, Object> s,
            String proto,
            String host,
            int port,
            List<CotEvent> events,
            boolean replay,
            double speed) {
        long deadline = System.currentTimeMillis() + MAX_SEND_MS;
        try (AutoCloseable conn = proto.equals("udp") ? new DatagramSocket() : new Socket()) {
            OutputStream out = null;
            InetSocketAddress to = new InetSocketAddress(host, port);
            if (conn instanceof Socket sock) {
                sock.connect(to, SEND_CONNECT_TIMEOUT_MS);
                sock.setSoTimeout(SEND_READ_TIMEOUT_MS);
                out = sock.getOutputStream();
            }
            s.put("status", replay ? "REPLAYING" : "SENDING");
            Instant prev = null;
            for (CotEvent e : events) {
                if (replay && prev != null) {
                    long gap = (long) (Duration.between(prev, e.time).toMillis() / speed);
                    if (gap > 0) {
                        Thread.sleep(Math.min(gap, MAX_REPLAY_GAP_MS));
                    }
                }
                if (System.currentTimeMillis() > deadline) {
                    throw new IOException("the query ran past one hour");
                }
                prev = e.time;
                byte[] b = e.toBytes();
                if (out != null) {
                    out.write(b);
                    out.flush();
                } else {
                    ((DatagramSocket) conn).send(new DatagramPacket(b, b.length, to));
                }
                s.put("bytesSent", Json.num(s, "bytesSent", 0) + b.length);
            }
            s.put("status", "DONE");
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            s.put("status", "ERROR");
            s.put("message", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            s.put("active", false);
        }
    }

    private List<Map<String, Object>> searchList() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> s : searches.values()) {
            out.add(new LinkedHashMap<>(s));
        }
        out.sort(Comparator.comparing((Map<String, Object> m) -> Json.str(m, "timestamp", "")).reversed());
        return out;
    }

    private Response dbAdmin(Request q) throws IOException {
        String action = params(q).getOrDefault("action", params(q).getOrDefault("op", "")).toLowerCase(Locale.ROOT);
        if (!action.equals("vacuum") && !action.equals("reindex")) {
            return Response.text(400, "Invalid parameters");
        }
        api.server.runRetention();
        return Response.ok("Success");
    }

    private Response getCotData(Request q) throws IOException {
        Map<String, String> p = params(q);
        String uid = p.getOrDefault("uid", p.getOrDefault("cotId", ""));
        if (uid.isEmpty()) {
            return Response.text(400, "either uid or cotId must be specified as a request parameter");
        }
        Identity id = Api.who(q);
        Message m = api.server.broker.latest(uid);
        CotEvent e = null;
        if (m != null && (id.admin() || m.everyone || m.readableBy(id))) {
            e = m.event;
        } else {
            History.Entry h = api.server.history.latest(uid);
            if (h != null && Api.visible(id, List.copyOf(h.groups()), null)) {
                e = h.event();
            }
        }
        if (e == null) {
            return Response.text(404, "no event for uid " + uid);
        }
        if (p.containsKey("xml") || q.accepts("xml") && !q.accepts("json")) {
            return Response.xml(e.toXmlString());
        }
        Xml remarks = e.detail.child("remarks");
        return Response.json(Json.map("uid", e.uid, "type", e.type, "how", e.how, "lat", e.lat, "lon", e.lon,
                "hae", e.hae, "ce", e.ce, "le", e.le, "remarks", remarks == null ? "" : remarks.text,
                "detail", e.detail.toString()));
    }

    private void storeLogs(Map<String, String> p, Map<String, byte[]> files, Identity id) throws IOException {
        long next = clientLogs.keys().stream().mapToLong(k -> {
            try {
                return Long.parseLong(k);
            } catch (NumberFormatException e) {
                return 0;
            }
        }).max().orElse(0) + 1;
        for (Map.Entry<String, byte[]> f : files.entrySet()) {
            String key = Long.toString(next++);
            Files.write(logDir.resolve(key + ".log"), f.getValue());
            clientLogs.put(key, Json.map("id", Long.parseLong(key), "uid", p.get("uid"), "callsign", p.getOrDefault("callsign", ""),
                    "platform", p.getOrDefault("platform", ""), "majorVersion", p.getOrDefault("majorVersion", ""),
                    "minorVersion", p.getOrDefault("minorVersion", ""), "filename", safeName(f.getKey()),
                    "size", f.getValue().length, "user", id.anonymous() ? "" : id.name(), "time", Instant.now().toString()));
        }
    }

    /** Stores logs an ATAK device uploads, unpacking a zip or base64 zip into one record per file. */
    private Response logUpload(Request q) throws IOException {
        byte[] body = q.body(q.maxBody());
        Map<String, String> p = new LinkedHashMap<>();
        Request.parseQuery(q.rawQuery).forEach((k, v) -> p.put(k, v.isEmpty() ? "" : v.getFirst()));
        if (p.getOrDefault("uid", "").isEmpty()) {
            return Response.text(400, "uid is required");
        }
        Map<String, byte[]> files = unpackLogs(body);
        if (files.isEmpty()) {
            return Response.text(400, "the upload contained no logs");
        }
        Identity id = Api.who(q);
        synchronized (clientLogs) {
            storeLogs(p, files, id);
        }
        List<String> keys = clientLogs.keys();
        keys.sort(Comparator.comparingLong(Long::parseLong));
        for (int i = 0; i < keys.size() - MAX_CLIENT_LOGS; i++) {
            clientLogs.delete(keys.get(i));
            Files.deleteIfExists(logDir.resolve(keys.get(i) + ".log"));
        }
        LOG.info("client logs received uid=" + p.get("uid") + " files=" + files.size());
        return Response.empty(200);
    }

    static String safeName(String name) {
        String n = name.replace('\\', '/');
        n = n.substring(n.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._-]", "_");
        return n.isEmpty() || n.startsWith(".") ? "log.txt" : n;
    }

    private static Map<String, byte[]> unpackLogs(byte[] body) throws IOException {
        byte[] data = body;
        String text = new String(body, StandardCharsets.US_ASCII).strip();
        if (!text.isEmpty() && text.matches("[A-Za-z0-9+/=_\\-\\s]+")) {
            try {
                data = Base64.getMimeDecoder().decode(text.replace('-', '+').replace('_', '/'));
            } catch (IllegalArgumentException e) {
                data = body;
            }
        }
        Map<String, byte[]> out = new LinkedHashMap<>();
        long unpacked = 0;
        if (data.length > 4 && data[0] == 'P' && data[1] == 'K') {
            try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(data))) {
                ZipEntry ze;
                while ((ze = z.getNextEntry()) != null) {
                    if (ze.isDirectory() || ze.getName().startsWith("MANIFEST/")) {
                        continue;
                    }
                    ByteArrayOutputStream b = new ByteArrayOutputStream();
                    byte[] buf = new byte[COPY_BUFFER_BYTES];
                    int n;
                    while ((n = z.read(buf)) > 0) {
                        unpacked += n;
                        if (unpacked > MAX_UNPACKED_LOG_BYTES) {
                            throw new HttpException(413, "the logs are larger than 64 MB when unpacked");
                        }
                        b.write(buf, 0, n);
                    }
                    out.put(safeName(ze.getName()), b.toByteArray());
                }
            }
            if (!out.isEmpty()) {
                return out;
            }
        }
        if (data.length > 0) {
            out.put("log-" + Instant.now().toString().replace(':', '-') + ".txt", data);
        }
        return out;
    }

    private List<Map<String, Object>> selectLogs(Request q) {
        String ids = q.params.containsKey("id") ? q.param("id") : q.query("id", "");
        List<String> want = list(ids);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> l : clientLogs.values()) {
            String id = Long.toString(Json.num(l, "id", 0));
            if (!want.isEmpty() && !want.contains("ALL") && !want.contains(id)
                    || !q.query("uid", "").isEmpty() && !q.query("uid", "").equals(Json.str(l, "uid", ""))
                    || !q.query("callsign", "").isEmpty() && !q.query("callsign", "").equalsIgnoreCase(Json.str(l, "callsign", ""))
                    || !q.query("platform", "").isEmpty() && !q.query("platform", "").equalsIgnoreCase(Json.str(l, "platform", ""))) {
                continue;
            }
            out.add(l);
        }
        out.sort(Comparator.comparingLong((Map<String, Object> l) -> Json.num(l, "id", 0)).reversed());
        return out;
    }

    private Response logGet(Request q) throws IOException {
        List<Map<String, Object>> list = selectLogs(q);
        String ids = q.params.containsKey("id") ? q.param("id") : q.query("id", "");
        if (ids.isEmpty()) {
            return Response.json(list);
        }
        if (list.isEmpty()) {
            return Response.text(404, "no such log");
        }
        if (list.size() == 1 && !ids.equals("ALL")) {
            Path f = logDir.resolve(Json.num(list.getFirst(), "id", 0) + ".log");
            if (!Files.exists(f)) {
                return Response.text(404, "log content missing");
            }
            return Response.bytes(200, "text/plain; charset=utf-8", Files.readAllBytes(f))
                    .attachment(Json.str(list.getFirst(), "filename", "log.txt"));
        }
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bo)) {
            for (Map<String, Object> l : list) {
                Path f = logDir.resolve(Json.num(l, "id", 0) + ".log");
                if (Files.exists(f)) {
                    String who = Json.str(l, "callsign", "").isEmpty() ? Json.str(l, "uid", "") : Json.str(l, "callsign", "");
                    z.putNextEntry(new ZipEntry(Json.num(l, "id", 0) + "_" + safeName(who) + "_" + Json.str(l, "filename", "log.txt")));
                    z.write(Files.readAllBytes(f));
                    z.closeEntry();
                }
            }
        }
        return Response.bytes(200, "application/zip", bo.toByteArray()).attachment("logs_" + Instant.now().toString().replace(':', '-') + ".zip");
    }

    private Response logDelete(Request q) throws IOException {
        List<Map<String, Object>> list = selectLogs(q);
        String ids = q.params.containsKey("id") ? q.param("id") : q.query("id", "");
        if (ids.isEmpty()) {
            return Response.text(400, "give the id of the logs to delete, or ALL");
        }
        for (Map<String, Object> l : list) {
            String key = Long.toString(Json.num(l, "id", 0));
            clientLogs.delete(key);
            Files.deleteIfExists(logDir.resolve(key + ".log"));
        }
        return Response.json(Json.map("deleted", list.size()));
    }

    private Map<String, Object> bundleFor(String uid) {
        Map<String, Object> best = null;
        for (Map<String, Object> b : signal.values()) {
            if (uid.equals(Json.str(b, "uid", "")) && (best == null || Json.num(b, "deviceId", 0) < Json.num(best, "deviceId", 0))) {
                best = b;
            }
        }
        return best;
    }

    // True when neither another account's keys nor its live connection hold this device uid.
    private boolean mayPublishKeys(String uid, Identity id) {
        String name = id.anonymous() ? "" : id.name();
        Client device = api.server.broker.byUid(uid);
        if (device != null && !device.identity().anonymous() && !device.identity().name().equalsIgnoreCase(name)) {
            return false;
        }
        return signal.values().stream().filter(b -> uid.equals(Json.str(b, "uid", "")))
                .map(b -> Json.str(b, "username", "")).allMatch(owner -> owner.isEmpty() || owner.equalsIgnoreCase(name));
    }

    private Response signalPost(Request q) throws IOException {
        String uid = q.query("clientUid", "");
        Map<String, Object> b;
        try {
            b = Json.parseObject(new String(q.body(4 << 20), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            return Response.empty(400);
        }
        if (uid.isEmpty() || Json.str(b, "identityKey", "").isEmpty()) {
            return Response.empty(400);
        }
        Identity id = Api.who(q);
        String key = uid + "\u0000" + Json.num(b, "deviceId", 0);
        synchronized (signal) {
            if (!id.admin() && !mayPublishKeys(uid, id)) {
                return Response.empty(403);
            }
            b.put("uid", uid);
            b.put("username", id.anonymous() ? "" : id.name());
            b.put("updated", Instant.now().toString());
            b.putIfAbsent("preKeys", new ArrayList<>());
            b.putIfAbsent("kyberPreKeys", new ArrayList<>());
            signal.put(key, b);
        }
        return Response.empty(200);
    }

    /** Hands out one bundle with a single one-time prekey, consuming that prekey. */
    private Response signalNext(Request q) {
        synchronized (signal) {
            Map<String, Object> b = bundleFor(q.query("clientUid", ""));
            if (b == null) {
                return Response.empty(404);
            }
            List<Map<String, Object>> pre = new ArrayList<>(Json.objects(b, "preKeys"));
            List<Map<String, Object>> kyber = new ArrayList<>(Json.objects(b, "kyberPreKeys"));
            Map<String, Object> out = new LinkedHashMap<>(b);
            out.put("preKeys", new ArrayList<>());
            out.put("kyberPreKeys", new ArrayList<>());
            Map<String, Object> k = kyber.stream().filter(x -> !Json.bool(x, "lastResort", false)).findFirst().orElse(null);
            if (k != null) {
                kyber.remove(k);
                out.put("kyberPreKeys", List.of(k));
            } else {
                kyber.stream().filter(x -> Json.bool(x, "lastResort", false)).findFirst()
                        .ifPresent(x -> out.put("kyberPreKeys", List.of(x)));
            }
            if (!pre.isEmpty()) {
                out.put("preKeys", List.of(pre.removeFirst()));
            }
            b.put("preKeys", pre);
            b.put("kyberPreKeys", kyber);
            signal.put(Json.str(b, "uid", "") + "\u0000" + Json.num(b, "deviceId", 0), b);
            out.remove("username");
            return Response.json(out);
        }
    }

    private static List<Map<String, Object>> activeBody(Request q) throws IOException {
        Object v = Json.parse(q.bodyText());
        if (!(v instanceof List<?> l)) {
            throw new IllegalArgumentException("expected a JSON list of groups");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : l) {
            if (o instanceof Map<?, ?>) {
                out.add(Json.parseObject(Json.write(o)));
            }
        }
        return out;
    }

    /** Switches groups on or off for a user and updates their connected devices. */
    private Response setActive(Request q, String user, List<Map<String, Object>> body) {
        Directory.User u = api.server.directory.user(user);
        if (u == null) {
            return Response.empty(200);
        }
        Map<String, Boolean> changes = new LinkedHashMap<>();
        for (Map<String, Object> g : body) {
            String name = Json.str(g, "name", "");
            String dir = Json.str(g, "direction", "").toUpperCase(Locale.ROOT);
            if (!dir.equals("IN") && !dir.equals("OUT")) {
                return Response.json(400, Json.map("error", "direction must be IN or OUT"));
            }
            boolean member = dir.equals("IN") ? u.inGroups().contains(name) : u.outGroups().contains(name);
            if (!member) {
                return Response.json(403, Json.map("error", user + " is not in group " + name));
            }
            changes.put(name + "|" + dir, Json.bool(g, "active", true));
        }
        api.server.directory.setActive(u.name(), changes);
        LOG.info("group selection changed for " + u.name() + " by " + Api.who(q).name());
        return Response.empty(200);
    }

    private Response activeBits(Request q) throws IOException {
        Object v = Json.parse(q.bodyText());
        if (!(v instanceof List<?> l)) {
            return Response.json(400, Json.map("error", "expected a JSON list of group bit positions"));
        }
        List<Long> bits = new ArrayList<>();
        for (Object o : l) {
            if (o instanceof Number n) {
                bits.add(n.longValue());
            }
        }
        Identity id = Api.who(q);
        Directory.User u = api.server.directory.user(id.name());
        if (u == null) {
            return Response.empty(200);
        }
        List<String> names = api.server.directory.groupNames();
        List<Map<String, Object>> body = new ArrayList<>();
        for (String g : u.inGroups()) {
            body.add(Json.map("name", g, "direction", "IN", "active", bits.contains((long) names.indexOf(g))));
        }
        for (String g : u.outGroups()) {
            body.add(Json.map("name", g, "direction", "OUT", "active", bits.contains((long) names.indexOf(g))));
        }
        return setActive(q, u.name(), body);
    }

    private Response caDownload(Request q) throws Exception {
        if (!Json.bool(api.server.federation.config.snapshot(), "caDownload", false)) {
            return Response.apiResult("error", "CA download is disabled");
        }
        String pem = org.jtak.pki.CertAuthority.pem(api.server.ca.cert());
        return Response.bytes(200, "application/x-pem-file", pem.getBytes(StandardCharsets.US_ASCII))
                .attachment(safeName(api.config().name) + "-ca.pem");
    }

    private Response subscriptionAdd(Request q) throws IOException {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        int port;
        try {
            port = Integer.parseInt(Json.str(m, "subport", String.valueOf(Json.num(m, "subport", 0))).strip());
        } catch (NumberFormatException e) {
            port = 0;
        }
        String xpath = Json.str(m, "xpath", "").strip();
        if (!xpath.isEmpty() && !xpath.equals("*")) {
            return Response.json(400, Json.map("error", "xpath subscriptions are not supported; use groups instead"));
        }
        String uid = Json.str(m, "uid", "").strip();
        String proto = Json.str(m, "protocol", "tcp");
        String host = Json.str(m, "subaddr", "");
        String err = api.server.subscriptions.add(uid, proto, host, port, list(Json.str(m, "filterGroups", "")));
        if (err != null) {
            return Response.json(err.contains("already") ? 409 : 400, Json.map("error", err));
        }
        return Response.json(201, Json.map("version", "3", "type", "SubscriptionInfo", "data",
                Json.map("uid", uid, "clientUid", uid, "to", proto + ":" + host + ":" + port, "protocol", proto,
                        "groups", list(Json.str(m, "filterGroups", "")))));
    }

    private Response subscriptionOne(Request q) {
        Client c = client(q.param("uid"));
        Identity id = Api.who(q);
        if (c == null
                || !(id.admin()
                        || c.identity().canReach(id)
                        || c.identity().name().equalsIgnoreCase(id.name()))) {
            return Response.json(404, Json.map("version", "3", "type", "SubscriptionInfo", "data", null));
        }
        long ago = System.currentTimeMillis() - c.lastSeen.toEpochMilli();
        return Response.apiResult("SubscriptionInfo", Json.map("dn", "", "callsign", c.callsign, "clientUid", c.uid,
                "lastReportMillisecondsAgo", ago, "takClient", !c.takv.isEmpty(), "username", c.identity().name(),
                "protocol", c.kind, "xpath", "", "subscriptionUid", c.id, "team", c.team, "role", c.role,
                "takv", c.takv, "groups", new ArrayList<>(c.identity().outGroups()), "incognito", c.incognito,
                "handlerType", c.kind, "ipAddress", id.admin() ? c.remote : ""));
    }

    private Response filterPut(Request q) throws IOException {
        Client c = client(q.param("uid"));
        if (c == null) {
            return Response.json(404, Json.map("error", "no connected client with that uid"));
        }
        Xml n;
        try {
            n = Xml.parse(q.body(64 << 10));
        } catch (RuntimeException e) {
            return Response.json(400, Json.map("error", "expected a filter XML document"));
        }
        Xml gf = n.name.equals("geospatialFilter") ? n : n.child("geospatialFilter");
        if (gf == null) {
            return Response.json(400, Json.map("error", "the filter has no geospatialFilter"));
        }
        List<Client.Box> boxes = new ArrayList<>();
        for (Xml b : gf.all("boundingBox")) {
            try {
                boxes.add(new Client.Box(Double.parseDouble(b.attr("minLatitude")), Double.parseDouble(b.attr("minLongitude")),
                        Double.parseDouble(b.attr("maxLatitude")), Double.parseDouble(b.attr("maxLongitude"))));
            } catch (NumberFormatException e) {
                return Response.json(400, Json.map("error", "a boundingBox has a value that is not a number"));
            }
        }
        if (boxes.isEmpty()) {
            return Response.json(400, Json.map("error", "the filter has no boundingBox"));
        }
        c.geoFilter = boxes;
        return Response.empty(200);
    }
}
