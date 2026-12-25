package org.jtak.api;

import org.jtak.Config;
import org.jtak.auth.Identity;
import org.jtak.http.HttpException;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.logging.Logger;

import static org.jtak.api.Api.SIGNED_IN;

/** Certificate enrollment: the routes ATAK, iTAK and WinTAK call to get a client certificate. */
final class TlsRoutes {
    private static final Logger LOG = Logger.getLogger(TlsRoutes.class.getName());
    private final Api api;

    TlsRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("GET", "/Marti/api/tls/config", SIGNED_IN, this::config);
        r.add("POST", "/Marti/api/tls/signClient/v2", SIGNED_IN, this::signV2);
        r.add("POST", "/Marti/api/tls/signClient", SIGNED_IN, this::signV1);
        r.add("GET", "/Marti/api/tls/makeClientKeyStore", Api.FULL_SIGN_IN, this::makeKeyStore);
        r.add("GET", "/Marti/api/tls/profile/enrollment", SIGNED_IN, q -> profile(q, true));
        r.add("GET", "/Marti/api/device/profile/connection", SIGNED_IN, q -> profile(q, false));
        r.add("GET", "/api/connection", SIGNED_IN, q -> profile(q, false));
        r.add("GET", "/Marti/api/device/profile/enrollment", SIGNED_IN, q -> profile(q, true));
    }

    private Response config(Request q) {
        CertAuthority ca = api.server.ca;
        Xml root = new Xml("ns2:certificateConfig").attr("xmlns", "http://bbn.com/marti/xml/config")
                .attr("xmlns:ns2", "com.bbn.marti.config");
        Xml names = root.add("nameEntries");
        names.add("nameEntry").attr("name", "O").attr("value", ca.org().isEmpty() ? "TAK" : ca.org());
        names.add("nameEntry").attr("name", "OU").attr("value", ca.unit().isEmpty() ? "TAK" : ca.unit());
        return Response.xml("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" + root);
    }

    private X509Certificate sign(Request q) throws Exception {
        Identity id = Api.who(q);
        byte[] body = q.body(64 * 1024);
        CertAuthority.Csr csr;
        try {
            csr = CertAuthority.parseCsr(body);
        } catch (GeneralSecurityException e) {
            throw new HttpException(400, "invalid certificate request: " + e.getMessage());
        }
        String cn = csr.commonName();
        if (!cn.isEmpty() && !cn.equalsIgnoreCase(id.name())) {
            throw new HttpException(400, "the certificate request common name must be your user name");
        }
        Config c = api.config();
        X509Certificate cert = api.server.ca.signClient(id.name(), csr.publicKey(), Duration.ofDays(c.clientDays));
        String clientUid = q.queryAny("clientUid");
        api.server.directory.recordCert(cert, id.name(), clientUid, "enroll");
        if (api.skippedSecondStep(q, id)) {
            api.server.directory.markPasswordOnly(cert);
        }
        LOG.info("certificate enrolled for " + id.name() + " client " + clientUid);
        return cert;
    }

    private Response signV2(Request q) throws Exception {
        X509Certificate cert = sign(q);
        String signed = Pem.body(cert);
        String ca = Pem.body(api.server.ca.cert());
        String accept = q.header("accept") == null ? "" : q.header("accept").toLowerCase(java.util.Locale.ROOT);
        if (wantsXml(accept)) {
            return Response.xml("<?xml version=\"1.0\" encoding=\"UTF-8\"?><enrollment><signedCert>" + signed
                    + "</signedCert><ca>" + ca + "</ca></enrollment>");
        }
        Response r = Response.json(Json.map("signedCert", signed, "ca0", ca));
        if (accept.equals("text/plain")) {
            r.type("text/plain");
        }
        return r;
    }

    // True when an enrollment answer should be XML, which needs XML asked for without JSON or */*.
    static boolean wantsXml(String accept) {
        boolean json = accept.isEmpty() || accept.contains("*/*") || accept.contains("application/json");
        return !json && accept.contains("application/xml");
    }

    private Response signV1(Request q) throws Exception {
        X509Certificate cert = sign(q);
        byte[] p12 = CertAuthority.trustStore(api.config().certPassword.toCharArray(), cert, api.server.ca.cert());
        return Response.bytes(200, "application/octet-stream", p12);
    }

    private Response makeKeyStore(Request q) throws Exception {
        Identity id = Api.who(q);
        String cn = q.query("cn", id.name());
        if (!cn.equalsIgnoreCase(id.name()) && !id.admin()) {
            return Response.text(403, "you may only create certificates for yourself");
        }
        if (api.server.directory.user(cn) == null) {
            return Response.text(404, "no such user");
        }
        Config c = api.config();
        String pw = q.query("password", c.certPassword);
        if (pw.length() < 6) {
            return Response.text(400, "the key store password needs at least 6 characters");
        }
        CertAuthority.Issued is = api.server.ca.issueClient(cn, Duration.ofDays(c.clientDays));
        api.server.directory.recordCert(is.cert(), cn, q.queryAny("clientUid"), "keystore");
        byte[] p12 = CertAuthority.keyStore(cn, is.key(), pw.toCharArray(), is.cert(), api.server.ca.cert());
        return Response.bytes(200, "application/x-pkcs12", p12).attachment(cn + ".p12");
    }

    private Response profile(Request q, boolean enrollment) throws Exception {
        Config c = api.config();
        java.time.Instant cutoff = DeviceProfileRoutes.cutoff(q);
        List<Packages.Entry> extra = new java.util.ArrayList<>(api.profiles.entriesFor(enrollment, null,
                api.profiles.clientGroups(q, q.query("clientUid", "")), cutoff));
        extra.addAll(api.profileItems.entries(enrollment, null, api.profiles.clientGroups(q, q.query("clientUid", "")),
                api.profiles.profileDevice(q), cutoff));
        extra.addAll(api.pluginRoutes.profileApks(enrollment, cutoff));
        if (!enrollment) {
            if (extra.isEmpty()) {
                return Response.empty(204);
            }
            return Response.bytes(200, "application/zip",
                    DeviceProfileRoutes.packageOf(c.name + " Connection Profile", extra));
        }
        byte[] trust = CertAuthority.trustStore(c.certPassword.toCharArray(), api.server.ca.cert());
        byte[] zip = Packages.profile(c, true, trust, List.of(), extra);
        return Response.bytes(200, "application/zip", zip);
    }
}
