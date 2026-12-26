package org.jtak.api;

import org.jtak.cot.CotEvent;
import org.jtak.fed.FigProto;
import org.jtak.fed.Rol;
import org.jtak.store.Files;
import org.jtak.util.Digests;
import org.jtak.util.Failures;
import org.jtak.util.Json;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Builds the ROL programs that carry mission changes to federates. */
final class MissionPrograms {
    private static final DateTimeFormatter ROL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);
    private final Api api;
    private final MissionFederation federation;

    MissionPrograms(Api api, MissionFederation federation) {
        this.api = api;
        this.federation = federation;
    }

    static String rolTime(String iso) {
        Instant t = CotEvent.timeOrNull(iso);
        return t == null ? "" : ROL_TIME.format(t);
    }

    static Map<String, Object> meta(Map<String, Object> m) {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("type", "MissionMetadata");
        md.put("name", MissionRoutes.name(m));
        md.put("creatorUid", Json.str(m, "creatorUid", ""));
        md.put("description", Json.str(m, "description", ""));
        md.put("chatRoom", Json.str(m, "chatRoom", ""));
        md.put("tool", MissionFederation.tool(m));
        md.put("boundingPolygon", "");
        md.put("bbox", Json.str(m, "bbox", ""));
        md.put("passwordHash", Json.str(m, "passwordHash", ""));
        md.put("path", Json.str(m, "path", ""));
        md.put("classification", Json.str(m, "classification", ""));
        md.put("baseLayer", Json.str(m, "baseLayer", ""));
        md.put("parentMissionId", 0);
        int role = MissionFederation.ROLE_ORDER.indexOf(Json.str(m, "defaultRole", ""));
        md.put("defaultRoleId", role < 0 ? 0 : role + 1);
        md.put("expiration", Json.num(m, "expiration", -1));
        md.put("inviteOnly", Json.bool(m, "inviteOnly", false));
        md.put("guid", Json.str(m, "guid", ""));
        return md;
    }

    /** The file itself and what is known about it. */
    Rol.Program resource(Map<String, Object> res, List<String> groups) {
        Map<String, Object> rr = new LinkedHashMap<>();
        rr.put("id", 0);
        rr.put("filename", Json.str(res, "name", ""));
        rr.put("keywords", Json.strings(res, "keywords"));
        rr.put("mimeType", Json.str(res, "mimeType", ""));
        rr.put("name", Json.str(res, "name", ""));
        String sub = rolTime(Json.str(res, "submitted", ""));
        if (!sub.isEmpty()) {
            rr.put("submissionTime", sub);
        }
        rr.put("submitter", Json.str(res, "submitter", ""));
        rr.put("uid", Json.str(res, "uid", ""));
        rr.put("creatorUid", Json.str(res, "creatorUid", ""));
        rr.put("hash", Json.str(res, "hash", ""));
        rr.put("size", Json.num(res, "size", 0));
        if (!Json.str(res, "tool", "").isEmpty()) {
            rr.put("tool", Json.str(res, "tool", ""));
        }
        rr.put("expiration", Json.num(res, "expiration", -1));
        if (res.containsKey("lat") && res.containsKey("lon")) {
            rr.put("latitude", Json.dbl(res, "lat", 0));
            rr.put("longitude", Json.dbl(res, "lon", 0));
            rr.put("altitude", Json.dbl(res, "alt", 0));
        }
        Rol.Program p = new Rol.Program("create", "resource", rr, groups);
        byte[] data = read(Json.str(res, "hash", ""));
        if (data != null) {
            p = p.withPayload(List.of(new FigProto.Blob(1, data, Json.str(res, "name", ""))));
        }
        return p;
    }

    byte[] read(String hash) {
        if (!federation.files().exists(hash)) {
            return null;
        }
        try {
            if (java.nio.file.Files.size(federation.files().blob(hash)) > MissionFederation.MAX_PAYLOAD_BYTES) {
                return null;
            }
            return java.nio.file.Files.readAllBytes(federation.files().blob(hash));
        } catch (IOException e) {
            // A file that cannot be read is not sent to the federate.
            return null;
        }
    }

    static Rol.Program contentUpdate(Map<String, Object> m, String change, String creator, List<String> hashes,
            List<String> uids) {
        Map<String, Object> mud = new LinkedHashMap<>();
        mud.put("content", Json.map("hashes", hashes, "uids", uids));
        mud.put("creatorUid", creator);
        mud.put("changeType", change);
        mud.put("missionName", MissionRoutes.name(m));
        mud.put("missionCreatorUid", Json.str(m, "creatorUid", ""));
        mud.put("missionChatRoom", Json.str(m, "chatRoom", ""));
        mud.put("missionTool", MissionFederation.tool(m));
        mud.put("missionDescription", Json.str(m, "description", ""));
        mud.put("date", System.currentTimeMillis());
        return new Rol.Program("update", "mission", mud, MissionFederation.groups(m));
    }

    static Rol.Program logProgram(Map<String, Object> m, Map<String, Object> l, String kind) {
        Map<String, Object> le = new LinkedHashMap<>();
        le.put("id", Json.str(l, "id", ""));
        le.put("content", Json.str(l, "content", ""));
        le.put("creatorUid", Json.str(l, "creatorUid", ""));
        le.put("missionNames", List.of(MissionRoutes.name(m)));
        for (String[] f : new String[][] {{"servertime", "servertime"}, {"dtg", "dtg"}, {"created", "created"}}) {
            String t = rolTime(Json.str(l, f[0], ""));
            if (!t.isEmpty()) {
                le.put(f[1], t);
            }
        }
        le.put("contentHashes", Json.strings(l, "contentHashes"));
        le.put("keywords", Json.strings(l, "keywords"));
        Instant created = CotEvent.timeOrNull(Json.str(l, "created", ""));
        Map<String, Object> lu = new LinkedHashMap<>();
        lu.put("id", Json.str(l, "id", ""));
        lu.put("logEntry", le);
        if (created != null) {
            lu.put("created", created.toEpochMilli());
        }
        lu.put("missionUpdateDetailsForLogEntryType", kind);
        return new Rol.Program("update", "mission", lu, MissionFederation.groups(m));
    }

    Rol.Program feedProgram(Map<String, Object> m, Map<String, Object> mf, String op) {
        Map<String, Object> def = api.server.inputs.find(Json.str(mf, "dataFeedUid", ""), true);
        if (def == null) {
            if (!op.equals("delete")) {
                return null;
            }
            def = Map.of();
        }
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("type", "DataFeedMetadata");
        md.put("missionName", MissionRoutes.name(m));
        md.put("missionFeedUid", Json.str(mf, "uid", ""));
        md.put("dataFeedUid", Json.str(mf, "dataFeedUid", ""));
        md.put("filterPolygon", Json.str(mf, "filterPolygon", ""));
        md.put("filterCotTypes", Json.strings(mf, "filterCotTypes"));
        md.put("filterCallsign", Json.str(mf, "filterCallsign", ""));
        md.put("archive", Json.bool(def, "archive", true));
        md.put("sync", Json.bool(def, "sync", true));
        md.put("enableLatestSA", true);
        md.put("archiveOnly", Json.bool(def, "archiveOnly", false));
        md.put("feedName", Json.str(def, "name", ""));
        String auth = Json.str(def, "authType", Json.str(def, "auth", ""));
        if (!auth.isEmpty()) {
            md.put("authType", auth);
        }
        md.put("syncCacheRetentionSeconds", Json.num(def, "syncCacheRetentionSeconds", 3600));
        md.put("tags", Json.strings(def, "tags"));
        return new Rol.Program(op, "data_feed", md, MissionFederation.groups(m));
    }

    static Rol.Program layerProgram(Map<String, Object> m, Map<String, Object> l, String creator, String kind) {
        Map<String, Object> mu = new LinkedHashMap<>();
        mu.put("missionName", MissionRoutes.name(m));
        mu.put("creatorUid", creator);
        mu.put("mission", Json.map("name", MissionRoutes.name(m)));
        mu.put("mapLayer", l);
        mu.put("type", kind);
        return new Rol.Program("update", "mission", mu, MissionFederation.groups(m));
    }

    static Rol.Program parentProgram(Map<String, Object> m) {
        return new Rol.Program("assign", "mission", Json.map("missionName", MissionRoutes.name(m),
                "parentMissionName", Json.str(m, "parent", "")), MissionFederation.groups(m));
    }

    boolean resource(Rol.Incoming in) {
        Map<String, Object> rr = in.params();
        String hash = Json.str(rr, "hash", "").toLowerCase(Locale.ROOT);
        if (in.op().equals("create")) {
            if (in.payload().isEmpty()) {
                return false;
            }
            byte[] data = in.payload().getFirst().data();
            if (data.length > (long) api.config().maxUploadMB << 20) {
                return false;
            }
            String got = Digests.sha256Hex(data);
            if (!hash.isEmpty() && !got.equals(hash)) {
                MissionFederation.LOG.warning("federated file " + Json.str(rr, "name", "") + " from " + in.from() + " does not match its hash");
                return false;
            }
            if (federation.visibleFile(in, got) != null && federation.files().exists(got)) {
                return false;
            }
            try {
                federation.files().put(data);
            } catch (IOException e) {
                MissionFederation.LOG.warning("could not save a federated file from " + in.from() + ": " + Failures.reason(e));
                return false;
            }
            String uid = Json.str(rr, "uid", "");
            String name = SyncRoutes.safeName(MissionFederation.firstOf(Json.str(rr, "name", ""), Json.str(rr, "filename", ""), got));
            Map<String, Object> rec = Json.map("uid", uid.isEmpty() ? got : uid, "hash", got, "name", name.isEmpty() ? got : name,
                    "mimeType", MissionFederation.firstOf(Json.str(rr, "mimeType", ""), "application/octet-stream"), "size", (long) data.length,
                    "keywords", Json.strings(rr, "keywords"), "creatorUid", Json.str(rr, "creatorUid", ""),
                    "submitter", Json.str(rr, "submitter", ""), "groups", new ArrayList<>(in.groups()));
            if (!Json.str(rr, "tool", "").isEmpty()) {
                rec.put("tool", Json.str(rr, "tool", ""));
            }
            String sub = MissionFederation.isoOf(Json.str(rr, "submissionTime", ""));
            if (!sub.isEmpty()) {
                rec.put("submitted", sub);
            }
            long exp = Json.num(rr, "expiration", 0);
            rec.put("expiration", exp == 0 ? -1L : exp);
            if (rr.get("latitude") != null && rr.get("longitude") != null) {
                rec.put("lat", Json.dbl(rr, "latitude", 0));
                rec.put("lon", Json.dbl(rr, "longitude", 0));
                if (rr.get("altitude") != null) {
                    rec.put("alt", Json.dbl(rr, "altitude", 0));
                }
            }
            federation.files().recordUnlessTaken(rec, old -> Json.str(old, "hash", "").equals(got) && sharesGroup(old, in.groups()));
            MissionFederation.LOG.info("federated file received: " + name + " (" + data.length + " bytes) from " + in.from());
            return true;
        }
        if (in.op().equals("update")) {
            Map<String, Object> res = Files.validHash(hash)
                    ? federation.files().get(hash, old -> sharesGroup(old, in.groups())) : null;
            if (res == null) {
                return false;
            }
            Map<String, Object> upd = new LinkedHashMap<>(res);
            long exp = Json.num(rr, "expiration", 0);
            boolean sooner = MissionFederation.endsSooner(exp, Json.num(res, "expiration", -1));
            if (exp != 0 && (!sooner || federation.rol().deleteAllowed())) {
                upd.put("expiration", exp);
            }
            if (!Json.strings(rr, "keywords").isEmpty()) {
                upd.put("keywords", Json.strings(rr, "keywords"));
            }
            Map<String, String> texts = Map.of("name", SyncRoutes.safeName(Json.str(rr, "name", "")),
                    "mimeType", Json.str(rr, "mimeType", ""), "tool", Json.str(rr, "tool", ""));
            texts.forEach((field, text) -> {
                if (!text.isEmpty()) {
                    upd.put(field, text);
                }
            });
            if (upd.equals(res)) {
                return false;
            }
            federation.files().update(Json.str(res, "uid", ""), upd);
            return true;
        }
        return false;
    }

    private static boolean sharesGroup(Map<String, Object> file, List<String> groups) {
        return Json.strings(file, "groups").stream().anyMatch(groups::contains);
    }
}
