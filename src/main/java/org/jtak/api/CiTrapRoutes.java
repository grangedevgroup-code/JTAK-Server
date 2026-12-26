package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Missions;
import org.jtak.cot.CotEvent;
import org.jtak.http.HttpException;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.Collection;
import org.jtak.store.Files;
import org.jtak.util.Geo;
import org.jtak.util.Json;
import org.jtak.util.Numbers;
import org.jtak.util.Xml;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.jtak.api.Api.USER;

/** CI-TRAP incident reports uploaded from ATAK as zip files with a report.xml inside. */
final class CiTrapRoutes {
    private static final Duration SLOT_WAIT = Duration.ofSeconds(30);
    private static final int MAX_ID_CHARS = 200;
    private static final Logger LOG = Logger.getLogger("jtak.citrap");
    static final String TOOL = "citrap";
    private static final int MAX_BYTES = 64 << 20;
    private static final int MAX_REPORT_XML_BYTES = 4 << 20;
    private static final List<String> FIELDS = List.of("type", "title", "userCallsign", "userDescription",
            "dateTimeDescription", "location", "locationDescription", "eventScale", "importance", "status", "tags");

    private final Api api;
    private final MissionRoutes missions;
    private final Semaphore slots = new Semaphore(2);
    private Collection reports;

    CiTrapRoutes(Api api, MissionRoutes missions) {
        this.api = api;
        this.missions = missions;
    }

    void register(Router r) {
        String b = "/Marti/api/citrap";
        r.add("GET", b, USER, this::list);
        r.add("POST", b, USER, this::post);
        r.add("POST", b + "/attachment", USER, this::attachment);
        r.add("POST", b + "/{id}/attachment", USER, this::attachment);
        r.add("GET", b + "/{id}", USER, this::get);
        r.add("PUT", b + "/{id}", USER, this::post);
        r.add("DELETE", b + "/{id}", USER, this::delete);
    }

    private synchronized Collection db() {
        if (reports == null) {
            reports = api.server.store("citrap.jsonl");
        }
        return reports;
    }

    private Files files() {
        return api.server.files;
    }

    private static String fileKey(String id) {
        return "citrap-" + id;
    }

    private static boolean visible(Identity id, Map<String, Object> rep) {
        return Api.visible(id, Json.strings(rep, "groups"), Json.str(rep, "submitter", ""));
    }

    private static Response error(int status, String msg) {
        return Response.json(status, Json.map("error", msg));
    }

    /** The area a search is limited to, in degrees. */
    private record Box(double west, double south, double east, double north) {
        private static final Box EVERYWHERE = new Box(-180, -90, 180, 90);
        private static final int SIDES = 4;

        static Box parse(String text) {
            if (text.isBlank()) {
                return EVERYWHERE;
            }
            String[] sides = text.split(",");
            if (sides.length != SIDES) {
                throw new HttpException(400, "bbox must be west,south,east,north in degrees");
            }
            try {
                return new Box(Numbers.decimal(sides[0]), Numbers.decimal(sides[1]), Numbers.decimal(sides[2]), Numbers.decimal(sides[3]));
            } catch (IllegalArgumentException e) {
                throw new HttpException(400, "bbox must be west,south,east,north in degrees");
            }
        }

        boolean holds(double lat, double lon) {
            return lon >= west && lat >= south && lon <= east && lat <= north;
        }
    }

    /** Parses a WKT point, which lists longitude before latitude, into latitude and longitude. */
    static double[] parseWktPoint(String s) {
        String t = s.strip().toUpperCase(Locale.ROOT);
        if (t.startsWith("POINT")) {
            t = t.substring(5);
        }
        t = t.strip().replace("(", "").replace(")", "").strip();
        String[] f = t.split("\\s+");
        if (f.length < 2) {
            return new double[] {0, 0};
        }
        try {
            double lat = Double.parseDouble(f[1]);
            double lon = Double.parseDouble(f[0]);
            return Geo.isOnGlobe(lat, lon) ? new double[] {lat, lon} : new double[] {0, 0};
        } catch (NumberFormatException e) {
            return new double[] {0, 0};
        }
    }

    private static byte[] readLimited(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            o.write(buf, 0, n);
            if (o.size() > limit) {
                return null;
            }
        }
        return o.toByteArray();
    }

    private static Xml reportXml(byte[] zip) throws IOException {
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            boolean any = false;
            while ((e = z.getNextEntry()) != null) {
                any = true;
                if (e.isDirectory() || !e.getName().toLowerCase(Locale.ROOT).endsWith("report.xml")) {
                    continue;
                }
                byte[] data = readLimited(z, MAX_REPORT_XML_BYTES);
                if (data == null) {
                    throw new HttpException(413, "report.xml is too large");
                }
                try {
                    Xml n = Xml.parse(data);
                    return n.name.equals("report") ? n : null;
                } catch (Xml.XmlException ex) {
                    return null;
                }
            }
            if (!any) {
                throw new HttpException(400, "report must be a zip file");
            }
            return null;
        } catch (IOException e) {
            throw new HttpException(400, "report must be a zip file");
        }
    }

    private Response post(Request q) throws IOException, InterruptedException {
        java.nio.file.Path upload = api.server.files.newUpload();
        try {
            q.saveBody(upload, MAX_BYTES);
            return inSlot(slots, SLOT_WAIT, () -> {
                q.memory().resize(java.nio.file.Files.size(upload));
                return store(q, java.nio.file.Files.readAllBytes(upload));
            });
        } finally {
            java.nio.file.Files.deleteIfExists(upload);
        }
    }

    /** Stores a report. */
    interface Storing {
        Response run() throws IOException;
    }

    /** Stores a report when one of the slots gets free in time, so many large reports do not fill the memory. */
    static Response inSlot(Semaphore slots, Duration wait, Storing storing) throws IOException, InterruptedException {
        if (!slots.tryAcquire(wait.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)) {
            return error(503, "the server is busy with other reports; send this one again in a minute");
        }
        try {
            return storing.run();
        } finally {
            slots.release();
        }
    }

    private Response store(Request q, byte[] body) throws IOException {
        Identity id = Api.who(q);
        String clientUid = q.query("clientUid", "");
        Xml report = reportXml(body);
        if (report == null) {
            return error(400, "report.xml not found in the zip");
        }
        String rid = q.params.getOrDefault("id", report.attr("id"));
        if (rid.isEmpty() || rid.length() > MAX_ID_CHARS || rid.contains("/") || rid.contains("\\")) {
            rid = CotEvent.newUid();
        }
        String reportId = rid;
        Map<String, Object> rep = Json.map("id", reportId, "clientUid", clientUid,
                "groups", new ArrayList<>(missions.identityGroups(id)),
                "submitter", id.anonymous() ? "anonymous" : id.name());
        for (String f : FIELDS) {
            rep.put(f, report.attr(f));
        }
        Map<String, Object> old = db().get(reportId);
        if (old != null) {
            if (!id.admin() && (id.anonymous() || !id.name().equals(Json.str(old, "submitter", "")))) {
                return error(403, "only the author or an administrator can change this report");
            }
            rep.put("groups", Json.strings(old, "groups"));
            rep.put("submitter", Json.str(old, "submitter", ""));
        } else {
            Map<String, Object> m = api.server.missions.get(reportId);
            if (m != null && !TOOL.equals(Json.str(m, "tool", ""))) {
                return error(409, "a mission with this name already exists");
            }
        }
        Instant when = CotEvent.time(report.attr("dateTime"));
        rep.put("dateTime", when.equals(Instant.EPOCH) ? Instant.now().toString() : when.toString());
        double[] ll = parseWktPoint(Json.str(rep, "location", ""));
        rep.put("lat", ll[0]);
        rep.put("lon", ll[1]);
        Files.Stored st = files().put(body);
        String title = Json.str(rep, "title", "");
        String name = SyncRoutes.safeName(title.isEmpty() ? reportId : title);
        files().record(Json.map("uid", fileKey(reportId), "hash", st.hash(), "size", st.size(),
                "name", (name.isEmpty() ? reportId : name) + ".zip", "mimeType", "application/zip",
                "keywords", new ArrayList<>(List.of(TOOL)), "tool", TOOL, "submitter", Json.str(rep, "submitter", ""),
                "groups", Json.strings(rep, "groups"), "expiration", -1L));
        rep.put("hash", st.hash());
        db().put(reportId, rep);
        synchronized (api.server.missions) {
            if (!api.server.missions.exists(reportId)) {
                Map<String, Object> m = Json.map("name", reportId, "guid", CotEvent.newUid(), "description", title,
                        "tool", TOOL, "created", Instant.now().toString(), "creatorUid", clientUid,
                        "creatorUser", id.anonymous() ? "" : id.name(), "groups", Json.strings(rep, "groups"),
                        "defaultRole", Missions.SUBSCRIBER, "expiration", -1L, "keywords", new ArrayList<>());
                if (!clientUid.isEmpty()) {
                    Missions.list(m, "subs").add(Json.map("clientUid", clientUid, "username", id.name(),
                            "role", Missions.OWNER, "created", Instant.now().toString()));
                }
                Missions.addChange(m, Missions.change("CREATE_MISSION", clientUid, null));
                api.server.missions.put(m);
            }
        }
        LOG.info("report received: " + reportId + " (" + title + ") by " + Json.str(rep, "submitter", ""));
        return Response.json(201, Json.map("id", reportId));
    }

    static Map<String, Object> martiJson(Map<String, Object> r) {
        Map<String, Object> out = Json.map("id", Json.str(r, "id", ""),
                "dateTime", Missions.iso(CotEvent.time(Json.str(r, "dateTime", ""))));
        for (String f : FIELDS) {
            if (!f.equals("tags")) {
                out.put(f, Json.str(r, f, ""));
            }
        }
        return out;
    }

    private Response list(Request q) throws IOException {
        Identity id = Api.who(q);
        String kw = q.query("keywords", "").toLowerCase(Locale.ROOT);
        String type = q.query("type", "");
        String callsign = q.query("callsign", "");
        Instant start = Api.requestTime(q.query("startTime"), null);
        Instant end = Api.requestTime(q.query("endTime"), null);
        int max = 0;
        try {
            max = Integer.parseInt(q.query("maxReportCount", "0").strip());
        } catch (NumberFormatException e) {
            return error(400, "maxReportCount must be a number");
        }
        Box box = Box.parse(q.query("bbox", ""));
        List<Map<String, Object>> all = db().values();
        all.sort(Comparator.comparing((Map<String, Object> r) -> Json.str(r, "dateTime", "")).reversed());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : all) {
            if (!visible(id, r)) {
                continue;
            }
            if (!type.isEmpty() && !type.equalsIgnoreCase(Json.str(r, "type", ""))
                    || !callsign.isEmpty() && !callsign.equalsIgnoreCase(Json.str(r, "userCallsign", ""))) {
                continue;
            }
            String text = (Json.str(r, "title", "") + " " + Json.str(r, "userDescription", "") + " "
                    + Json.str(r, "tags", "")).toLowerCase(Locale.ROOT);
            if (!kw.isEmpty() && !text.contains(kw)) {
                continue;
            }
            Instant t = CotEvent.time(Json.str(r, "dateTime", ""));
            if (start != null && t.isBefore(start) || end != null && t.isAfter(end)) {
                continue;
            }
            if (!box.holds(Json.dbl(r, "lat", 0), Json.dbl(r, "lon", 0))) {
                continue;
            }
            out.add(martiJson(r));
            if (max > 0 && out.size() >= max) {
                break;
            }
        }
        return Response.json(out);
    }

    private Response get(Request q) throws IOException {
        Map<String, Object> rep = db().get(q.param("id"));
        if (rep == null || !visible(Api.who(q), rep)) {
            return error(404, "report not found");
        }
        Map<String, Object> rec = files().get(fileKey(Json.str(rep, "id", "")));
        String hash = rec == null ? "" : Json.str(rec, "hash", "");
        if (!files().exists(hash)) {
            return error(404, "report content missing");
        }
        return Response.file(files().blob(hash), "application/zip").attachment(Json.str(rec, "name", "report.zip"))
                .header("Content-Security-Policy", "sandbox; default-src 'none'");
    }

    private Response delete(Request q) throws IOException {
        Map<String, Object> rep = db().get(q.param("id"));
        Identity id = Api.who(q);
        if (rep == null || !visible(id, rep)) {
            return error(404, "report not found");
        }
        if (!Api.mayChangeFile(id, rep)) {
            return error(403, "only the author or an administrator can delete a report");
        }
        String rid = Json.str(rep, "id", "");
        db().delete(rid);
        files().delete(fileKey(rid));
        Map<String, Object> m = api.server.missions.get(rid);
        if (m != null && TOOL.equals(Json.str(m, "tool", ""))) {
            api.server.missions.delete(rid);
            missions.notices.notifyAll(m, "t-x-m-d", "DELETE", q.query("clientUid", ""));
        }
        return Response.empty(200);
    }

    private Response attachment(Request q) throws IOException {
        Identity id = Api.who(q);
        String rid = q.params.containsKey("id") ? q.param("id") : q.queryAny("id", "reportId", "missionName");
        Map<String, Object> m = null;
        if (rid != null && !rid.isEmpty()) {
            m = api.server.missions.get(rid);
            if (m == null || !MissionRoutes.visible(id, m)) {
                return error(404, "report not found");
            }
            missions.require(q, m, "MISSION_WRITE");
        }
        Map<String, Object> rec = SyncRoutes.store(files(), q, Json.map("name", q.query("filename", ""),
                "keywords", new ArrayList<>(List.of(TOOL, "attachment")), "tool", TOOL,
                "submitter", id.anonymous() ? "anonymous" : id.name(), "creatorUid", q.query("clientUid", ""),
                "groups", new ArrayList<>(missions.identityGroups(id)), "uid", CotEvent.newUid()));
        if (m != null) {
            missions.contents.putContent(MissionRoutes.name(m), rec, q.query("clientUid", ""));
        }
        return Response.json(SyncRoutes.legacy(rec));
    }
}
