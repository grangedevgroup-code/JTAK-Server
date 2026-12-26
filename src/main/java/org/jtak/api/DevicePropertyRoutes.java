package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Missions;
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
import java.util.TreeSet;

import static org.jtak.api.Api.USER;

/** Values that apps keep with a device, which the groups of whoever stored them can read. */
final class DevicePropertyRoutes {
    private static final int MAX_KEY_CHARS = 256;
    private static final int MAX_PROPERTY_CHARS = 8 << 10;
    private static final int MAX_REQUEST_BYTES = 64 << 10;
    private static final int MAX_PROPERTIES_PER_USER = 1000;
    private static final String NOT_YOURS = "only the user of this device or an administrator can change its properties";

    private final Api api;
    private final Collection properties;

    DevicePropertyRoutes(Api api) {
        this.api = api;
        this.properties = api.server.store("properties.jsonl");
    }

    void register(Router r) {
        r.add("GET", "/Marti/api/properties/uids", USER, q -> Response.apiResult("String", uids(Api.who(q))));
        r.add("GET", "/Marti/api/properties/{uid}/all", USER, this::all);
        r.add("DELETE", "/Marti/api/properties/{uid}/all", USER, this::deleteAll);
        r.add("GET", "/Marti/api/properties/{uid}/{key}", USER, this::one);
        r.add("DELETE", "/Marti/api/properties/{uid}/{key}", USER, this::deleteOne);
        r.add("PUT", "/Marti/api/properties/{uid}", USER, this::add);
    }

    private static String id(String uid, String key) {
        return uid + "\u0000" + key;
    }

    private static boolean maySee(Identity who, Map<String, Object> property) {
        return Api.visible(who, Json.strings(property, "groups"), Json.str(property, "user", ""));
    }

    private boolean mayChange(Identity who, String uid) {
        String owner = api.deviceUser(uid);
        return owner.isEmpty() || who.admin() || owner.equalsIgnoreCase(who.name());
    }

    private List<Map<String, Object>> of(Identity who, String uid) {
        return properties.values().stream().filter(p -> uid.equals(Json.str(p, "uid", "")) && maySee(who, p)).toList();
    }

    private List<String> uids(Identity who) {
        TreeSet<String> out = new TreeSet<>();
        for (Map<String, Object> p : properties.values()) {
            if (maySee(who, p)) {
                out.add(Json.str(p, "uid", ""));
            }
        }
        return new ArrayList<>(out);
    }

    private Response all(Request q) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map<String, Object> p : of(Api.who(q), q.param("uid"))) {
            out.put(Json.str(p, "key", ""), p.get("values"));
        }
        return Response.apiResult("Map", out);
    }

    private Response one(Request q) {
        Map<String, Object> p = properties.get(id(q.param("uid"), q.param("key")));
        return p == null || !maySee(Api.who(q), p) ? Response.text(404, "no such property") : Response.apiResult("String", p.get("values"));
    }

    private Response deleteOne(Request q) {
        String uid = q.param("uid");
        return delete(q, of(Api.who(q), uid).stream().filter(p -> q.param("key").equals(Json.str(p, "key", ""))).toList());
    }

    private Response deleteAll(Request q) {
        return delete(q, of(Api.who(q), q.param("uid")));
    }

    private Response delete(Request q, List<Map<String, Object>> found) {
        String uid = q.param("uid");
        if (!mayChange(Api.who(q), uid)) {
            return Response.text(403, NOT_YOURS);
        }
        found.forEach(p -> properties.delete(id(uid, Json.str(p, "key", ""))));
        return Response.empty(200);
    }

    private Response add(Request q) throws IOException {
        Map<String, Object> sent = Json.parseObject(new String(q.body(MAX_REQUEST_BYTES), StandardCharsets.UTF_8));
        String key = Json.str(sent, "key", "");
        if (key.isEmpty() || key.length() > MAX_KEY_CHARS) {
            return Response.text(400, "a property needs a key of 1 to 256 characters");
        }
        List<Object> added = new ArrayList<>();
        if (sent.get("value") instanceof List<?> several) {
            added.addAll(several);
        } else if (sent.get("value") != null) {
            added.add(sent.get("value"));
        }
        if (Json.write(added).length() > MAX_PROPERTY_CHARS) {
            return Response.text(400, "a property holds up to 8192 characters");
        }
        Identity who = Api.who(q);
        String uid = q.param("uid");
        synchronized (properties) {
            Map<String, Object> old = properties.get(id(uid, key));
            if (!mayChange(who, uid) || old != null && !maySee(who, old)) {
                return Response.text(403, NOT_YOURS);
            }
            if (old == null && !who.admin() && storedBy(who) >= MAX_PROPERTIES_PER_USER) {
                return Response.text(409, "you already store 1000 properties; delete some first");
            }
            save(old != null ? old : Json.map("uid", uid, "key", key, "user", storedAs(who), "groups", api.writeGroups(who)), added);
        }
        return Response.empty(200);
    }

    // Puts the new values last and drops the oldest ones once the property is full.
    private void save(Map<String, Object> property, List<Object> added) {
        List<Object> values = new ArrayList<>();
        if (property.get("values") instanceof List<?> before) {
            values.addAll(before);
        }
        values.removeAll(added);
        values.addAll(added);
        while (Json.write(values).length() > MAX_PROPERTY_CHARS) {
            values.removeFirst();
        }
        property.put("values", values);
        property.put("updated", Missions.iso(Instant.now()));
        properties.put(id(Json.str(property, "uid", ""), Json.str(property, "key", "")), property);
    }

    private static String storedAs(Identity who) {
        return who.anonymous() ? "" : who.name();
    }

    private long storedBy(Identity who) {
        return properties.values().stream().filter(p -> storedAs(who).equals(Json.str(p, "user", ""))).count();
    }
}
