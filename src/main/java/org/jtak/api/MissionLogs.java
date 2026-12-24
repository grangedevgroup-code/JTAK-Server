package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Missions;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.util.Json;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The mission API's log entries. */
final class MissionLogs {
    private final Api api;
    private final MissionRoutes missions;

    MissionLogs(Api api, MissionRoutes missions) {
        this.api = api;
        this.missions = missions;
    }

    static Map<String, Object> logJson(Map<String, Object> m, Map<String, Object> l) {
        return Json.map("id", Json.str(l, "id", ""), "content", Json.str(l, "content", ""),
                "creatorUid", Json.str(l, "creatorUid", ""), "entryUid", Json.str(l, "id", ""),
                "missionNames", List.of(MissionRoutes.name(m)), "servertime", Missions.isoOf(Json.str(l, "servertime", "")),
                "dtg", Missions.isoOf(Json.str(l, "dtg", "")), "created", Missions.isoOf(Json.str(l, "created", "")),
                "contentHashes", Json.strings(l, "contentHashes"), "keywords", Json.strings(l, "keywords"));
    }

    Response logs(Request q, MissionRoutes.Target t) {
        Map<String, Object> m = missions.load(q, t);
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> l : Missions.list(m, "logs")) {
            data.add(logJson(m, l));
        }
        return Response.apiResult("com.bbn.marti.sync.model.LogEntry", data);
    }

    Response logCreate(Request q) throws IOException {
        Map<String, Object> body;
        try {
            body = Json.parseObject(new String(q.body(1 << 20), java.nio.charset.StandardCharsets.UTF_8));
        } catch (Json.ParseException e) {
            body = Map.of();
        }
        List<String> names = Json.strings(body, "missionNames");
        if (names.isEmpty()) {
            return MissionRoutes.error(400, "expected a log entry with missionNames");
        }
        Identity id = Api.who(q);
        String bodyId = Json.str(body, "id", "");
        String creator = Json.str(body, "creatorUid", "");
        Instant now = Instant.now();
        Instant dtg = Json.str(body, "dtg", "").isEmpty() ? now : CotEvent.time(Json.str(body, "dtg", ""));
        Map<String, Object> entry = Json.map("id", MissionRoutes.first(bodyId, CotEvent.newUid()), "content", Json.str(body, "content", ""),
                "creatorUid", creator, "servertime", now.toString(), "dtg", (dtg == null ? now : dtg).toString(),
                "created", now.toString(), "contentHashes", Json.strings(body, "contentHashes"),
                "keywords", Json.strings(body, "keywords"));
        boolean timed = !Json.str(body, "dtg", "").isEmpty();
        boolean update = q.method.equals("PUT") && !bodyId.isEmpty();
        Map<String, Object> out = null;
        for (String n : names) {
            Map<String, Object> m = missions.ms().get(n);
            if (m == null || !MissionRoutes.visible(id, m)) {
                return MissionRoutes.error(404, "mission not found: " + n);
            }
            if (!Missions.allows(missions.callerRole(q, m), "MISSION_WRITE")) {
                return MissionRoutes.error(403, "your mission role does not allow MISSION_WRITE in " + n);
            }
            if (update && Missions.find(Missions.list(m, "logs"), "id", bodyId) == null) {
                return MissionRoutes.error(404, "log entry not found in " + n + "; it may have been deleted");
            }
        }
        for (String n : names) {
            Map<String, Object> saved = new LinkedHashMap<>(entry);
            Map<String, Object> mm = missions.ms().update(n, x -> {
                if (update) {
                    Map<String, Object> l = Missions.find(Missions.list(x, "logs"), "id", bodyId);
                    if (l != null) {
                        l.put("content", entry.get("content"));
                        l.put("keywords", entry.get("keywords"));
                        l.put("contentHashes", entry.get("contentHashes"));
                        if (timed) {
                            l.put("dtg", entry.get("dtg"));
                        }
                        saved.clear();
                        saved.putAll(l);
                    }
                } else {
                    Missions.list(x, "logs").add(entry);
                    Missions.addChange(x, Missions.change("CHANGE", creator, null));
                }
            });
            if (out == null) {
                out = logJson(mm, saved);
            }
            missions.notices.sendToSubscribers(mm, missions.notices.missionEvent(mm, "t-x-m-c-l", "CHANGE", creator), null);
            missions.fed.log(mm, saved, false);
        }
        out.put("missionNames", names);
        Response r = Response.apiResult("com.bbn.marti.sync.model.LogEntry", out);
        return update ? r : MissionRoutes.created(r);
    }

    Response logDelete(Request q, String logId) {
        boolean found = false;
        boolean refused = false;
        for (Map<String, Object> m : missions.ms().all()) {
            if (!MissionRoutes.visible(Api.who(q), m) || Missions.find(Missions.list(m, "logs"), "id", logId) == null) {
                continue;
            }
            if (!Missions.allows(missions.callerRole(q, m), "MISSION_WRITE")) {
                refused = true;
                continue;
            }
            Map<String, Object> gone = Missions.find(Missions.list(m, "logs"), "id", logId);
            missions.ms().update(MissionRoutes.name(m), x -> Missions.list(x, "logs").removeIf(l -> logId.equals(Json.str(l, "id", ""))));
            missions.fed.log(m, gone, true);
            found = true;
        }
        if (found) {
            return Response.empty(200);
        }
        return refused ? MissionRoutes.error(403, "your mission role does not allow MISSION_WRITE")
                : MissionRoutes.error(404, "log entry not found");
    }

    Response logGet(Request q, String logId) {
        for (Map<String, Object> m : missions.ms().all()) {
            if (!MissionRoutes.visible(Api.who(q), m) || !missions.mayRead(q, m)) {
                continue;
            }
            Map<String, Object> l = Missions.find(Missions.list(m, "logs"), "id", logId);
            if (l != null) {
                return Response.apiResult("com.bbn.marti.sync.model.LogEntry", List.of(logJson(m, l)));
            }
        }
        return MissionRoutes.error(404, "log entry not found");
    }

    Response allLogs(Request q) {
        List<Map<String, Object>> data = new ArrayList<>();
        for (Map<String, Object> m : missions.ms().all()) {
            if (MissionRoutes.visible(Api.who(q), m) && missions.mayRead(q, m)) {
                for (Map<String, Object> l : Missions.list(m, "logs")) {
                    data.add(logJson(m, l));
                }
            }
        }
        return Response.apiResult("com.bbn.marti.sync.model.LogEntry", data);
    }
}
