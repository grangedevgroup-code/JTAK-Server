package org.jtak.api;

import org.jtak.Config;
import org.jtak.Server;
import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.core.Readers;
import org.jtak.http.HttpException;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.http.WebSocket;
import org.jtak.store.History;
import org.jtak.util.Failures;
import org.jtak.util.Hosts;
import org.jtak.util.Json;
import org.jtak.util.Oldest;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Authenticates HTTP requests, checks access levels and dispatches to the route handlers. */
public final class Api {
    private static final Logger LOG = Logger.getLogger(Api.class.getName());
    public static final String PUBLIC = "public";
    public static final String USER = "user";
    public static final String SIGNED_IN = "signed-in";
    /** Signed in with every step the account asks for, as making credentials or changing sign-in settings needs. */
    public static final String FULL_SIGN_IN = "full-sign-in";
    public static final String ADMIN = "admin";
    static final String SESSION_COOKIE = "JTAKSESSION";
    /** The attribute of a request with the mark of the password it was signed in with. */
    private static final String PASSWORD_MARK = "passwordMark";
    private static final SecureRandom RNG = new SecureRandom();
    static final int MAX_SESSIONS_PER_USER = 1000;
    static final long SESSION_SECONDS = Duration.ofHours(12).toSeconds();

    final Server server;
    java.time.InstantSource clock = java.time.InstantSource.system();
    final Router router = new Router();
    final Map<String, Session> sessions = new ConcurrentHashMap<>();

    private static final Set<String> BROWSER_SIGN_INS = Set.of("certificate", "basic", "session");

    record Session(Identity identity, Instant expires) {
    }

    final UserSockets sockets;
    final DeviceProfileRoutes profiles = new DeviceProfileRoutes(this);
    final ProfileItemRoutes profileItems = new ProfileItemRoutes(this);

    public Api(Server server) {
        this.server = server;
        server.directory.onPasswordChanged(this::endSessions);
        this.sockets = new UserSockets(server, this::isStillSignedIn);
        new MartiRoutes(this).register(router);
        new SyncRoutes(this).register(router);
        new MissionRoutes(this).register(router);
        new InputRoutes(this).register(router);
        new AccountRoutes(this).register(router);
        new DevicePropertyRoutes(this).register(router);
        new ConfigRoutes(this).register(router);
        new ExtraRoutes(this).register(router);
        new IconRoutes(this).register(router);
        new MarkerRoutes(this).register(router);
        new DrawingRoutes(this).register(router);
        new AuthVideoRoutes(this).register(router);
        new FederationRoutes(this).register(router);
        profiles.register(router);
        new RetentionRoutes(this).register(router);
        new ControlRoutes(this, org.jtak.agent.ReleaseSignature.releaseKey()).register(router);
        new TlsRoutes(this).register(router);
        new AdminRoutes(this).register(router);
        registration.register(router);
        new MapRoutes(this).register(router);
        new DataApiRoutes(this).register(router);
        new DashApiRoutes(this).register(router);
        profileItems.register(router);
        new ChatRoutes(this).register(router);
        new LegacyRoutes(this).register(router);
        new StreamSocketRoutes(this).register(router);
        new CallRoutes(this).register(router);
        pluginRoutes.register(router);
        OpsRoutes ops = new OpsRoutes(this);
        ops.register(router);
        server.cloudWatch.samples = ops::samples;
        new OpenApi(router, server.version).register(router);
        new WebRoutes().register(router);
    }

    final PluginRoutes pluginRoutes = new PluginRoutes(this);
    final RegistrationRoutes registration = new RegistrationRoutes(this);

    public Router router() {
        return router;
    }

    Config config() {
        return server.config();
    }

    public Response handle(Request r) {
        org.jtak.core.Audit.context("", r.remote);
        try {
            return route(r);
        } finally {
            org.jtak.core.Audit.clearContext();
        }
    }

    private Response route(Request r) {
        Router.Match m = router.match(r.method, r.path);
        if (m.route() == null) {
            if (!m.allowed().isEmpty()) {
                return Response.text(405, "method not allowed").header("Allow", String.join(", ", m.allowed()));
            }
            return Response.text(404, "not found");
        }
        r.params.putAll(m.params());
        String access = m.route().access();
        if (!access.equals(PUBLIC)) {
            Response denied = guard(r, access);
            if (denied != null) {
                return denied;
            }
        } else {
            r.attrs.put("identity", null);
        }
        try {
            return m.route().handler().handle(r);
        } catch (HttpException e) {
            return Response.text(e.status, e.getMessage());
        } catch (IllegalArgumentException | org.jtak.util.Json.ParseException | org.jtak.util.Xml.XmlException
                | org.jtak.http.Multipart.FormatException e) {
            return Response.text(400, e.getMessage());
        } catch (Exception e) {
            LOG.log(Level.WARNING, "request failed: " + r.method + " " + r.path, e);
            return server.isDiskFull()
                    ? Response.text(507, "the disk of the server is full; free some disk space and try again")
                    : Response.text(500, "internal server error");
        }
    }

    static Response challenge(Request r) {
        Response res = Response.text(401, "sign in required");
        // The server's own pages say that themselves, and this header would open the browser's password window over them.
        boolean isFromOwnPage = r.path.startsWith("/api/") || r.path.equals("/locate/api");
        return isFromOwnPage ? res : res.header("WWW-Authenticate", "Basic realm=\"JTAK\"");
    }

    private static boolean sameOrigin(Request r) {
        String origin = r.header("origin");
        String host = r.header("host");
        if (origin == null) {
            String ref = r.header("referer");
            if (ref == null) {
                return r.header("x-requested-with") != null;
            }
            origin = ref;
        }
        if (host == null) {
            return false;
        }
        String o = origin.replaceFirst("^https?://", "");
        int slash = o.indexOf('/');
        if (slash >= 0) {
            o = o.substring(0, slash);
        }
        return o.equalsIgnoreCase(host);
    }

    /** Works out who sent a request from its certificate, credentials or session, or null when unknown. */
    Identity identify(Request r) {
        if (r.clientCert != null) {
            Identity id = server.directory.identityFor(r.clientCert);
            if (id != null) {
                r.attrs.put("via", "certificate");
                return id;
            }
            return null;
        }
        String auth = r.header("authorization");
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)
                && auth.substring(7).strip().startsWith(org.jtak.auth.Tokens.PREFIX)) {
            String user = server.tokens.userFor(auth.substring(7).strip());
            org.jtak.auth.Directory.User u = user == null ? null : server.directory.user(user);
            if (u == null || u.disabled()) {
                return null;
            }
            r.attrs.put("via", "token");
            return server.directory.identity(u, "token");
        }
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            Map<String, Object> claims = server.oauth.check(auth.substring(7).strip(), "access");
            if (claims != null) {
                Identity id = server.directory.signedIn(org.jtak.util.Json.str(claims, "sub", ""), "oauth");
                if (id == null) {
                    return null;
                }
                r.attrs.put("via", "oauth");
                return server.accounts.usesSecondStep(id.name()) ? id.withoutAdmin() : id;
            }
            if (server.oidc.usable()) {
                try {
                    Identity id = server.oidc.identity(auth.substring(7).strip());
                    r.attrs.put("via", "oauth");
                    return id;
                } catch (java.io.IOException | java.security.GeneralSecurityException | IllegalArgumentException e) {
                    LOG.fine("outside token refused: " + Failures.reason(e));
                    return null;
                }
            }
        }
        if (auth != null && auth.regionMatches(true, 0, "Basic ", 0, 6)) {
            try {
                String dec = new String(Base64.getDecoder().decode(auth.substring(6).trim()), StandardCharsets.UTF_8);
                int c = dec.indexOf(':');
                if (c > 0 && r.path.startsWith("/Marti/api/tls/")
                        && dec.substring(c + 1).startsWith(org.jtak.auth.Tokens.PREFIX)) {
                    String user = server.tokens.enrollmentUser(dec.substring(c + 1));
                    org.jtak.auth.Directory.User u = user == null || !user.equalsIgnoreCase(dec.substring(0, c))
                            ? null : server.directory.user(user);
                    if (u != null && !u.disabled()) {
                        r.attrs.put("via", "enrollment token");
                        return server.directory.identity(u, "token");
                    }
                }
                if (c > 0) {
                    String passwordMark = server.directory.passwordMark(dec.substring(0, c));
                    Identity id = server.directory.authenticate(dec.substring(0, c), dec.substring(c + 1));
                    if (id != null) {
                        r.attrs.put("via", "basic");
                        r.attrs.put(PASSWORD_MARK, passwordMark);
                        return id;
                    }
                }
            } catch (IllegalArgumentException e) {
                return null;
            }
            return null;
        }
        String sid = r.cookies().get(SESSION_COOKIE);
        if (sid != null) {
            Session s = sessions.get(sid);
            Identity id = s != null && s.expires.isAfter(clock.instant()) ? current(s.identity) : null;
            if (id != null) {
                r.attrs.put("via", "session");
                return id;
            }
            sessions.remove(sid);
        }
        Config c = config();
        if (c.allowAnonymous && !r.secure && r.localPort == c.httpPort) {
            r.attrs.put("via", "anonymous");
            return Identity.anonymous(c.anonymousGroup);
        }
        return null;
    }

    /** The identity a session stands for now, or null when its account is gone or disabled. */
    Identity current(Identity id) {
        org.jtak.auth.Directory.User u = server.directory.user(id.name());
        if (u == null) {
            return switch (id.via()) {
                case "password" -> null;
                case "ldap" -> server.directory.refreshed(id);
                default -> server.directory.switched(id);
            };
        }
        return u.disabled() ? null : server.directory.identity(u, id.via());
    }

    /** True when a request signed in with a password or its OAuth token and skipped the account's second step. */
    boolean skippedSecondStep(Request r, Identity id) {
        Object via = r.attrs.get("via");
        return ("basic".equals(via) || "oauth".equals(via)) && server.accounts.usesSecondStep(id.name());
    }

    /** Ends every dashboard session of a user. */
    void endSessions(String user) {
        sessions.values().removeIf(s -> s.identity.name().equalsIgnoreCase(user));
    }

    String newSession(Identity id) {
        server.audit.record("signin.session", org.jtak.util.Json.map("user", id.name(), "via", id.via()));
        byte[] b = new byte[32];
        RNG.nextBytes(b);
        String sid = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        Instant now = clock.instant();
        sessions.values().removeIf(s -> s.expires.isBefore(now));
        Oldest.removeAbove(MAX_SESSIONS_PER_USER - 1, sessions, s -> s.identity.name().equalsIgnoreCase(id.name()), Session::expires);
        sessions.put(sid, new Session(id, now.plusSeconds(SESSION_SECONDS)));
        return sid;
    }

    /** Starts a dashboard session, or returns null when the password changed after this mark was read. */
    String newSession(Identity id, String passwordMark) {
        String sid = newSession(id);
        // A password that changes after this check ends the session together with the others.
        if (passwordMark.equals(server.directory.passwordMark(id.name()))) {
            return sid;
        }
        sessions.remove(sid);
        return null;
    }

    void endSession(Request r) {
        String sid = r.cookies().get(SESSION_COOKIE);
        if (sid != null) {
            sessions.remove(sid);
        }
    }

    String sessionCookie(Request r, String sid, long maxAge) {
        return SESSION_COOKIE + "=" + sid + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + maxAge
                + (r.secure ? "; Secure" : "");
    }

    /** Wraps a handler so urlencoded form fields also count as query parameters. */
    static org.jtak.http.Router.Handler formAsQuery(org.jtak.http.Router.Handler h) {
        return q -> {
            for (Map.Entry<String, List<String>> e : q.form().entrySet()) {
                q.query.computeIfAbsent(e.getKey(), k -> new java.util.ArrayList<>()).addAll(e.getValue());
            }
            return h.handle(q);
        };
    }

    /** True while the password, token, certificate or session that a request was signed in with still counts. */
    boolean isStillSignedIn(Request r) {
        if ("basic".equals(r.attrs.get("via"))) {
            // Checking the password itself again takes long enough for a new connection to miss events.
            return server.directory.passwordMark(who(r).name()).equals(r.attrs.get(PASSWORD_MARK));
        }
        return identify(r) != null;
    }

    /** Checks a request against an access level, storing its identity, and returns the refusal or null. */
    Response guard(Request r, String access) {
        Identity id = identify(r);
        if (id == null) {
            return challenge(r);
        }
        org.jtak.core.Audit.actor(id.name());
        if (!access.equals(USER) && id.anonymous()) {
            return challenge(r);
        }
        if (access.equals(FULL_SIGN_IN) && skippedSecondStep(r, id)) {
            server.audit.record("access.denied", org.jtak.util.Json.map("method", r.method, "path", r.path));
            return Response.text(403, "this account uses two-step sign-in; sign in on the dashboard with the second step");
        }
        if (access.equals(ADMIN) && !id.admin()) {
            server.audit.record("access.denied", org.jtak.util.Json.map("method", r.method, "path", r.path));
            return Response.text(403, "administrator access is required");
        }
        if (refusedAsCrossSite(r, id)) {
            return Response.text(403, "cross-site request refused");
        }
        r.attrs.put("identity", id);
        if (!id.anonymous()) {
            r.signedIn();
        }
        return null;
    }

    // A browser adds a certificate, a saved password or a session to any website's requests, but never a token.
    private static boolean refusedAsCrossSite(Request r, Identity id) {
        String via = String.valueOf(r.attrs.get("via"));
        boolean changesData = !r.method.equals("GET") && !r.method.equals("HEAD");
        if (id.anonymous() || !BROWSER_SIGN_INS.contains(via) || !changesData && !WebSocket.isUpgrade(r)) {
            return false;
        }
        return r.fromAnotherSite() || changesData && via.equals("session") && !sameOrigin(r);
    }

    static boolean isOwnAccount(Request q, String name) {
        return Directory.isSameName(who(q).name(), name);
    }

    /** Refuses a change with which administrators would lock themselves out, so that one who can sign in always remains. */
    static void keepsOwnAccess(Request q, String name, boolean isAdmin, boolean isDisabled) {
        if (!isOwnAccount(q, name)) {
            return;
        }
        if (isDisabled) {
            throw new IllegalArgumentException("you cannot disable your own account");
        }
        if (!isAdmin) {
            throw new IllegalArgumentException("you cannot remove your own administrator access");
        }
    }

    static Identity who(Request r) {
        return (Identity) r.attrs.get("identity");
    }

    /** The host name the client used, for building links back to this server. */
    String hostOf(Request r) {
        String h = r.header("host");
        if (h == null || h.isBlank()) {
            return server.publicHost();
        }
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            return end > 0 ? h.substring(1, end) : server.publicHost();
        }
        int colon = h.lastIndexOf(':');
        String host = colon > 0 ? h.substring(0, colon) : h;
        return host.matches("[A-Za-z0-9.\\-]{1,253}") ? host : server.publicHost();
    }

    /** The start of links sent to people who did not ask for them, which never repeats an unknown host name. */
    String trustedBaseUrl(Request r) {
        String host = hostOf(r);
        if (server.hostNames().stream().anyMatch(host::equalsIgnoreCase)) {
            return baseUrl(r);
        }
        return (r.secure ? "https://" : "http://") + org.jtak.util.Hosts.forUrl(server.publicHost()) + ":" + r.localPort;
    }

    /** Where a device downloads a file it is offered, on the port where its certificate signs it in. */
    String offeredFileUrl(Request r, String hash) {
        String path = "/Marti/sync/content?hash=" + hash;
        int port = config().httpsPort;
        if (port == 0) {
            return trustedBaseUrl(r) + path;
        }
        String used = hostOf(r);
        boolean isKnown = server.hostNames().stream().anyMatch(used::equalsIgnoreCase);
        String host = isKnown && !Hosts.isLoopback(used) ? used : server.publicHost();
        return "https://" + Hosts.forUrl(host) + ":" + port + path;
    }

    String baseUrl(Request r) {
        String h = r.header("host");
        if (h == null || !h.matches("[A-Za-z0-9.\\-:\\[\\]]{1,260}")) {
            h = server.publicHost() + ":" + (r.secure ? r.localPort : config().httpPort);
        }
        return (r.secure ? "https://" : "http://") + h;
    }

    /** Refuses a new LDAP address without its password, so the saved one never goes to a server it was not entered for. */
    static void checkLdapAddress(List<String> before, Config after, boolean isNewPassword) {
        if (!isNewPassword && !after.ldapBindPassword.isEmpty() && !before.containsAll(after.ldapUrls)) {
            throw new IllegalArgumentException("the LDAP address changed, so enter the bind password again");
        }
    }

    /** The groups that can see what this identity stores, which stay the person's own when all of them are turned off. */
    List<String> writeGroups(Identity id) {
        return id.storageGroups(config().anonymousGroup);
    }

    // The groups that receive a live message from this identity, which is nobody when all of them are turned off.
    Set<String> sendGroups(Identity id) {
        return id.inGroups();
    }

    /** A time from a request, or the default when it is blank, refusing text that is not a time. */
    static Instant requestTime(String text, Instant whenBlank) {
        if (text == null || text.isBlank()) {
            return whenBlank;
        }
        Instant t = org.jtak.cot.CotEvent.timeOrNull(text.strip());
        if (t == null) {
            throw new org.jtak.http.HttpException(400, "a time must look like 2026-01-31T12:00:00Z");
        }
        return t;
    }

    // The signed-in user of the device with this uid, or its last one while it is offline, or an empty string when unknown.
    String deviceUser(String uid) {
        org.jtak.core.Client c = server.broker.byUid(uid);
        if (c != null) {
            return c.identity().anonymous() ? "" : c.identity().name();
        }
        return server.history.latestUser(uid);
    }

    /** The newest event of a uid that a person may see, from live traffic or else from history, or null. */
    org.jtak.cot.CotEvent latestVisible(String uid, Identity id) {
        org.jtak.core.Message live = server.broker.latest(uid, m -> m.visibleTo(id));
        if (live != null) {
            return live.event;
        }
        History.Entry stored = server.history.latest(uid, readableBy(id));
        return stored == null ? null : stored.event();
    }

    /** Ends an alert the caller can see and takes it off the map, returning false when none was active. */
    boolean endAlert(Request q) {
        String uid = q.param("uid");
        boolean wasActive = server.broker.cancelRepeat(uid, who(q));
        if (wasActive) {
            server.history.forget(uid, e -> mayRead(who(q), e));
        }
        return wasActive;
    }

    /** A message the server sends for a caller, which only the caller's groups can see. */
    org.jtak.core.Message messageFrom(Identity id, org.jtak.cot.CotEvent e) {
        org.jtak.core.Message m = new org.jtak.core.Message(e, null, sendGroups(id));
        m.author = id;
        return m;
    }

    /** Sends a message to these devices, on whichever server of a cluster they are connected. */
    void sendToDevices(Set<String> uids, org.jtak.core.Message m) {
        Set<String> notHere = new LinkedHashSet<>();
        for (String uid : uids) {
            org.jtak.core.Client c = server.broker.byUid(uid);
            if (c == null) {
                notHere.add(uid);
            } else if (c != m.from) {
                c.send(m);
            }
        }
        server.cluster.sendTo(notHere, m.event);
    }

    /** True when a device with this uid is connected to this server or to another one of its cluster. */
    boolean isConnected(String uid) {
        return server.broker.byUid(uid) != null || server.cluster.callsignElsewhere(uid) != null;
    }

    /** The callsign of a connected device, or an empty string when it is not connected. */
    String callsign(String uid) {
        org.jtak.core.Client c = server.broker.byUid(uid);
        return c != null ? c.callsign : java.util.Objects.requireNonNullElse(server.cluster.callsignElsewhere(uid), "");
    }

    /** The uid of a connected device given its uid or callsign, or the text itself when there is no such device. */
    String deviceUid(String contact) {
        if (isConnected(contact)) {
            return contact;
        }
        org.jtak.core.Client c = server.broker.byCallsign(contact);
        return c != null ? c.uid : java.util.Objects.requireNonNullElse(server.cluster.uidElsewhere(contact), contact);
    }

    // True when the identity may store something for the members of this group to see.
    boolean mayStoreIn(Identity id, String group) {
        return id.admin() || isIn(id, group);
    }

    // True for the groups of this identity, or for the one of people who are not signed in when it has none.
    boolean isIn(Identity id, String group) {
        return id.allGroups().contains(group) || writeGroups(id).contains(group);
    }

    // The file record with this uid or content hash that the identity may see, or null when there is none.
    Map<String, Object> visibleFile(Identity id, String key) {
        return server.files.get(key, rec -> visible(id, Json.strings(rec, "groups"), Json.str(rec, "submitter", "")));
    }

    // True when the identity may replace or change this file record.
    static boolean mayChangeFile(Identity id, Map<String, Object> rec) {
        return id.admin() || !id.anonymous() && id.name().equals(Json.str(rec, "submitter", ""));
    }

    /** Tells which stored events a person may see. */
    static java.util.function.Predicate<History.Entry> readableBy(Identity id) {
        return e -> mayRead(id, e);
    }

    /** True when the person may see this stored event. */
    static boolean mayRead(Identity id, History.Entry e) {
        return id.admin() || (e.readers() == null ? visible(id, List.copyOf(e.groups()), null) : Readers.include(e.readers(), id));
    }

    /** True when the person may see this line of the event log. */
    static boolean mayReadRecord(Identity id, Map<String, Object> rec) {
        List<String> readers = id.admin() ? null : History.readers(rec);
        return readers == null ? visible(id, Json.strings(rec, "groups"), null) : Readers.include(readers, id);
    }

    /** True when the identity may see something stored with these groups. */
    static boolean visible(Identity id, List<String> groups, String owner) {
        if (id == null) {
            return false;
        }
        if (id.admin() || groups.isEmpty() || (!id.anonymous() && id.name().equals(owner))) {
            return true;
        }
        for (String g : groups) {
            if (id.outGroups().contains(g) || id.inGroups().contains(g)) {
                return true;
            }
        }
        return false;
    }
}
