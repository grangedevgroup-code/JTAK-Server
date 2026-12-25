package org.jtak.api;

import org.jtak.AdminRequests;
import org.jtak.Config;
import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.DataFolderLock;
import org.jtak.store.History;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.PUBLIC;
import static org.jtak.api.Api.SIGNED_IN;
import static org.jtak.api.Api.USER;

/** CoT search and export, retention, LDAP testing, backups, API tokens and metrics. */
final class OpsRoutes {
    // Event searches cover at most a month and return 1000 rows unless asked for more, up to 20000.
    private static final java.time.Duration MAX_SEARCH_RANGE = java.time.Duration.ofDays(31);
    private static final int DEFAULT_SEARCH_ROWS = 1000;
    private static final int MAX_SEARCH_ROWS = 20000;
    private static final int MAX_TOKEN_NAME_CHARS = 80;
    // API tokens last 90 days unless asked otherwise, up to ten years, where 0 means never expire.
    private static final int DEFAULT_TOKEN_DAYS = 90;
    private static final int MAX_TOKEN_DAYS = 3650;
    private final Api api;

    OpsRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("GET", "/api/cot/search", SIGNED_IN, this::search);
        r.add("GET", "/api/cot/export", SIGNED_IN, this::export);
        r.add("GET", "/Marti/KmlMasterSA", USER, this::kmlMasterSa);
        r.add("POST", "/Marti/KmlMasterSA", USER, this::kmlMasterSa);
        r.add("POST", "/api/retention/run", ADMIN, q -> Response.json(api.server.runRetention()));
        r.add("POST", "/api/ldap/test", ADMIN, this::ldapTest);
        r.add("GET", "/api/backup", ADMIN, this::backup);
        r.add("GET", "/api/tokens", SIGNED_IN, q -> {
            Identity id = Api.who(q);
            boolean all = id.admin() && "1".equals(q.query("all"));
            return Response.json(api.server.tokens.list(all ? null : id.name()));
        });
        r.add("POST", "/api/tokens", Api.FULL_SIGN_IN, this::createToken);
        r.add("DELETE", "/api/tokens/{id}", SIGNED_IN, this::deleteToken);
        r.add("GET", "/metrics", PUBLIC, this::prometheus);
        r.add("GET", "/api/jobs", ADMIN, q -> Response.json(api.server.backgroundJobs.views()));
        r.add("POST", "/api/jobs/{id}/{action}", ADMIN, q -> {
            try {
                return api.server.backgroundJobs.act(q.param("id"), q.param("action")) ? Response.empty(204)
                        : Response.json(404, Json.map("error", "no such job"));
            } catch (IllegalArgumentException e) {
                return Response.json(400, Json.map("error", e.getMessage()));
            }
        });
        r.add("GET", "/api/metrics", ADMIN, q -> Response.json(Json.map("now", api.server.metrics.now(),
                "series", api.server.metrics.series())));
    }

    private Response prometheus(Request q) {
        Config c = api.config();
        if (!c.metricsEnabled) {
            return Response.text(404, "not found");
        }
        String auth = q.header("authorization");
        boolean tokenOk = !c.metricsToken.isEmpty() && auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)
                && java.security.MessageDigest.isEqual(auth.substring(7).strip().getBytes(StandardCharsets.UTF_8),
                c.metricsToken.getBytes(StandardCharsets.UTF_8));
        if (!tokenOk) {
            Response denied = api.guard(q, ADMIN);
            if (denied != null) {
                return denied.status == 403 ? denied
                        : Response.text(401, "use the metrics token or an administrator account")
                                .header("WWW-Authenticate", "Basic realm=\"JTAK Server metrics\"");
            }
        }
        return Response.bytes(200, "text/plain; version=0.0.4; charset=utf-8",
                prometheusText().getBytes(StandardCharsets.UTF_8));
    }

    /** Writes Prometheus text-format samples, with HELP and TYPE once per metric name. */
    private static final class Prom {
        final StringBuilder b = new StringBuilder();
        final java.util.Set<String> seen = new java.util.HashSet<>();
        final List<org.jtak.core.CloudWatch.Sample> samples = new ArrayList<>();

        void metric(String name, String kind, String help, double value, String... labels) {
            samples.add(new org.jtak.core.CloudWatch.Sample(name, kind, value, List.of(labels)));
            if (seen.add(name)) {
                b.append("# HELP ").append(name).append(' ').append(help).append("\n# TYPE ").append(name).append(' ')
                        .append(kind).append('\n');
            }
            b.append(name);
            if (labels.length > 0) {
                b.append('{');
                for (int i = 0; i + 1 < labels.length; i += 2) {
                    if (i > 0) {
                        b.append(',');
                    }
                    b.append(labels[i]).append("=\"").append(labels[i + 1].replace("\\", "\\\\")
                            .replace("\n", "\\n").replace("\"", "\\\"")).append('"');
                }
                b.append('}');
            }
            b.append(' ').append(value == Math.rint(value) && Math.abs(value) < 1e15 ? Long.toString((long) value)
                    : Double.toString(value)).append('\n');
        }
    }

    String prometheusText() {
        return prom().b.toString();
    }

    /** The same measurements as the Prometheus page, as structured samples. */
    List<org.jtak.core.CloudWatch.Sample> samples() {
        return prom().samples;
    }

    private Prom prom() {
        Prom p = new Prom();
        String pre = "jtak_";
        org.jtak.Server s = api.server;
        p.metric(pre + "info", "gauge", "Version information.", 1, "version", s.version, "java", Runtime.version().toString());
        p.metric(pre + "uptime_seconds", "gauge", "Seconds since the server started.",
                Duration.between(s.started(), Instant.now()).toMillis() / 1000.0);
        java.util.Map<String, Integer> kinds = new java.util.TreeMap<>();
        long drops = 0;
        for (org.jtak.core.Client cl : s.broker.clients()) {
            kinds.merge(cl.kind, 1, Integer::sum);
            drops += cl.dropped.get();
        }
        if (kinds.isEmpty()) {
            p.metric(pre + "clients", "gauge", "Connected clients by connection type.", 0, "kind", "tcp");
        }
        for (java.util.Map.Entry<String, Integer> e : kinds.entrySet()) {
            p.metric(pre + "clients", "gauge", "Connected clients by connection type.", e.getValue(), "kind", e.getKey());
        }
        p.metric(pre + "messages_routed_total", "counter", "CoT messages routed to clients.", s.broker.routedCount());
        p.metric(pre + "client_queue_drops", "gauge", "Messages dropped because a client's send queue was full.", drops);
        p.metric(pre + "cached_items", "gauge", "Latest positions kept for replay to new clients.", s.broker.latest().size());
        p.metric(pre + "emergencies_active", "gauge", "Active emergency alerts.", s.broker.repeating().size());
        p.metric(pre + "missions", "gauge", "Missions.", s.missions.all().size());
        p.metric(pre + "files", "gauge", "Stored files and data packages.", s.files.all().size());
        p.metric(pre + "users", "gauge", "User accounts.", s.directory.userCount());
        Runtime rt = Runtime.getRuntime();
        p.metric("jvm_memory_heap_used_bytes", "gauge", "Heap memory in use.", rt.totalMemory() - rt.freeMemory());
        p.metric("jvm_memory_heap_max_bytes", "gauge", "Largest heap the JVM may use.", rt.maxMemory());
        p.metric("jvm_threads_live", "gauge", "Live threads.", Thread.activeCount());
        long gcCount = 0;
        long gcMillis = 0;
        for (java.lang.management.GarbageCollectorMXBean gc :
                java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            gcCount += Math.max(0, gc.getCollectionCount());
            gcMillis += Math.max(0, gc.getCollectionTime());
        }
        p.metric("jvm_gc_collections_total", "counter", "Completed garbage collections.", gcCount);
        p.metric("jvm_gc_seconds_total", "counter", "Time spent in garbage collection.", gcMillis / 1000.0);
        if (java.lang.management.ManagementFactory.getOperatingSystemMXBean()
                instanceof com.sun.management.OperatingSystemMXBean os) {
            p.metric("process_cpu_seconds_total", "counter", "Total user and system CPU time spent in seconds.",
                    os.getProcessCpuTime() / 1e9);
            p.metric(pre + "system_memory_total_bytes", "gauge", "Total system memory.", os.getTotalMemorySize());
            p.metric(pre + "system_memory_free_bytes", "gauge", "Free system memory.", os.getFreeMemorySize());
        }
        double load = java.lang.management.ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
        if (load >= 0) {
            p.metric(pre + "system_load1", "gauge", "One minute load average.", load);
        }
        java.io.File d = s.dataDir.toFile();
        p.metric(pre + "data_disk_total_bytes", "gauge", "Size of the disk holding the data folder.", d.getTotalSpace());
        p.metric(pre + "data_disk_free_bytes", "gauge", "Free space on the disk holding the data folder.", d.getUsableSpace());
        return p;
    }

    private record Query(Instant from, Instant to, String type, String uid, String callsign, int limit) {
    }

    private static Query query(Request q) {
        Instant to = MartiRoutes.parseTime(q.query("to"), Instant.now());
        Instant from = MartiRoutes.parseTime(q.query("from"), to.minus(Duration.ofHours(24)));
        if (from.isBefore(to.minus(MAX_SEARCH_RANGE))) {
            from = to.minus(MAX_SEARCH_RANGE);
        }
        int limit =
                (int)
                        Math.max(
                                1,
                                Math.min(
                                        MAX_SEARCH_ROWS,
                                        MartiRoutes.parseLong(
                                                q.query("limit"), DEFAULT_SEARCH_ROWS)));
        return new Query(from, to, q.query("type", "").strip(), q.query("uid", "").strip(),
                q.query("callsign", "").strip().toLowerCase(Locale.ROOT), limit);
    }

    private List<History.Entry> find(Request q, Query s) throws IOException {
        Identity id = Api.who(q);
        Predicate<Map<String, Object>> f = rec -> (s.type.isEmpty() || Json.str(rec, "type", "").startsWith(s.type))
                && (s.uid.isEmpty() || Json.str(rec, "uid", "").equals(s.uid))
                && Api.mayReadRecord(id, rec)
                && (s.callsign.isEmpty() || hasCallsign(rec, s.callsign));
        return api.server.history.search(s.from, s.to, f, s.limit);
    }

    private static boolean hasCallsign(Map<String, Object> rec, String wanted) {
        return CotEvent.parse(Json.str(rec, "xml", "")).callsign().toLowerCase(Locale.ROOT).contains(wanted);
    }

    private Response search(Request q) throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (History.Entry e : find(q, query(q))) {
            CotEvent ev = e.event();
            out.add(Json.map("uid", ev.uid, "type", ev.type, "callsign", ev.callsign(), "time", ev.time.toString(),
                    "received", e.received().toString(), "lat", ev.lat, "lon", ev.lon, "how", ev.how,
                    "groups", new ArrayList<>(e.groups())));
        }
        return Response.json(out);
    }

    private Response export(Request q) throws IOException {
        String format = q.query("format", "kml").toLowerCase(Locale.ROOT);
        List<History.Entry> hits = find(q, query(q));
        String stamp = LocalDate.now(ZoneOffset.UTC).toString();
        return switch (format) {
            case "xml" -> {
                StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<events>\n");
                for (History.Entry e : hits) {
                    b.append(e.event().toXmlString()).append('\n');
                }
                b.append("</events>\n");
                yield Response.bytes(200, "application/xml", b.toString().getBytes(StandardCharsets.UTF_8))
                        .attachment("cot-" + stamp + ".xml");
            }
            case "csv" -> {
                StringBuilder b = new StringBuilder("time,uid,callsign,type,lat,lon,hae\n");
                for (History.Entry e : hits) {
                    CotEvent ev = e.event();
                    b.append(ev.time).append(',').append(csv(ev.uid)).append(',').append(csv(ev.callsign()))
                            .append(',').append(csv(ev.type)).append(',').append(ev.lat).append(',').append(ev.lon)
                            .append(',').append(ev.hae == CotEvent.UNKNOWN ? "" : Double.toString(ev.hae)).append('\n');
                }
                yield Response.bytes(200, "text/csv; charset=utf-8", b.toString().getBytes(StandardCharsets.UTF_8))
                        .attachment("cot-" + stamp + ".csv");
            }
            case "kml" -> Response.bytes(200, "application/vnd.google-earth.kml+xml",
                    tracksKml(hits).getBytes(StandardCharsets.UTF_8)).attachment("tracks-" + stamp + ".kml");
            default -> Response.text(400, "formats are kml, xml and csv");
        };
    }

    private static String csv(String s) {
        if (s == null) {
            return "";
        }
        String v = s.replace("\"", "\"\"");
        if (!v.isEmpty() && "=+-@\t\r".indexOf(v.charAt(0)) >= 0) {
            v = "'" + v;
        }
        return v.contains(",") || v.contains("\"") || v.contains("\n") ? "\"" + v + "\"" : v;
    }

    static String tracksKml(List<History.Entry> hits) {
        Map<String, List<CotEvent>> byUid = new java.util.LinkedHashMap<>();
        for (History.Entry e : hits) {
            CotEvent ev = e.event();
            if (org.jtak.util.Geo.isLatitude(ev.lat) && !(ev.lat == 0 && ev.lon == 0)) {
                byUid.computeIfAbsent(ev.uid, k -> new ArrayList<>()).add(ev);
            }
        }
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<kml xmlns=\"http://www.opengis.net/kml/2.2\" xmlns:gx=\"http://www.google.com/kml/ext/2.2\">\n"
                + "<Document><name>JTAK tracks</name>\n");
        for (List<CotEvent> list : byUid.values()) {
            CotEvent last = list.getLast();
            b.append("<Placemark><name>").append(Xml.escape(last.callsign().isEmpty() ? last.uid : last.callsign()))
                    .append("</name><gx:Track>");
            for (CotEvent ev : list) {
                b.append("<when>").append(ev.time).append("</when>");
            }
            for (CotEvent ev : list) {
                b.append("<gx:coord>").append(ev.lon).append(' ').append(ev.lat).append(' ')
                        .append(ev.hae == CotEvent.UNKNOWN ? 0 : ev.hae).append("</gx:coord>");
            }
            b.append("</gx:Track></Placemark>\n");
        }
        return b.append("</Document></kml>\n").toString();
    }

    private Response kmlMasterSa(Request q) {
        Identity id = Api.who(q);
        long secago = Math.max(1, MartiRoutes.parseLong(q.query("secago"), 60));
        Instant since = Instant.now().minusSeconds(secago);
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<kml xmlns=\"http://www.opengis.net/kml/2.2\"><Document><name>JTAK positions</name>\n");
        for (History.Entry e : api.server.history.latestAll()) {
            CotEvent ev = e.event();
            if (ev.time.isBefore(since) || !Api.mayRead(id, e)
                    || !org.jtak.util.Geo.isLatitude(ev.lat) || !org.jtak.core.Broker.isSa(ev)) {
                continue;
            }
            b.append("<Placemark><name>").append(Xml.escape(ev.callsign().isEmpty() ? ev.uid : ev.callsign()))
                    .append("</name><description>").append(Xml.escape(ev.type + " " + ev.time))
                    .append("</description><Point><coordinates>").append(ev.lon).append(',').append(ev.lat)
                    .append(',').append(ev.hae == CotEvent.UNKNOWN ? 0 : ev.hae)
                    .append("</coordinates></Point></Placemark>\n");
        }
        b.append("</Document></kml>\n");
        return Response.bytes(200, "application/vnd.google-earth.kml+xml", b.toString().getBytes(StandardCharsets.UTF_8));
    }

    private Response ldapTest(Request q) throws Exception {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        org.jtak.auth.Ldap ldap = api.server.directory.ldap();
        if (!ldap.enabled()) {
            return Response.json(Json.map("ok", false, "message", "LDAP is not set up. Fill in a server address first."));
        }
        String user = Json.str(m, "username", "");
        String pass = Json.str(m, "password", "");
        String problem = ldap.problem();
        if (!problem.isEmpty()) {
            return Response.json(Json.map("ok", false, "message", "Could not use the LDAP server: " + problem));
        }
        Identity id = pass.isEmpty() ? ldap.lookup(user) : ldap.authenticate(user, pass);
        if (id == null) {
            return Response.json(Json.map("ok", false, "message",
                    pass.isEmpty() ? "No such user in the directory." : "The directory refused that user name and password."));
        }
        return Response.json(Json.map("ok", true, "message", "Found " + id.name(), "admin", id.admin(),
                "groups", new ArrayList<>(id.allGroups())));
    }

    private Response backup(Request q) {
        boolean withFiles = "1".equals(q.query("files"));
        Path data = api.server.dataDir;
        Response r = new Response(200).type("application/zip")
                .attachment("jtak-backup-" + LocalDate.now(ZoneOffset.UTC) + ".zip");
        r.writer = out -> writeBackup(data, withFiles, out);
        return r;
    }

    // True for cached tiles, unfinished writes, the running server's own state and, when asked, file contents.
    private static boolean leftOutOfBackup(String rel, boolean withFiles) {
        boolean runtimeState = rel.equals(DataFolderLock.FILE_NAME) || rel.startsWith(AdminRequests.FOLDER + "/");
        boolean blob = !withFiles && rel.startsWith("files/blobs/");
        return runtimeState || blob || rel.startsWith("tiles/") || rel.endsWith(".tmp");
    }

    private static void writeBackup(Path data, boolean withFiles, OutputStream raw) throws IOException {
        ZipOutputStream zip = new ZipOutputStream(raw);
        List<Path> paths;
        try (Stream<Path> s = Files.walk(data)) {
            paths = s.filter(Files::isRegularFile).toList();
        }
        for (Path p : paths) {
            String rel = data.relativize(p).toString().replace('\\', '/');
            if (leftOutOfBackup(rel, withFiles)) {
                continue;
            }
            zip.putNextEntry(new ZipEntry(rel));
            try {
                Files.copy(p, zip);
            } catch (java.nio.file.NoSuchFileException e) {
                // A file deleted while the backup runs is left out of it.
                continue;
            } finally {
                zip.closeEntry();
            }
        }
        zip.finish();
    }

    private Response createToken(Request q) throws Exception {
        Identity id = Api.who(q);
        if (!"session".equals(q.attrs.get("via")) && !"basic".equals(q.attrs.get("via"))) {
            return Response.text(403, "sign in with a password to create tokens");
        }
        Map<String, Object> m = Json.parseObject(q.bodyText());
        String name = Json.str(m, "name", "").strip();
        if (name.isEmpty() || name.length() > MAX_TOKEN_NAME_CHARS) {
            return Response.text(400, "give the token a name of up to 80 characters");
        }
        if (api.server.directory.user(id.name()) == null) {
            return Response.text(400, "tokens need an account stored on this server");
        }
        int days = (int) Math.max(0, Math.min(MAX_TOKEN_DAYS, Json.num(m, "days", DEFAULT_TOKEN_DAYS)));
        org.jtak.auth.Tokens.Created c = api.server.tokens.create(id.name(), name, days);
        Map<String, Object> out = new java.util.LinkedHashMap<>(c.info());
        out.put("token", c.token());
        return Response.json(out);
    }

    private Response deleteToken(Request q) {
        Identity id = Api.who(q);
        Map<String, Object> t = api.server.tokens.get(q.param("id"));
        if (t == null || (!id.admin() && !id.name().equalsIgnoreCase(Json.str(t, "user", "")))) {
            return Response.text(404, "no such token");
        }
        api.server.tokens.delete(q.param("id"));
        api.sockets.endTokenSignIns(Json.str(t, "user", ""));
        return Response.empty(204);
    }
}
