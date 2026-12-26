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
import org.jtak.util.Failures;
import org.jtak.util.Geo;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.jtak.util.MemoryBudget;
import org.jtak.util.Numbers;
import org.jtak.util.Xml;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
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
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.USER;

/** Older TAK Server servlets and the smaller Marti endpoints such as KML, CoT queries and client logs. */
final class LegacyRoutes {
    private static final int MAX_KML_POINTS = 100_000;
    private static final int MAX_QUERY_ROWS = 100_000;
    private static final int DEFAULT_QUERY_ROWS = 10_000;
    // A send job stops after an hour, and replay waits at most ten minutes between two events.
    private static final Duration MAX_SEND_TIME = Duration.ofHours(1);
    private static final long MAX_REPLAY_GAP_MS = Duration.ofMinutes(10).toMillis();
    private static final int SEND_READ_TIMEOUT_MS = 30_000;
    private static final int SEND_CONNECT_TIMEOUT_MS = 10_000;

    private static final int MAX_SAVED_SEARCHES = 200;
    private static final int COPY_BUFFER_BYTES = 8192;
    private static final Logger LOG = Logger.getLogger(LegacyRoutes.class.getName());
    private static final String KML = "application/vnd.google-earth.kml+xml";
    private static final int MAX_CLIENT_LOGS = 5000;
    private static final int MAX_UNPACKED_LOG_BYTES = 64 << 20;
    // A zip starts with four bytes, of which the first two are the letters PK.
    private static final int ZIP_MARK_BYTES = 4;

    private final Api api;
    private final Collection clientLogs;
    private final Collection signal;
    private final Path logDir;
    private final Map<String, Map<String, Object>> searches = new ConcurrentHashMap<>();

    LegacyRoutes(Api api) {
        this.api = api;
        clientLogs = api.server.store("client-logs.jsonl");
        signal = api.server.store("signal-prekeys.jsonl");
        logDir = api.server.dataDir.resolve("client-logs");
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

        r.add("PUT", "/Marti/api/groups/active", USER, q -> setActive(q, Api.who(q), activeBody(q)));
        r.add("PUT", "/Marti/api/groups/activebits", USER, this::activeBits);
        r.add("PUT", "/Marti/api/groups/activeForce", ADMIN, q -> {
            String name = q.query("username", "");
            Directory.User u = api.server.directory.user(name);
            Identity user = u == null ? api.server.directory.signedIn(name, "") : api.server.directory.identity(u, "");
            return user == null ? Response.json(404, Json.map("error", "no such user")) : setActive(q, user, activeBody(q));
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
        String base = api.baseUrl(q);
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><kml xmlns=\"http://www.opengis.net/kml/2.2\"><Document><name>")
                .append(Xml.escape(api.config().name)).append(" latest</name>");
        List<Message> msgs = new ArrayList<>(api.server.broker.latest());
        msgs.sort(Comparator.comparing(m -> m.event.uid));
        for (Message m : msgs) {
            CotEvent e = m.event;
            if (!m.visibleTo(id)
                    || secago > 0 && e.time.isBefore(org.jtak.util.Times.secondsBefore(now, secago))
                    || !types.isEmpty() && !typeMatches(e.type, types) || e.lat == 0 && e.lon == 0
                    || !Geo.isOnGlobe(e.lat, e.lon)) {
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
                        && Api.mayReadRecord(id, rec), MAX_KML_POINTS, q.memory());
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

    private static double areaNumber(Map<String, String> p, String name) {
        try {
            return Numbers.decimal(p.getOrDefault(name, ""));
        } catch (IllegalArgumentException e) {
            throw new HttpException(400, name + " must be a number");
        }
    }

    // The area a search form asks for, or null when it names none.
    private static Predicate<CotEvent> searchArea(Map<String, String> p) {
        String area = p.getOrDefault("searchArea", "").toLowerCase(Locale.ROOT);
        if (area.equals("rectangle")) {
            double top = areaNumber(p, "rectangleTop");
            double bottom = areaNumber(p, "rectangleBottom");
            double left = areaNumber(p, "rectangleLeft");
            double right = areaNumber(p, "rectangleRight");
            Predicate<CotEvent> isBetweenSides = left <= right
                    ? e -> e.lon >= left && e.lon <= right : e -> e.lon >= left || e.lon <= right;
            return isBetweenSides.and(e -> e.lat <= top && e.lat >= bottom);
        }
        if (area.equals("circle")) {
            Geo.Position center = new Geo.Position(areaNumber(p, "centerLatitude"), areaNumber(p, "centerLongitude"));
            double radius = areaNumber(p, "radius");
            return e -> Geo.distanceMeters(new Geo.Position(e.lat, e.lon), center) <= radius;
        }
        return null;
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
        try {
            api.config().checkPlain("the connection to " + proto + "://" + host + ":" + port);
        } catch (IOException e) {
            return Response.text(400, e.getMessage());
        }
        Instant now = Instant.now();
        Instant start = time(p.getOrDefault("minimumStartTime", ""), api.config().historyStart(now));
        Instant end = time(p.getOrDefault("maximumStartTime", ""), now);
        int limit = (int) num(p, "maximumResults");
        if (limit <= 0 || limit > MAX_QUERY_ROWS) {
            limit = DEFAULT_QUERY_ROWS;
        }
        String uid = p.getOrDefault("uid", "");
        List<String> types = list(p.getOrDefault("cotType", ""));
        Predicate<CotEvent> inArea = searchArea(p);
        Predicate<Map<String, Object>> wanted = rec -> (uid.isEmpty() || uid.equals(Json.str(rec, "uid", "")))
                && (types.isEmpty() || typeMatches(Json.str(rec, "type", ""), types))
                && (inArea == null || inArea.test(CotEvent.parse(Json.str(rec, "xml", ""))));
        History history = api.server.history;
        AtomicReference<Thread> sender = new AtomicReference<>();
        MemoryBudget.Holding memory = MemoryBudget.SERVER.holding(() -> Optional.ofNullable(sender.get()).ifPresent(Thread::interrupt));
        List<History.Entry> hits;
        try {
            MemoryBudget.Room room = Request.orBusy(memory);
            hits = "true".equals(p.get("latestByUid"))
                    ? history.searchNewest(start, end, wanted, limit, room) : history.search(start, end, wanted, limit, room);
        } catch (IOException | RuntimeException e) {
            memory.close();
            throw e;
        }
        Iterable<CotEvent> events = byTime(hits);
        String searchId = CotEvent.newUid();
        Map<String, Object> s = new ConcurrentHashMap<>(Json.map("id", searchId, "status", "SUBMITTED", "message", "",
                "count", hits.size(), "bytesSent", 0L, "timestamp", now.toString(), "active", true,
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
        Delivery to = new Delivery(proto, host, fport, replay, speed);
        Thread sending = Thread.ofVirtual().name("cot-query-" + searchId).unstarted(Interruptible.loop(() -> {
            try (memory) {
                deliver(s, to, events, MAX_SEND_TIME);
            }
        }));
        sender.set(sending);
        sending.start();
        LOG.info("CoT query " + searchId + " sends " + hits.size() + " events to " + s.get("target") + " for " + Api.who(q).name());
        return Response.ok(searchId);
    }

    // The events in the order of their own times, each parsed when its turn comes.
    private static Iterable<CotEvent> byTime(List<History.Entry> hits) {
        Instant[] times = hits.stream().map(hit -> hit.event().time).toArray(Instant[]::new);
        int[] order = IntStream.range(0, times.length).boxed().sorted(Comparator.comparing(index -> times[index])).mapToInt(index -> index).toArray();
        return () -> Arrays.stream(order).mapToObj(index -> hits.get(index).event()).iterator();
    }

    /** Where stored events go, and whether they are sent with the pauses they came with, divided by the speed. */
    record Delivery(String proto, String host, int port, boolean isReplay, double speed) {
    }

    /** Sends the events and keeps the state of the search up to date, giving up after the time limit. */
    static void deliver(Map<String, Object> s, Delivery to, Iterable<CotEvent> events, Duration limit) throws InterruptedException {
        Instant deadline = Instant.now().plus(limit);
        try (Closeable conn = to.proto().equals("udp") ? new DatagramSocket() : new Socket()) {
            OutputStream out = null;
            InetSocketAddress address = new InetSocketAddress(to.host(), to.port());
            if (conn instanceof Socket sock) {
                sock.connect(address, SEND_CONNECT_TIMEOUT_MS);
                sock.setSoTimeout(SEND_READ_TIMEOUT_MS);
                out = sock.getOutputStream();
            }
            s.put("status", to.isReplay() ? "REPLAYING" : "SENDING");
            Instant prev = null;
            for (CotEvent e : events) {
                if (to.isReplay() && prev != null) {
                    long gap = (long) (Duration.between(prev, e.time).toMillis() / to.speed());
                    Thread.sleep(Math.clamp(gap, 0, MAX_REPLAY_GAP_MS));
                }
                if (Instant.now().isAfter(deadline)) {
                    throw new IOException("the query took longer than " + limit.toMinutes() + " minutes; ask for fewer events or a higher replay speed");
                }
                prev = e.time;
                byte[] b = e.toBytes();
                if (out != null) {
                    out.write(b);
                    out.flush();
                } else {
                    ((DatagramSocket) conn).send(new DatagramPacket(b, b.length, address));
                }
                s.put("bytesSent", Json.num(s, "bytesSent", 0) + b.length);
            }
            s.put("status", "DONE");
        } catch (InterruptedException e) {
            s.put("status", "ERROR");
            s.put("message", "stopped because the server closed or needed the memory; ask for fewer events");
            throw e;
        } catch (IOException | RuntimeException e) {
            s.put("status", "ERROR");
            s.put("message", Failures.reason(e));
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
        Map<String, String> form = params(q);
        String action = form.getOrDefault("action", form.getOrDefault("op", "")).toLowerCase(Locale.ROOT);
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
        if (m != null && m.visibleTo(id)) {
            e = m.event;
        } else {
            History.Entry h = api.server.history.latest(uid);
            if (h != null && Api.mayRead(id, h)) {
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
        long next = clientLogs.keys().stream().mapToLong(Long::parseLong).max().orElse(0) + 1;
        Files.createDirectories(logDir);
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
        Request.parseQuery(q.rawQuery).forEach((k, v) -> p.put(k, v.getFirst()));
        if (p.getOrDefault("uid", "").isEmpty()) {
            return Response.text(400, "uid is required");
        }
        Map<String, byte[]> files = unpackLogs(body, q.memory());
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

    private static boolean isZip(byte[] data) {
        return data.length > ZIP_MARK_BYTES && data[0] == 'P' && data[1] == 'K';
    }

    // The zip some devices send as base64 text, or the upload as it came when it holds none.
    private static byte[] withoutBase64(byte[] body) {
        String text = new String(body, StandardCharsets.US_ASCII).strip();
        try {
            byte[] decoded = Base64.getMimeDecoder().decode(text.replace('-', '+').replace('_', '/'));
            return isZip(decoded) ? decoded : body;
        } catch (IllegalArgumentException e) {
            return body;
        }
    }

    private static Map<String, byte[]> unpackLogs(byte[] body, MemoryBudget.Room room) throws IOException {
        byte[] data = isZip(body) ? body : withoutBase64(body);
        Map<String, byte[]> out = isZip(data) ? filesIn(data, room) : new LinkedHashMap<>();
        if (out.isEmpty() && data.length > 0) {
            out.put("log-" + Instant.now().toString().replace(':', '-') + ".txt", data);
        }
        return out;
    }

    // The files in a zip of logs, or none when it is damaged.
    private static Map<String, byte[]> filesIn(byte[] data, MemoryBudget.Room room) throws IOException {
        Map<String, byte[]> out = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        long unpacked = 0;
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
                room.resize(unpacked);
                out.put(Packages.freeName(safeName(ze.getName()), names), b.toByteArray());
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "kept device logs as they came, because their zip is damaged", e);
            return new LinkedHashMap<>();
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
            return Response.file(f, "text/plain; charset=utf-8")
                    .attachment(Json.str(list.getFirst(), "filename", "log.txt"));
        }
        List<Packages.Entry> logs = new ArrayList<>();
        for (Map<String, Object> l : list) {
            Path f = logDir.resolve(Json.num(l, "id", 0) + ".log");
            if (Files.exists(f)) {
                String who = Json.str(l, "callsign", "").isEmpty() ? Json.str(l, "uid", "") : Json.str(l, "callsign", "");
                logs.add(new Packages.Entry(Json.num(l, "id", 0) + "_" + safeName(who) + "_" + Json.str(l, "filename", "log.txt"), f));
            }
        }
        return Response.written("application/zip", out -> Packages.writeZip(logs, out)).attachment("logs_" + Instant.now().toString().replace(':', '-') + ".zip");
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

    /** Switches groups on or off for a person and updates their connected devices. */
    private Response setActive(Request q, Identity user, List<Map<String, Object>> body) {
        if (user.anonymous()) {
            return Response.empty(200);
        }
        Map<String, Boolean> changes = new LinkedHashMap<>();
        for (Map<String, Object> g : body) {
            String name = Json.str(g, "name", "");
            String dir = Json.str(g, "direction", "").toUpperCase(Locale.ROOT);
            if (!dir.equals("IN") && !dir.equals("OUT")) {
                return Response.json(400, Json.map("error", "direction must be IN or OUT"));
            }
            if (!user.memberships(dir).contains(name)) {
                return Response.json(403, Json.map("error", user.name() + " is not in group " + name));
            }
            changes.put(name + "|" + dir, Json.bool(g, "active", true));
        }
        api.server.directory.setActive(user.name(), changes);
        LOG.info("group selection changed for " + user.name() + " by " + Api.who(q).name());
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
        List<String> names = api.server.directory.groupNames();
        List<Map<String, Object>> body = new ArrayList<>();
        for (String direction : List.of("IN", "OUT")) {
            for (String g : id.memberships(direction)) {
                body.add(Json.map("name", g, "direction", direction, "active", bits.contains((long) names.indexOf(g))));
            }
        }
        return setActive(q, id, body);
    }

    private Response caDownload(Request q) throws Exception {
        if (!Json.bool(api.server.federation.config.snapshot(), "caDownload", false)) {
            return Response.apiResult("error", "CA download is disabled");
        }
        String pem = org.jtak.pki.Pem.certificate(api.server.ca.cert());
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
        Client.AreaFilter filter;
        try {
            filter = Client.AreaFilter.read(gf);
        } catch (IllegalArgumentException e) {
            return Response.json(400, Json.map("error", e.getMessage()));
        }
        if (filter.boxes().isEmpty()) {
            return Response.json(400, Json.map("error", "the filter has no boundingBox"));
        }
        c.geoFilter = filter;
        return Response.empty(200);
    }
}
