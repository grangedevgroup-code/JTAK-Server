package org.jtak.api;

import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.auth.OAuth;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.Collection;
import org.jtak.util.Json;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.jtak.api.Api.PUBLIC;
import static org.jtak.api.Api.SIGNED_IN;
import static org.jtak.api.Api.USER;

/** The OAuth token endpoint, token and sign-in helpers, and the video connection manager. */
final class AuthVideoRoutes {
    private static final Logger LOG = Logger.getLogger(AuthVideoRoutes.class.getName());
    private static final String VIDEO_TYPE = "com.bbn.marti.video.VideoConnection";

    private final Api api;
    private final Collection videos;

    AuthVideoRoutes(Api api) {
        this.api = api;
        try {
            this.videos = new Collection(api.server.dataDir.resolve("db").resolve("video-connections.jsonl"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void register(Router r) {
        r.add("POST", "/oauth/token", PUBLIC, this::token);
        r.add("GET", "/token/access", SIGNED_IN, this::access);
        r.add("GET", "/login/authserver", PUBLIC, q -> Response.ok(""));
        r.add("GET", "/login/auth", PUBLIC, q -> Response.text(404, "sign-in with an outside identity provider is not set up"));
        r.add("GET", "/logout", PUBLIC, q -> {
            api.endSession(q);
            return Response.redirect("/").cookie(api.sessionCookie(q, "", 0));
        });

        r.add("GET", "/Marti/api/video", USER, this::videoList);
        r.add("POST", "/Marti/api/video", USER, this::videoCreate);
        r.add("GET", "/Marti/api/video/{uid}", USER, this::videoGet);
        r.add("PUT", "/Marti/api/video/{uid}", USER, this::videoUpdate);
        r.add("DELETE", "/Marti/api/video/{uid}", USER, this::videoDelete);
    }

    /** Reads OAuth parameters from a form body, falling back to the query string. */
    private static Map<String, String> params(Request q) throws IOException {
        Map<String, String> out = new HashMap<>();
        String body = q.bodyText();
        for (String part : body.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                out.put(URLDecoder.decode(part.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        for (String k : List.of("grant_type", "username", "password", "refresh_token")) {
            out.putIfAbsent(k, q.query(k, ""));
        }
        return out;
    }

    private static Response oauthError(int status, String code, String text) {
        return Response.json(status, Json.map("error", code, "error_description", text)).header("Cache-Control", "no-store");
    }

    private Response tokens(String user) {
        OAuth.Issued access = api.server.oauth.issue(user, "access", OAuth.ACCESS_LIFE);
        OAuth.Issued refresh = api.server.oauth.issue(user, "refresh", OAuth.REFRESH_LIFE);
        return Response.json(Json.map("access_token", access.token(), "token_type", "bearer",
                "expires_in", OAuth.ACCESS_LIFE.toSeconds(), "refresh_token", refresh.token(), "scope", "read write",
                "jti", access.jti())).header("Cache-Control", "no-store");
    }

    private Response token(Request q) throws IOException {
        Map<String, String> p = params(q);
        switch (p.getOrDefault("grant_type", "")) {
            case "password" -> {
                Identity id = api.server.directory.authenticate(p.getOrDefault("username", ""), p.getOrDefault("password", ""));
                if (id == null) {
                    return oauthError(401, "invalid_grant", "wrong user name or password");
                }
                LOG.info("issued an OAuth token to " + id.name());
                return tokens(id.name());
            }
            case "refresh_token" -> {
                Map<String, Object> c = api.server.oauth.check(p.getOrDefault("refresh_token", ""), "refresh");
                Directory.User u = c == null ? null : api.server.directory.user(Json.str(c, "sub", ""));
                if (u == null || u.disabled()) {
                    return oauthError(401, "invalid_grant", "the refresh token is not valid");
                }
                api.server.oauth.revoke(Json.str(c, "jti", ""));
                return tokens(u.name());
            }
            default -> {
                return oauthError(400, "unsupported_grant_type", "use grant_type password or refresh_token");
            }
        }
    }

    private Response access(Request q) {
        Identity id = Api.who(q);
        if (id.anonymous()) {
            return Response.text(401, "sign in first");
        }
        return Response.ok(api.server.oauth.issue(id.name(), "access", OAuth.ACCESS_LIFE).token()).header("Cache-Control", "no-store");
    }

    private boolean canSee(Identity id, Map<String, Object> v) {
        return Api.visible(id, Json.strings(v, "groups"), Json.str(v, "owner", ""));
    }

    private boolean canEdit(Identity id, Map<String, Object> v) {
        return id.admin() || !id.anonymous() && id.name().equals(Json.str(v, "owner", ""));
    }

    private Response videoList(Request q) {
        Identity id = Api.who(q);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> v : videos.values()) {
            if (canSee(id, v)) {
                out.add(v);
            }
        }
        return Response.apiResult(VIDEO_TYPE, Json.map("videoConnections", out));
    }

    /** Checks a video connection body and fills in its ids, returning an error text or null. */
    private static String clean(Map<String, Object> v) {
        String alias = Json.str(v, "alias", "").strip();
        if (alias.isEmpty() || alias.length() > 200) {
            return "a video connection needs an alias up to 200 characters";
        }
        List<Map<String, Object>> feeds = Json.objects(v, "feeds");
        if (feeds.size() > 100) {
            return "at most 100 feeds per connection";
        }
        for (Map<String, Object> f : feeds) {
            String url = Json.str(f, "url", "");
            if (!url.matches("(?i)(rtsp|rtsps|rtmp|rtmps|srt|udp|rtp|http|https)://.{1,2000}")) {
                return "each feed needs a url such as rtsp://, srt://, udp:// or https://";
            }
            if (Json.str(f, "uuid", "").isEmpty()) {
                f.put("uuid", UUID.randomUUID().toString());
            }
        }
        v.put("feeds", feeds);
        return null;
    }

    private Response videoCreate(Request q) throws IOException {
        Identity id = Api.who(q);
        Object parsed = Json.parse(q.bodyText());
        List<Map<String, Object>> list = new ArrayList<>();
        if (parsed instanceof Map<?, ?> m && m.get("videoConnections") instanceof List<?>) {
            @SuppressWarnings("unchecked")
            Map<String, Object> mm = (Map<String, Object>) m;
            list.addAll(Json.objects(mm, "videoConnections"));
        } else if (parsed instanceof Map<?, ?>) {
            list.add(Json.parseObject(Json.write(parsed)));
        }
        if (list.isEmpty()) {
            return Response.text(400, "expected a video connection or {\"videoConnections\":[...]}");
        }
        for (Map<String, Object> v : list) {
            String err = clean(v);
            if (err != null) {
                return Response.text(400, err);
            }
        }
        for (Map<String, Object> v : list) {
            String uuid = Json.str(v, "uuid", "");
            Map<String, Object> old = uuid.isEmpty() ? null : videos.get(uuid);
            if (old != null && !canEdit(id, old)) {
                return Response.text(403, "only the owner or an administrator can change " + uuid);
            }
            if (uuid.isEmpty()) {
                uuid = UUID.randomUUID().toString();
                v.put("uuid", uuid);
            }
            v.put("owner", old != null ? Json.str(old, "owner", id.name()) : id.name());
            v.put("groups", old != null ? Json.strings(old, "groups") : new ArrayList<>(id.outGroups()));
            v.putIfAbsent("active", true);
            videos.put(uuid, v);
        }
        return Response.empty(200);
    }

    private Response videoGet(Request q) {
        Map<String, Object> v = videos.get(q.param("uid"));
        if (v == null || !canSee(Api.who(q), v)) {
            return Response.text(404, "no such video connection");
        }
        return Response.apiResult(VIDEO_TYPE, v);
    }

    private Response videoUpdate(Request q) throws IOException {
        Map<String, Object> old = videos.get(q.param("uid"));
        Identity id = Api.who(q);
        if (old == null || !canSee(id, old)) {
            return Response.text(404, "no such video connection");
        }
        if (!canEdit(id, old)) {
            return Response.text(403, "only the owner or an administrator can change this video connection");
        }
        Map<String, Object> v = Json.parseObject(q.bodyText());
        String err = clean(v);
        if (err != null) {
            return Response.text(400, err);
        }
        v.put("uuid", q.param("uid"));
        v.put("owner", Json.str(old, "owner", ""));
        v.put("groups", Json.strings(old, "groups"));
        videos.put(q.param("uid"), v);
        return Response.empty(200);
    }

    private Response videoDelete(Request q) {
        Map<String, Object> old = videos.get(q.param("uid"));
        Identity id = Api.who(q);
        if (old == null || !canSee(id, old)) {
            return Response.text(404, "no such video connection");
        }
        if (!canEdit(id, old)) {
            return Response.text(403, "only the owner or an administrator can delete this video connection");
        }
        videos.delete(q.param("uid"));
        return Response.empty(200);
    }
}
