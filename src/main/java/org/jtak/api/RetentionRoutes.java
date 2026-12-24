package org.jtak.api;

import org.jtak.Config;
import org.jtak.core.Missions;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.util.Cron;
import org.jtak.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.jtak.api.Api.ADMIN;

/** The official retention API: policy by category in hours, schedules, expiry times and the mission archive. */
final class RetentionRoutes {
    private final Api api;

    RetentionRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        String b = "/Marti/api/retention";
        r.add("GET", b + "/policy", ADMIN, q -> policy());
        r.add("PUT", b + "/policy", ADMIN, this::putPolicy);
        r.add("GET", b + "/service/schedule", ADMIN, q -> schedule());
        r.add("PUT", b + "/service/schedule", ADMIN, this::putSchedule);
        r.add("PUT", b + "/mission/{name}/expiry/{time}", ADMIN, this::missionExpiry);
        r.add("PUT", b + "/resource/{name}/expiry/{time}", ADMIN, this::resourceExpiry);
        r.add("GET", b + "/missionarchive", ADMIN, q -> archiveList());
        r.add("POST", b + "/restoremission", ADMIN, this::restore);
        r.add("GET", b + "/missionarchiveconfig", ADMIN, q -> archiveConfig());
        r.add("PUT", b + "/missionarchiveconfig", ADMIN, this::putArchiveConfig);
        r.add("POST", "/api/retention/archive/run", ADMIN, q -> Response.json(api.server.runMissionArchive()));
    }

    private static Response error(int status, String msg) {
        return Response.json(status, Json.map("error", msg));
    }

    private static Object hours(int days) {
        return days <= 0 ? null : days * 24;
    }

    /** Converts hours to whole days, rounding up, where null or zero or less means keep forever. */
    private static int days(Object v) {
        if (v == null) {
            return 0;
        }
        double h;
        if (v instanceof Number n) {
            h = n.doubleValue();
        } else if (v instanceof String s) {
            if (s.isBlank() || s.equals("null")) {
                return 0;
            }
            h = Double.parseDouble(s.strip());
        } else {
            throw new NumberFormatException();
        }
        if (Double.isNaN(h)) {
            throw new NumberFormatException();
        }
        return (int) Math.ceil(Config.keepDays(h / 24));
    }

    private Response policy() {
        Config c = api.config();
        Map<String, Object> p = new java.util.LinkedHashMap<>();
        p.put("cot", hours(c.historyDays));
        p.put("files", hours(c.fileDays));
        p.put("missionpackages", hours(c.packageDays));
        p.put("missions", hours(c.missionDays));
        p.put("geochat", hours(c.geochatDays));
        return Response.apiResult("RetentionPolicies", p);
    }

    private Response putPolicy(Request q) throws IOException {
        Map<String, Object> body;
        try {
            body = Json.parseObject(new String(q.body(64 << 10), StandardCharsets.UTF_8));
        } catch (Json.ParseException | ClassCastException e) {
            return error(400, "expected a map of retention hours");
        }
        List<Consumer<Config>> changes = new ArrayList<>();
        for (Map.Entry<String, Object> e : body.entrySet()) {
            int d;
            try {
                d = days(e.getValue());
            } catch (NumberFormatException ex) {
                return error(400, e.getKey() + " must be a number of hours or null");
            }
            switch (e.getKey()) {
                case "cot" -> changes.add(c -> c.historyDays = d);
                case "files" -> changes.add(c -> c.fileDays = d);
                case "missionpackages" -> changes.add(c -> c.packageDays = d);
                case "missions" -> changes.add(c -> c.missionDays = d);
                case "geochat" -> changes.add(c -> c.geochatDays = d);
                default -> {
                    return error(400, "unknown retention category " + e.getKey());
                }
            }
        }
        api.server.changeConfig(c -> changes.forEach(change -> change.accept(c)));
        return policy();
    }

    private Response schedule() {
        String s = api.config().retentionSchedule;
        return Response.apiResult("RetentionServiceSchedule", Cron.off(s) ? "0 0 * * * *" : s);
    }

    private static String bareText(Request q) throws IOException {
        String s = new String(q.body(1024), StandardCharsets.UTF_8).strip();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1).strip();
        }
        return s;
    }

    private Response putSchedule(Request q) throws IOException {
        String expr = bareText(q);
        try {
            Cron.validate(expr);
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        }
        api.server.changeConfig(c -> c.retentionSchedule = expr);
        return schedule();
    }

    private static long epoch(Request q) {
        try {
            return Long.parseLong(q.param("time").strip());
        } catch (NumberFormatException e) {
            return Long.MIN_VALUE;
        }
    }

    private Response missionExpiry(Request q) {
        long t = epoch(q);
        if (t == Long.MIN_VALUE) {
            return error(400, "time must be seconds since 1970 or -1");
        }
        try {
            api.server.missions.update(q.param("name"), m -> m.put("expiration", t));
        } catch (Missions.MissionException e) {
            return error(404, "empty mission name or mission not found");
        }
        return Response.empty(200);
    }

    private Response resourceExpiry(Request q) {
        long t = epoch(q);
        if (t == Long.MIN_VALUE) {
            return error(400, "time must be seconds since 1970 or -1");
        }
        String key = q.param("name");
        int n = 0;
        for (Map<String, Object> rec : api.server.files.all()) {
            if (key.equals(Json.str(rec, "hash", "")) || key.equals(Json.str(rec, "uid", ""))
                    || key.equals(Json.str(rec, "name", ""))) {
                rec.put("expiration", t);
                api.server.files.update(Json.str(rec, "uid", ""), rec);
                n++;
            }
        }
        return n == 0 ? error(404, "no such file") : Response.empty(200);
    }

    private Response archiveList() {
        List<Map<String, Object>> list = api.server.missions.archived();
        list.sort(Comparator.comparing((Map<String, Object> a) -> Json.str(a, "archived", "")).reversed());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> a : list) {
            out.add(Json.map("id", Json.num(a, "id", 0), "name", Json.str(a, "name", ""), "guid", Json.str(a, "guid", ""),
                    "createTime", Json.str(a, "created", ""), "archiveTime", Json.str(a, "archived", ""),
                    "items", Json.obj(a, "cot").size()));
        }
        return Response.apiResult("MissionArchive", Json.write(out));
    }

    private Response restore(Request q) throws IOException {
        long id;
        try {
            String s = bareText(q);
            id = Long.parseLong(s.isEmpty() ? q.query("id", "") : s);
        } catch (NumberFormatException e) {
            return error(400, "send the archive id");
        }
        try {
            Map<String, Object> m = api.server.missions.restore(id);
            return Response.apiResult("MissionArchiveRestore", "restored " + Json.str(m, "name", ""));
        } catch (Missions.MissionException e) {
            return Response.json(400, Json.map("version", "3", "type", "MissionArchiveRestore", "data", e.getMessage()));
        }
    }

    private Response archiveConfig() {
        Config c = api.config();
        return Response.apiResult("com.bbn.marti.remote.MissionArchiveConfig", Json.map(
                "cronExpression", Cron.off(c.archiveSchedule) ? "-" : c.archiveSchedule,
                "archiveMissionByNoContentActivity", c.archiveByContent,
                "archiveMissionByNoSubscriptionActivity", c.archiveBySubscription,
                "timeToArchiveAfterNoActivityDays", c.archiveAfterDays,
                "removeFromArchiveAfterDays", c.archiveRemoveDays));
    }

    private Response putArchiveConfig(Request q) throws IOException {
        Map<String, Object> b;
        try {
            b = Json.parseObject(new String(q.body(64 << 10), StandardCharsets.UTF_8));
        } catch (Json.ParseException | ClassCastException e) {
            return error(400, "expected a mission archive configuration");
        }
        String cron = b.get("cronExpression") instanceof String s ? s.strip() : null;
        if (cron != null) {
            try {
                Cron.validate(cron);
            } catch (IllegalArgumentException e) {
                return error(400, e.getMessage());
            }
        }
        api.server.changeConfig(c -> {
            c.archiveSchedule = cron == null ? c.archiveSchedule : cron;
            c.archiveByContent = Json.bool(b, "archiveMissionByNoContentActivity", c.archiveByContent);
            c.archiveBySubscription = Json.bool(b, "archiveMissionByNoSubscriptionActivity", c.archiveBySubscription);
            if (b.get("timeToArchiveAfterNoActivityDays") instanceof Number v) {
                c.archiveAfterDays = Config.keepDays(v.doubleValue());
            }
            if (b.get("removeFromArchiveAfterDays") instanceof Number v) {
                c.archiveRemoveDays = Config.keepDays(v.doubleValue());
            }
        });
        return archiveConfig();
    }
}
