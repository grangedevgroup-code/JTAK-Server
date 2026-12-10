package org.jtak.api;

import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.Collection;
import org.jtak.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.jtak.api.Api.ADMIN;

/** Single preferences and files sent with enrollment and connection profiles, by group, device and tool. */
final class ProfileItemRoutes {
    private static final String SECTION = "com.atakmap.app_preferences";
    private final Api api;
    private Collection db;

    ProfileItemRoutes(Api api) {
        this.api = api;
    }

    private synchronized Collection db() throws IOException {
        if (db == null) {
            db = api.server.store("profile-items.jsonl");
        }
        return db;
    }

    void register(Router r) {
        r.add("GET", "/api/profiles", ADMIN, q -> Response.json(db().values()));
        r.add("POST", "/api/profiles", ADMIN, this::create);
        r.add("DELETE", "/api/profiles/{id}", ADMIN, q -> {
            db().delete(q.param("id"));
            return Response.json(Json.map("ok", true));
        });
    }

    private Response create(Request q) throws IOException {
        Map<String, Object> b = Json.parseObject(q.bodyText());
        String kind = Json.str(b, "kind", "pref");
        if (!kind.equals("pref") && !kind.equals("file")) {
            return Response.json(400, Json.map("error", "kind must be pref or file"));
        }
        String key = Json.str(b, "key", "").strip();
        if (kind.equals("pref") && key.isEmpty()) {
            return Response.json(400, Json.map("error", "a preference key is required"));
        }
        String hash = Json.str(b, "hash", "").strip().toLowerCase(java.util.Locale.ROOT);
        if (kind.equals("file") && (!hash.matches("[0-9a-f]{64}") || !api.server.files.exists(hash))) {
            return Response.json(400, Json.map("error", "upload the file first and pass its hash"));
        }
        String id = Json.str(b, "id", "").strip();
        if (!id.matches("[A-Za-z0-9._-]{1,64}")) {
            id = CotEvent.newUid();
        }
        String name = SyncRoutes.safeName(Json.str(b, "name", ""));
        if (kind.equals("file") && name.isEmpty()) {
            name = hash.substring(0, 12);
        }
        Map<String, Object> rec = Json.map("id", id, "kind", kind, "key", key, "class", Json.str(b, "class", "").strip(),
                "value", Json.str(b, "value", ""), "name", name, "hash", hash,
                "enrollment", Json.bool(b, "enrollment", false), "connection", Json.bool(b, "connection", true),
                "clientUid", Json.str(b, "clientUid", "").strip(), "group", Json.str(b, "group", "").strip(),
                "tool", Json.str(b, "tool", "").strip(), "updated", Instant.now().toString());
        db().put(id, rec);
        return Response.json(rec);
    }

    /** The profile entries for a device, with every matching preference gathered into one preference file. */
    List<Packages.Entry> entries(boolean enrollment, String tool, Set<String> groups, String clientUid, Instant cut)
            throws IOException {
        List<Packages.Entry> out = new ArrayList<>();
        List<Packages.Pref> prefs = new ArrayList<>();
        boolean changed = false;
        for (Map<String, Object> it : db().values()) {
            String itTool = Json.str(it, "tool", "");
            boolean skip;
            if (tool == null) {
                String flag = enrollment ? "enrollment" : "connection";
                skip = !itTool.isEmpty() || !Json.bool(it, flag, false);
            } else {
                skip = !itTool.equalsIgnoreCase(tool);
            }
            if (skip) {
                continue;
            }
            String group = Json.str(it, "group", "");
            String uid = Json.str(it, "clientUid", "");
            if (!group.isEmpty() && !groups.contains(group) || !uid.isEmpty() && !uid.equals(clientUid)) {
                continue;
            }
            boolean fresh = cut == null || !CotEvent.time(Json.str(it, "updated", "")).isBefore(cut);
            if (Json.str(it, "kind", "").equals("pref")) {
                String cls = Json.str(it, "class", "");
                prefs.add(new Packages.Pref(Json.str(it, "key", ""), cls.isEmpty() ? "class java.lang.String" : cls,
                        Json.str(it, "value", "")));
                changed |= fresh;
            } else if (fresh && api.server.files.exists(Json.str(it, "hash", ""))) {
                out.add(new Packages.Entry("files/" + Json.str(it, "name", ""),
                        java.nio.file.Files.readAllBytes(api.server.files.blob(Json.str(it, "hash", "")))));
            }
        }
        if (!prefs.isEmpty() && changed) {
            Map<String, List<Packages.Pref>> sections = new LinkedHashMap<>();
            sections.put(SECTION, prefs);
            out.add(new Packages.Entry("prefs/server-settings.pref", Packages.prefs(sections).getBytes(StandardCharsets.UTF_8)));
        }
        return out;
    }
}
