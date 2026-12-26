package org.jtak.api;

import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.auth.VideoPass;
import org.jtak.auth.OAuth;
import org.jtak.http.HttpException;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.Collection;
import org.jtak.util.Failures;
import org.jtak.util.Geo;
import org.jtak.util.Hosts;
import org.jtak.util.Json;

import java.io.IOException;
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
    private static final int MAX_REDIRECT_CHARS = 512;
    private static final int MAX_ALIAS_CHARS = 200;
    // A video feed announcement stays on the map for a day.
    private static final int VIDEO_ANNOUNCE_STALE_SECONDS = 86400;
    private static final Logger LOG = Logger.getLogger(AuthVideoRoutes.class.getName());

    private final Api api;
    private final Collection videos;

    AuthVideoRoutes(Api api) {
        this.api = api;
        this.videos = api.server.videoConnections;
    }

    private static final String STATE_COOKIE = "jtak_oidc";
    private static final String NO_FEED = "the video connection has no feed";

    /** A path on this server to return to after sign-in, never another site. */
    static String localPath(String next) {
        return next != null && next.startsWith("/") && !next.startsWith("//") && !next.startsWith("/\\")
                && next.length() < MAX_REDIRECT_CHARS && next.chars().noneMatch(ch -> ch < 0x20) ? next : "/";
    }

    private String redirectUri(Request q) {
        String fixed = org.jtak.util.Json.str(api.config().oauth, "redirectUri", "").strip();
        return fixed.isEmpty() ? api.baseUrl(q) + "/login/redirect" : fixed;
    }

    private Response oidcStart(Request q) {
        if (!api.server.oidc.loginReady()) {
            return Response.text(404, "sign-in with an outside identity provider is not set up");
        }
        try {
            String[] s = api.server.oidc.start(redirectUri(q), localPath(q.query("next", "")));
            return Response.redirect(s[1]).cookie(STATE_COOKIE + "=" + s[0] + "; Path=/login; HttpOnly; SameSite=Lax; Max-Age=600"
                    + (q.secure ? "; Secure" : ""));
        } catch (IOException e) {
            LOG.warning("identity provider unavailable: " + Failures.reason(e));
            return Response.text(502, "the identity provider is unavailable");
        }
    }

    private Response oidcReturn(Request q) {
        String clear = STATE_COOKIE + "=; Path=/login; HttpOnly; SameSite=Lax; Max-Age=0" + (q.secure ? "; Secure" : "");
        String state = q.query("state", "");
        String cookie = q.cookies().get(STATE_COOKIE);
        org.jtak.auth.Oidc.Pending p = cookie != null && cookie.equals(state) ? api.server.oidc.finish(state) : null;
        if (p == null) {
            return Response.text(400, "the sign-in took too long or cookies are blocked; try again").cookie(clear);
        }
        if (!q.query("error", "").isEmpty()) {
            return Response.text(401, "the identity provider refused the sign-in").cookie(clear);
        }
        Identity id;
        try {
            id = api.server.oidc.exchange(q.query("code", ""), p.verifier(), redirectUri(q));
        } catch (IOException e) {
            LOG.warning("identity provider token exchange failed: " + Failures.reason(e));
            return Response.text(502, "the identity provider did not issue a token").cookie(clear);
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            LOG.warning("identity provider token refused: " + e.getMessage());
            return Response.text(401, "the identity provider's token was not accepted: " + e.getMessage()).cookie(clear);
        }
        String sid = api.newSession(id);
        LOG.info("dashboard sign-in through the identity provider for " + id.name() + " from " + q.remote);
        String next = org.jtak.util.Xml.escape(p.next());
        return Response.html("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta http-equiv=\"refresh\" content=\"0;url="
                + next + "\"><title>Signed in</title></head><body><a href=\"" + next + "\">Continue</a></body></html>")
                .header("Content-Security-Policy", "default-src 'none'").cookie(clear).cookie(api.sessionCookie(q, sid, Api.SESSION_SECONDS));
    }

    void register(Router r) {
        r.add("POST", "/oauth/token", PUBLIC, this::token);
        r.add("GET", "/token/access", SIGNED_IN, this::access);
        r.add("GET", "/login/authserver", PUBLIC, q -> Response.ok(""));
        r.add("GET", "/login/auth", PUBLIC, this::oidcStart);
        r.add("GET", "/login", PUBLIC, this::oidcStart);
        r.add("GET", "/login/redirect", PUBLIC, this::oidcReturn);
        r.add("GET", "/login/refresh", PUBLIC, q -> Response.redirect("/login/auth?next=" + java.net.URLEncoder.encode(
                localPath(q.query("next", "")), java.nio.charset.StandardCharsets.UTF_8)));
        for (String p : List.of("/login/.well-known/openid-configuration", "/.well-known/openid-configuration")) {
            r.add(
                    "GET",
                    p,
                    PUBLIC,
                    q ->
                            Response.bytes(
                                    200,
                                    "application/json",
                                    api.server
                                            .oidc
                                            .openIdConfiguration(api.baseUrl(q))
                                            .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        r.add("GET", "/logout", PUBLIC, q -> {
            api.endSession(q);
            return Response.redirect("/").cookie(api.sessionCookie(q, "", 0));
        });

        r.add("GET", "/Marti/api/video", USER, this::videoList);
        r.add("POST", "/Marti/api/video", USER, this::videoCreate);
        r.add("GET", "/Marti/api/video/{uid}", USER, this::videoGet);
        r.add("PUT", "/Marti/api/video/{uid}", USER, this::videoUpdate);
        r.add("DELETE", "/Marti/api/video/{uid}", USER, this::videoDelete);
        r.add("GET", "/Marti/vcm", USER, this::vcmGet);
        r.add("POST", "/Marti/vcm", USER, this::vcmPost);
        r.add("DELETE", "/Marti/vcm", USER, this::vcmDelete);
        r.add("POST", "/Marti/vcu", USER, this::vcuPost);
        r.add("POST", "/Marti/vcs", USER, this::vcsPost);
        r.add("GET", "/api/video", SIGNED_IN, this::dashVideos);
        r.add("POST", "/api/video", SIGNED_IN, this::dashVideoCreate);
        r.add("DELETE", "/api/video/{uid}", SIGNED_IN, this::videoDelete);
        r.add("POST", "/api/video/{uid}/share", SIGNED_IN, this::dashVideoShare);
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

    private static Response tokens(OAuth.Pair made) {
        return Response.json(Json.map("access_token", made.access().token(), "token_type", "bearer",
                "expires_in", OAuth.ACCESS_LIFE.toSeconds(), "refresh_token", made.refresh().token(), "scope", "read write",
                "jti", made.access().jti())).header("Cache-Control", "no-store");
    }

    // The tokens for a user name and password, or null when these are wrong or changed meanwhile.
    private OAuth.Pair passwordGrant(String user, String password) {
        String passwordMark = api.server.directory.passwordMark(user);
        Identity id = api.server.directory.authenticate(user, password);
        if (id == null) {
            return null;
        }
        OAuth.Pair made = api.server.oauth.issuePair(id.name());
        if (passwordMark.equals(api.server.directory.passwordMark(user))) {
            LOG.info("issued an OAuth token to " + id.name());
            return made;
        }
        api.server.oauth.revoke(made.access().jti());
        api.server.oauth.revoke(made.refresh().jti());
        return null;
    }

    private Response token(Request q) throws IOException {
        Map<String, String> p = params(q);
        switch (p.getOrDefault("grant_type", "")) {
            case "password" -> {
                OAuth.Pair made = passwordGrant(p.getOrDefault("username", ""), p.getOrDefault("password", ""));
                return made == null ? oauthError(401, "invalid_grant", "wrong user name or password") : tokens(made);
            }
            case "refresh_token" -> {
                String token = p.getOrDefault("refresh_token", "");
                Map<String, Object> c = api.server.oauth.check(token, "refresh");
                Identity id = c == null ? null : api.server.directory.signedIn(Json.str(c, "sub", ""), "oauth");
                OAuth.Pair made = id == null ? null : api.server.oauth.refresh(token);
                return made == null ? oauthError(401, "invalid_grant", "the refresh token is not valid") : tokens(made);
            }
            default -> {
                return oauthError(400, "unsupported_grant_type", "use grant_type password or refresh_token");
            }
        }
    }

    private Response access(Request q) {
        Identity id = Api.who(q);
        OAuth.Issued made = api.server.oauth.issue(id.name(), "access", OAuth.ACCESS_LIFE);
        Identity now = api.identify(q);
        // The sign-in may have ended while the token was made, after the user's other tokens were already revoked.
        if (now == null || now.anonymous()) {
            api.server.oauth.revoke(made.jti());
            return Response.text(401, "sign in first");
        }
        return Response.ok(made.token()).header("Cache-Control", "no-store");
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
                out.add(api.server.liveVideo.watchable(v, id, certSerial(q)));
            }
        }
        return Response.json(Json.map("videoConnections", out));
    }

    /** The serial number of the certificate a request came with, or an empty text. */
    private static String certSerial(Request q) {
        return q.clientCert == null ? "" : q.clientCert.getSerialNumber().toString(16);
    }

    /** Checks a video connection body and fills in its ids, returning an error text or null. */
    private static String clean(Map<String, Object> v) {
        String alias = Json.str(v, "alias", "").strip();
        if (alias.isEmpty() || alias.length() > MAX_ALIAS_CHARS) {
            return "a video connection needs an alias up to 200 characters";
        }
        List<Map<String, Object>> feeds = Json.objects(v, "feeds");
        if (feeds.size() > 100) {
            return "at most 100 feeds per connection";
        }
        for (Map<String, Object> f : feeds) {
            String url = VideoPass.removeFrom(Json.str(f, "url", ""));
            f.put("url", url);
            f.computeIfPresent("address", (k, address) -> VideoPass.removeFrom(address.toString()));
            if (!url.matches("(?i)(rtsp|rtsps|rtmp|rtmps|srt|udp|rtp|tcp|raw|http|https)://.{1,2000}")) {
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
            v.put("groups", old != null ? Json.strings(old, "groups") : new ArrayList<>(api.writeGroups(id)));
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
        return Response.json(api.server.liveVideo.watchable(v, Api.who(q), certSerial(q)));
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

    // The port each video protocol uses when a source address leaves it out.
    private static final Map<String, Integer> DEFAULT_PORTS = Map.of("rtsp", 554, "rtsps", 554, "rtmp", 1935, "rtmps", 443,
            "srt", 8890, "http", 80, "https", 443, "udp", 1234, "rtp", 1234);

    private static final List<String> LEGACY_FIELDS = List.of("protocol", "address", "port", "path", "roverPort",
            "ignoreEmbeddedKLV", "preferredMacAddress", "preferredInterfaceAddress", "buffer", "timeout", "rtspReliable",
            "latitude", "longitude");

    /** Reads form fields from the query string and a urlencoded body. */
    static Map<String, String> formParams(Request q) throws IOException {
        Map<String, String> out = new HashMap<>();
        String type = q.contentType();
        if (type.isEmpty() || type.startsWith("application/x-www-form-urlencoded")) {
            q.form().forEach((name, values) -> out.put(name, values.getFirst()));
        }
        Request.parseQuery(q.rawQuery).forEach((name, values) -> out.putIfAbsent(name, values.getFirst()));
        return out;
    }

    /** Builds a feed url from the parts a legacy video form or XML gives. */
    private static String legacyUrl(Map<String, Object> f) {
        String proto = Json.str(f, "protocol", "").isEmpty() ? "rtsp" : Json.str(f, "protocol", "");
        String address = Json.str(f, "address", "");
        int hostStart = address.lastIndexOf('@') + 1;
        long port = Json.num(f, "port", 0);
        String path = Json.str(f, "path", "");
        StringBuilder b = new StringBuilder(proto.toLowerCase(java.util.Locale.ROOT)).append("://");
        b.append(address, 0, hostStart).append(Hosts.forUrl(address.substring(hostStart)));
        if (port > 0) {
            b.append(':').append(port);
        }
        if (!path.isEmpty()) {
            b.append(path.startsWith("/") ? "" : "/").append(path);
        }
        return b.toString();
    }

    private static boolean hasSource(Map<String, Object> f) {
        return !Json.str(f, "address", "").isEmpty() || !Json.str(f, "path", "").isEmpty();
    }

    /** Saves a legacy feed as a video connection with one feed, keeping its legacy fields, and returns its id. */
    private String saveLegacy(Identity id, Map<String, Object> f, String givenUid, String alias) {
        if (!hasSource(f)) {
            throw new HttpException(400, "address is required");
        }
        String uid = givenUid;
        if (uid.isEmpty() && !alias.isEmpty()) {
            for (Map<String, Object> v : videos.values()) {
                if (alias.equals(Json.str(v, "alias", "")) && canEdit(id, v)) {
                    uid = Json.str(v, "uuid", "");
                }
            }
        }
        Map<String, Object> old = uid.isEmpty() ? null : videos.get(uid);
        if (old != null && !canEdit(id, old)) {
            throw new HttpException(403, "only the owner or an administrator can change " + uid);
        }
        if (uid.isEmpty()) {
            uid = UUID.randomUUID().toString();
        }
        String name = alias.isEmpty() ? uid : alias;
        Map<String, Object> feed = new java.util.LinkedHashMap<>(f);
        feed.put("uuid", uid);
        feed.put("alias", name);
        feed.put("url", legacyUrl(f));
        feed.put("active", true);
        Map<String, Object> v = Json.map("uuid", uid, "alias", name, "active", true,
                "thumbnail", Json.str(f, "thumbnail", ""), "classification", Json.str(f, "classification", ""),
                "feeds", new ArrayList<>(List.of(feed)));
        String err = clean(v);
        if (err != null) {
            throw new HttpException(400, err);
        }
        v.put("owner", old != null ? Json.str(old, "owner", id.name()) : id.name());
        v.put("groups", old != null ? Json.strings(old, "groups") : new ArrayList<>(api.writeGroups(id)));
        videos.put(uid, v);
        return uid;
    }

    /** The host of a feed url with its sign-in, as the address field holds it. */
    private static String addressOf(java.net.URI u) {
        if (u == null || u.getHost() == null) {
            return "";
        }
        return u.getRawUserInfo() == null ? u.getHost() : u.getRawUserInfo() + "@" + u.getHost();
    }

    private static String pathOf(java.net.URI u) {
        if (u == null) {
            return "";
        }
        return u.getRawQuery() == null ? u.getRawPath() : u.getRawPath() + "?" + u.getRawQuery();
    }

    private static String schemeOf(java.net.URI u) {
        return u == null ? "rtsp" : u.getScheme();
    }

    private static long portOf(java.net.URI u) {
        if (u == null) {
            return 0;
        }
        return u.getPort() > 0 ? u.getPort() : DEFAULT_PORTS.getOrDefault(u.getScheme().toLowerCase(java.util.Locale.ROOT), 0);
    }

    private Response vcmGet(Request q) {
        Identity id = Api.who(q);
        org.jtak.util.Xml root = new org.jtak.util.Xml("videoConnections");
        for (Map<String, Object> v : videos.values()) {
            if (!canSee(id, v)) {
                continue;
            }
            List<Map<String, Object>> feeds = Json.objects(api.server.liveVideo.watchable(v, id, certSerial(q)), "feeds");
            for (int i = 0; i < feeds.size(); i++) {
                Map<String, Object> f = feeds.get(i);
                Map<String, Object> named = i == 0 ? v : f;
                java.net.URI u = parseUri(Json.str(f, "url", ""));
                org.jtak.util.Xml feed = root.add("feed");
                feed.add("protocol").text = Json.str(f, "protocol", schemeOf(u));
                feed.add("alias").text = Json.str(named, "alias", Json.str(v, "alias", ""));
                feed.add("uid").text = Json.str(named, "uuid", "");
                feed.add("address").text = Json.str(f, "address", addressOf(u));
                feed.add("port").text = Long.toString(Json.num(f, "port", portOf(u)));
                feed.add("roverPort").text = Json.str(f, "roverPort", "-1");
                feed.add("ignoreEmbeddedKLV").text = Json.str(f, "ignoreEmbeddedKLV", "false");
                feed.add("preferredMacAddress").text = Json.str(f, "preferredMacAddress", "");
                feed.add("preferredInterfaceAddress").text = Json.str(f, "preferredInterfaceAddress", "");
                feed.add("path").text = Json.str(f, "path", pathOf(u));
                feed.add("buffer").text = Json.str(f, "buffer", "");
                feed.add("timeout").text = Json.str(f, "timeout", "10000");
                feed.add("rtspReliable").text = Json.str(f, "rtspReliable", "1");
            }
        }
        return Response.xml("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" + root);
    }

    private static java.net.URI parseUri(String s) {
        try {
            return new java.net.URI(s);
        } catch (java.net.URISyntaxException e) {
            return null;
        }
    }

    private Response vcmPost(Request q) throws IOException {
        org.jtak.util.Xml root;
        try {
            root = org.jtak.util.Xml.parse(q.body(1 << 20));
        } catch (RuntimeException e) {
            return Response.text(400, "invalid XML");
        }
        List<org.jtak.util.Xml> feeds = root.name.equals("feed") ? List.of(root) : root.all("feed");
        if (feeds.isEmpty()) {
            feeds = List.of(root);
        }
        Identity id = Api.who(q);
        for (org.jtak.util.Xml fx : feeds) {
            Map<String, Object> f = new java.util.LinkedHashMap<>();
            for (String k : LEGACY_FIELDS) {
                org.jtak.util.Xml c = fx.child(k);
                if (c != null && !c.text.isBlank()) {
                    f.put(k, k.equals("port") ? (Object) parseLong(c.text.strip()) : c.text.strip());
                }
            }
            org.jtak.util.Xml uid = fx.child("uid");
            org.jtak.util.Xml alias = fx.child("alias");
            if (hasSource(f)) {
                saveLegacy(id, f, uid == null ? "" : uid.text.strip(), alias == null ? "" : alias.text.strip());
            }
        }
        return Response.empty(200);
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private Response vcuPost(Request q) throws IOException {
        Map<String, String> p = formParams(q);
        Map<String, Object> f = new java.util.LinkedHashMap<>();
        for (String k : LEGACY_FIELDS) {
            String v = p.getOrDefault(k, "");
            if (!v.isBlank()) {
                f.put(k, k.equals("port") ? (Object) parseLong(v.strip()) : v.strip());
            }
        }
        f.put("thumbnail", p.getOrDefault("thumbnail", ""));
        f.put("classification", p.getOrDefault("classification", ""));
        String uid = p.getOrDefault("uuid", p.getOrDefault("feedId", ""));
        return Response.ok(saveLegacy(Api.who(q), f, uid, p.getOrDefault("alias", "")));
    }

    private Response vcmDelete(Request q) throws IOException {
        Map<String, String> p = formParams(q);
        String uid = p.getOrDefault("id", p.getOrDefault("uid", p.getOrDefault("feedId", "")));
        Map<String, Object> old = videos.get(uid);
        Identity id = Api.who(q);
        if (old == null || !canSee(id, old)) {
            return Response.text(404, "no such video feed");
        }
        if (!canEdit(id, old)) {
            return Response.text(403, "only the creator or an administrator can delete this feed");
        }
        videos.delete(uid);
        return Response.empty(200);
    }

    /** Sends a video feed to contacts as a b-i-v event. */
    private Response vcsPost(Request q) throws IOException {
        Map<String, String> p = formParams(q);
        Map<String, Object> v = videos.get(p.getOrDefault("feedId", ""));
        if (v == null || !canSee(Api.who(q), v)) {
            return Response.text(404, "no such video feed");
        }
        List<Map<String, Object>> feeds = Json.objects(v, "feeds");
        if (feeds.isEmpty()) {
            return Response.text(400, NO_FEED);
        }
        org.jtak.cot.CotEvent e = videoEvent(api.server.liveVideo.shared(v, Api.who(q), certSerial(q)));
        org.jtak.util.Xml marti = e.detail.add("marti");
        int n = 0;
        for (String c : p.getOrDefault("contacts", "").split("[|,]")) {
            String t = c.strip();
            if (t.isEmpty()) {
                continue;
            }
            marti.add("dest").attr(api.isConnected(t) ? "uid" : "callsign", t);
            n++;
        }
        if (n == 0) {
            return Response.text(400, "contacts are required");
        }
        api.server.broker.route(api.messageFrom(Api.who(q), e));
        return Response.empty(200);
    }

    /** The b-i-v event that puts a video feed on clients' maps and in their video lists. */
    org.jtak.cot.CotEvent videoEvent(Map<String, Object> v) {
        Map<String, Object> f = Json.objects(v, "feeds").getFirst();
        org.jtak.cot.CotEvent e = org.jtak.cot.CotEvent.create(Json.str(v, "uuid", ""), "b-i-v", VIDEO_ANNOUNCE_STALE_SECONDS);
        e.how = "m-g";
        double lat = PointStyle.parse(Json.str(f, "latitude", ""));
        double lon = PointStyle.parse(Json.str(f, "longitude", ""));
        if (Geo.isOnGlobe(lat, lon)) {
            e.lat = lat;
            e.lon = lon;
        }
        String alias = Json.str(v, "alias", Json.str(v, "uuid", ""));
        java.net.URI u = parseUri(Json.str(f, "url", ""));
        e.detail.add("contact").attr("callsign", alias);
        e.detail.add("__video").attr("url", Json.str(f, "url", "")).add("ConnectionEntry")
                .attr("networkTimeout", Json.str(f, "timeout", "12000")).attr("uid", Json.str(v, "uuid", ""))
                .attr("path", Json.str(f, "path", pathOf(u)))
                .attr("protocol", Json.str(f, "protocol", schemeOf(u)))
                .attr("bufferTime", Json.str(f, "buffer", "-1"))
                .attr("address", Json.str(f, "address", addressOf(u)))
                .attr("port", Long.toString(Json.num(f, "port", portOf(u))))
                .attr("roverPort", Json.str(f, "roverPort", "-1")).attr("rtspReliable", Json.str(f, "rtspReliable", "0"))
                .attr("ignoreEmbeddedKLV", Json.str(f, "ignoreEmbeddedKLV", "false")).attr("alias", alias);
        return e;
    }

    private Response dashVideos(Request q) {
        Identity id = Api.who(q);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> v : videos.values()) {
            if (canSee(id, v)) {
                List<Map<String, Object>> feeds = Json.objects(v, "feeds");
                out.add(Json.map("feed", v, "url", feeds.isEmpty() ? "" : Json.str(feeds.getFirst(), "url", "")));
            }
        }
        return Response.json(out);
    }

    private Response dashVideoCreate(Request q) throws IOException {
        Identity id = Api.who(q);
        Map<String, Object> b = Json.parseObject(q.bodyText());
        String url = Json.str(b, "url", "").strip();
        if (url.isEmpty()) {
            return Response.json(400, Json.map("error", "a stream URL is required"));
        }
        java.net.URI u = parseUri(url);
        String alias = Json.str(b, "alias", "").strip();
        if (alias.isEmpty()) {
            alias = url;
            if (u != null && u.getRawPath() != null && u.getRawPath().length() > 1) {
                alias = u.getRawPath().substring(1);
            } else if (u != null && u.getHost() != null) {
                alias = u.getHost();
            }
        }
        List<String> groups = Json.strings(b, "groups");
        if (groups.isEmpty()) {
            groups = new ArrayList<>(api.writeGroups(id));
        } else if (!groups.stream().allMatch(g -> api.mayStoreIn(id, g))) {
            return Response.json(403, Json.map("error", "you can only share video with your own groups"));
        }
        String uuid = UUID.randomUUID().toString();
        Map<String, Object> feed = Json.map("uuid", uuid + "-feed", "alias", alias, "url", url, "active", true,
                "latitude", Json.str(b, "latitude", ""), "longitude", Json.str(b, "longitude", ""));
        Map<String, Object> v = Json.map("uuid", uuid, "alias", alias, "active", true, "feeds", new ArrayList<>(List.of(feed)));
        String err = clean(v);
        if (err != null) {
            return Response.json(400, Json.map("error", err));
        }
        v.put("owner", id.name());
        v.put("groups", groups);
        videos.put(uuid, v);
        return Response.json(v);
    }

    private Response dashVideoShare(Request q) {
        Map<String, Object> v = videos.get(q.param("uid"));
        if (v == null || !canSee(Api.who(q), v)) {
            return Response.json(404, Json.map("error", "video not found"));
        }
        if (Json.objects(v, "feeds").isEmpty()) {
            return Response.json(400, Json.map("error", NO_FEED));
        }
        List<String> groups = Json.strings(v, "groups");
        org.jtak.cot.CotEvent e = videoEvent(api.server.liveVideo.shared(v, Api.who(q), certSerial(q)));
        org.jtak.core.Message m = new org.jtak.core.Message(e, null, new java.util.LinkedHashSet<>(groups));
        m.everyone = groups.isEmpty();
        m.noCache = true;
        api.server.broker.publish(m);
        return Response.json(Json.map("ok", true));
    }
}
