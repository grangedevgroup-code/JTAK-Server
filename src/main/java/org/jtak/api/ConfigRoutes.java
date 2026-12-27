package org.jtak.api;

import org.jtak.Config;
import org.jtak.auth.Identity;
import org.jtak.core.Qos;
import org.jtak.core.Sequences;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.util.Json;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.PUBLIC;
import static org.jtak.api.Api.USER;

/** The official QoS, security and authentication config, server config and small utility APIs. */
final class ConfigRoutes {
    // Client certificates may be valid for up to ten years.
    private static final int MAX_VALIDITY_DAYS = 3650;
    private final Api api;
    private final Sequences sequences = new Sequences();

    ConfigRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("GET", "/Marti/api/qos/conf", ADMIN, q -> qosConf());
        for (String which : List.of("delivery", "read", "dos")) {
            r.add("PUT", "/Marti/api/qos/" + which + "/enable", ADMIN, q -> qosEnable(q, which));
            r.add("GET", "/Marti/api/qos/ratelimit/" + which + "/active", ADMIN, q -> qosActive(which));
        }
        r.add("PUT", "/Marti/api/qos/delivery/set", ADMIN, q -> qosSet(q, true));
        r.add("PUT", "/Marti/api/qos/read/set", ADMIN, q -> qosSet(q, false));

        r.add("GET", "/Marti/api/security/config", ADMIN, q -> securityConfig());
        r.add("PUT", "/Marti/api/security/config", ADMIN, this::putSecurityConfig);
        r.add("GET", "/Marti/api/authentication/config", ADMIN, q -> authConfig());
        r.add("PUT", "/Marti/api/authentication/config", ADMIN, this::putAuthConfig);
        r.add("POST", "/Marti/api/authentication/config", ADMIN, q -> testAuthConfig());
        r.add("GET", "/Marti/api/security/verifyConfig", ADMIN, q -> Response.apiResult("verifyConfig?",
                "Successfully verified config"));
        r.add("GET", "/Marti/api/security/isSecure", PUBLIC, q -> Response.json(api.config().tlsPort > 0 && api.config().httpsPort > 0));

        r.add("GET", "/Marti/api/config", ADMIN, q -> Response.apiResult("com.bbn.marti.config.Configuration", publicConfig()));
        r.add("GET", "/Marti/api/cachedConfig", ADMIN, q -> Response.apiResult("com.bbn.marti.config.Configuration", publicConfig()));
        r.add("GET", "/Marti/api/cachedInputConfig", ADMIN, q -> Response.apiResult("com.bbn.marti.config.Input", inputs()));
        r.add("GET", "/Marti/api/ver", PUBLIC, q -> Response.ok(api.server.version));
        r.add("GET", "/Marti/api/groupprefix", USER, q -> Response.apiResult("java.lang.String", api.config().ldapGroupPrefix));
        r.add("GET", "/Marti/api/sync/sequence/{key}", USER, this::nextInSequence);
        r.add("GET", "/Marti/api/repeater/remove/{uid}", USER, q -> Response.json(api.endAlert(q)));
        r.add("POST", "/locate/api", USER, this::locate);
        r.add("GET", "/Marti/api/cot", USER, this::cotByUids);
    }

    private Response nextInSequence(Request q) {
        String name = q.param("key");
        if (name.length() > Sequences.MAX_NAME_CHARS) {
            return Response.text(400, "the name of a sequence has up to 256 characters");
        }
        Identity who = Api.who(q);
        long next = sequences.next(name, who.anonymous() ? "" : who.name());
        return next == 0 ? Response.text(409, "you already started 1000 sequences; use one of them") : Response.ok(Long.toString(next));
    }

    private Response qosConf() {
        return Response.apiResult("com.bbn.marti.config.Qos", api.server.qos.officialJson());
    }

    private Response qosEnable(Request q, String which) throws IOException {
        String body = q.bodyText().strip();
        Object v = body.isEmpty() ? null : Json.parse(body);
        if (!(v instanceof Boolean on)) {
            return Response.text(400, "send true or false");
        }
        api.server.qos.update(s ->
                switch (which) {
                    case "delivery" ->
                            new Qos.Settings(
                                    on,
                                    s.deliveryRules(),
                                    s.readEnabled(),
                                    s.readRules(),
                                    s.dosEnabled(),
                                    s.dosIntervalSeconds(),
                                    s.dosRules());
                    case "read" ->
                            new Qos.Settings(
                                    s.deliveryEnabled(),
                                    s.deliveryRules(),
                                    on,
                                    s.readRules(),
                                    s.dosEnabled(),
                                    s.dosIntervalSeconds(),
                                    s.dosRules());
                    default ->
                            new Qos.Settings(
                                    s.deliveryEnabled(),
                                    s.deliveryRules(),
                                    s.readEnabled(),
                                    s.readRules(),
                                    on,
                                    s.dosIntervalSeconds(),
                                    s.dosRules());
                });
        return Response.apiResult("java.lang.Boolean", on);
    }

    private Response qosSet(Request q, boolean delivery) throws IOException {
        List<Qos.Rule> rules;
        try {
            rules = Qos.parseRateRules(Json.parse(q.bodyText()));
        } catch (IllegalArgumentException e) {
            return Response.text(400, e.getMessage());
        }
        api.server.qos.update(s ->
                delivery
                        ? new Qos.Settings(
                                s.deliveryEnabled(),
                                rules,
                                s.readEnabled(),
                                s.readRules(),
                                s.dosEnabled(),
                                s.dosIntervalSeconds(),
                                s.dosRules())
                        : new Qos.Settings(
                                s.deliveryEnabled(),
                                s.deliveryRules(),
                                s.readEnabled(),
                                rules,
                                s.dosEnabled(),
                                s.dosIntervalSeconds(),
                                s.dosRules()));
        return qosConf();
    }

    private Response qosActive(String which) {
        Qos.Settings s = api.server.qos.settings();
        int clients = api.server.broker.clients().size();
        int out = switch (which) {
            case "delivery" -> activeLimit(s.deliveryEnabled(), s.deliveryRules(), clients);
            case "read" -> activeLimit(s.readEnabled(), s.readRules(), clients);
            default -> activeLimit(s.dosEnabled(), s.dosRules(), clients);
        };
        return Response.apiResult("java.lang.Integer", out);
    }

    // The limit in force for this many clients, or -1 when there is none.
    private static int activeLimit(boolean isOn, List<Qos.Rule> rules, int clients) {
        Qos.Rule r = Qos.active(rules, clients);
        return isOn && r != null ? r.limit() : -1;
    }

    private Response securityConfig() {
        Config c = api.config();
        return Response.apiResult("com.bbn.marti.remote.SecurityConfigInfo", Json.map(
                "keystoreFile", "certs/server.p12", "truststoreFile", "certs/ca.pem", "tlsVersion", "TLSv1.2",
                "x509Groups", true, "x509addAnon", c.allowAnonymous, "enableEnrollment", c.enrollPort > 0,
                "caType", "TAKServer", "signingKeystoreFile", "certs/ca.p12", "validityDays", c.clientDays));
    }

    private Response putSecurityConfig(Request q) throws Exception {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        long days = Json.num(m, "validityDays", api.config().clientDays);
        if (days < 1 || days > MAX_VALIDITY_DAYS) {
            return Response.text(400, "validityDays must be 1 to " + MAX_VALIDITY_DAYS);
        }
        api.server.changeConfig(c -> {
            c.allowAnonymous = Json.bool(m, "x509addAnon", c.allowAnonymous);
            c.clientDays = (int) days;
        });
        return securityConfig();
    }

    private Map<String, Object> ldapJson(Config c) {
        return Json.map("url", c.ldapUrls.getFirst(), "userString", c.ldapUserFilter,
                "updateInterval", 60, "groupPrefix", c.ldapGroupPrefix, "serviceAccountDN", c.ldapBindDn,
                "serviceAccountCredential", c.ldapBindPassword.isEmpty() ? "" : "********", "groupBaseRDN", c.ldapUserBase);
    }

    private Response authConfig() {
        Config c = api.config();
        return Response.apiResult("com.bbn.marti.remote.AuthenticationConfigInfo", c.ldapUrls.isEmpty() ? null : ldapJson(c));
    }

    private Response putAuthConfig(Request q) throws Exception {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        String url = Json.str(m, "url", "");
        if (!url.isEmpty() && !url.matches("ldaps?://[A-Za-z0-9.:\\[\\]_-]+(/.*)?")) {
            return Response.text(400, "url must start with ldap:// or ldaps://");
        }
        String cred = Json.str(m, "serviceAccountCredential", "");
        boolean isNewPassword = !cred.isEmpty() && !cred.equals("********");
        api.server.changeConfig(c -> {
            List<String> ldapUrls = c.ldapUrls;
            c.ldapUrls = url.isEmpty() ? new ArrayList<>() : new ArrayList<>(List.of(url));
            c.ldapUserFilter = Json.str(m, "userString", c.ldapUserFilter);
            c.ldapGroupPrefix = Json.str(m, "groupPrefix", c.ldapGroupPrefix);
            c.ldapBindDn = Json.str(m, "serviceAccountDN", c.ldapBindDn);
            if (isNewPassword) {
                c.ldapBindPassword = cred;
            }
            c.ldapUserBase = Json.str(m, "groupBaseRDN", c.ldapUserBase);
            Api.checkLdapAddress(ldapUrls, c, isNewPassword);
        });
        return authConfig();
    }

    private Response testAuthConfig() {
        if (api.config().ldapUrls.isEmpty()) {
            return Response.apiResult("java.lang.String", "No LDAP server is set up");
        }
        String problem = api.server.directory.ldap().problem();
        return Response.apiResult("java.lang.String", problem.isEmpty()
                ? "Connected to the LDAP server" : "Could not use the LDAP server: " + problem);
    }

    private Map<String, Object> publicConfig() {
        Map<String, Object> m = api.config().publicJson();
        Json.obj(Json.obj(m, "auth"), "ldap").put("bindPassword", "********");
        Json.obj(m, "certificates").put("password", "********");
        return m;
    }

    private List<Map<String, Object>> inputs() {
        Config c = api.config();
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(Json.map("name", "stdssl", "protocol", "tls", "port", c.tlsPort, "auth", "X_509", "archive", true));
        out.add(Json.map("name", "stdtcp", "protocol", "stcp", "port", c.tcpPort, "auth", "ANONYMOUS", "archive", true));
        out.add(Json.map("name", "stdudp", "protocol", "udp", "port", c.udpPort, "auth", "ANONYMOUS", "archive", true));
        return out;
    }

    private Response locate(Request q) {
        double lat;
        double lon;
        try {
            lat = Double.parseDouble(q.query("latitude", ""));
            lon = Double.parseDouble(q.query("longitude", ""));
        } catch (NumberFormatException e) {
            return Response.text(400, "latitude and longitude are required numbers");
        }
        if (!org.jtak.util.Geo.isOnGlobe(lat, lon)) {
            return Response.text(400, "latitude or longitude out of range");
        }
        String name = q.query("name", "Locate").strip();
        CotEvent e = CotEvent.create("LOCATE-" + java.util.UUID.randomUUID(), "b-m-p-s-p-loc", 3600);
        e.lat = lat;
        e.lon = lon;
        e.detail.add("contact").attr("callsign", name.isEmpty() ? "Locate" : name);
        String remarks = q.query("remarks", "");
        if (!remarks.isEmpty()) {
            e.detail.add("remarks").text = remarks;
        }
        api.server.broker.publish(api.messageFrom(Api.who(q), e));
        return Response.empty(200);
    }

    private Response cotByUids(Request q) {
        org.jtak.auth.Identity id = Api.who(q);
        String[] uids = q.query("uids", "").split(",");
        return Response.xmlItems("events", () -> Arrays.stream(uids).map(uid -> api.server.history.latest(uid.strip(), Api.readableBy(id)))
                .filter(java.util.Objects::nonNull).map(e -> e.event().toXml()).iterator());
    }
}
