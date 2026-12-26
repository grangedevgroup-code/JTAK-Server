package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jtak.fed.FedConfig;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Works through the federation administration pages the way an administrator would. */
@Timeout(60)
class FederationAdminTest {
    private static final String API = "/Marti/api/";

    private Server server;
    private int http;

    @BeforeEach
    void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        http = FederationTest.freePort();
        server = FederationTest.server("Admin", FederationTest.freePort());
        server.config().httpPort = http;
        server.directory.putUser("chief", "chief-password", true, List.of("Blue"), List.of("Blue"));
        server.start();
    }

    @AfterEach
    void stop() throws Exception {
        server.close();
    }

    private String expect(int status, String method, String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + API + path)).timeout(Duration.ofSeconds(10))
                .method(method, HttpRequest.BodyPublishers.ofString(body))
                .header("Authorization", ServerTest.basic("chief", "chief-password")).header("Content-Type", "application/json").build();
        HttpResponse<String> answer = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(status, answer.statusCode(), method + " " + path + " " + body + " answered " + answer.body());
        return answer.body();
    }

    private static void assertHas(String text, String... parts) {
        for (String part : parts) {
            assertTrue(text.contains(part), "missing " + part + " in " + text);
        }
    }

    @Test
    void federateDetailsAreSavedAndDeleted() throws Exception {
        expect(404, "GET", "federatedetails/ab12", "");
        expect(404, "DELETE", "federatedetails/ab12", "");
        expect(400, "PUT", "federatedetails", "[");
        expect(400, "PUT", "federatedetails", "{\"name\":\"x\"}");
        expect(400, "PUT", "federatedetails", "{\"id\":\"ab12\",\"inboundGroup\":[\"bad\\ngroup\"]}");
        expect(200, "PUT", "federatedetails", """
                {"id":"ab12","name":"North","notes":"radio room","shareAlerts":false,"archive":false,"automaticGroupMapping":true,"maxHops":3,
                "useGroupHopLimiting":true,"fallbackWhenNoGroupMappings":true,"enabled":false,"inboundGroup":["In"],"outboundGroup":["Out"],
                "missionFederateDefault":false}""");
        assertHas(expect(200, "GET", "federatedetails/AB:12", ""), "\"notes\":\"radio room\"", "\"shareAlerts\":false", "\"archive\":false",
                "\"automaticGroupMapping\":true", "\"maxHops\":3", "\"useGroupHopLimiting\":true", "\"fallbackWhenNoGroupMappings\":true",
                "\"enabled\":false", "\"missionFederateDefault\":false");
        assertHas(expect(200, "GET", "federates", ""), "\"name\":\"North\"");
        expect(200, "PUT", "federatedetails", "{\"id\":\"ab12\",\"enabled\":true}");
        assertHas(expect(200, "GET", "federatedetails/ab12", ""), "\"notes\":\"radio room\"", "\"enabled\":true");
        expect(200, "DELETE", "federatedetails/ab12", "");
        assertHas(expect(200, "GET", "federates", ""), "\"data\":[]");
    }

    @Test
    void federatesSavedByNameStaySeparate() throws Exception {
        server.federation.config.update(c -> List.of("North", "South", "West")
                .forEach(name -> FedConfig.list(c, "federates").add(name.equals("West") ? Json.map("name", name) : Json.map("id", "", "name", name))));
        expect(200, "PUT", "federatedetails", "{\"id\":\"South\",\"notes\":\"second\"}");
        expect(200, "DELETE", "federatedetails/West", "");
        List<Map<String, Object>> left = Json.objects(server.federation.config.snapshot(), "federates");
        assertEquals(List.of("North", "South"), left.stream().map(f -> Json.str(f, "name", "")).toList());
        assertEquals(List.of("", "second"), left.stream().map(f -> Json.str(f, "notes", "")).toList());
    }

    @Test
    void groupsMissionsAndHopLimits() throws Exception {
        expect(400, "POST", "federategroups", "{\"group\":\"Both\"}");
        expect(400, "POST", "federategroups", "{\"federateId\":\"ab12\",\"group\":\"\"}");
        expect(200, "POST", "federategroups", "{\"federateId\":\"ab12\",\"group\":\"Both\",\"direction\":\"BOTH\"}");
        expect(200, "POST", "federategroups", "{\"federateId\":\"ab12\",\"group\":\"Only\",\"direction\":\"INBOUND\"}");
        expect(200, "DELETE", "federategroups/ab12?group=Both&direction=OUTBOUND", "");
        String groups = expect(200, "GET", "federategroups/ab12", "");
        assertHas(groups, "\"group\":\"Both\"", "\"group\":\"Only\"");
        assertFalse(groups.contains("OUTBOUND"), groups);
        expect(200, "DELETE", "federategroups/ab12?group=Both&direction=INBOUND", "");
        expect(200, "POST", "federategroupconfig", "");

        expect(400, "POST", "federategroupsmap/ab12", "");
        expect(200, "POST", "federategroupsmap/ab12?remoteGroup=Far&localGroup=Near", "");
        assertHas(expect(200, "POST", "federategroupsmap/ab12?remoteGroup=Far&localGroup=Close", ""), "\"Far\":[\"Near\",\"Close\"]");
        assertHas(expect(200, "DELETE", "federategroupsmap/ab12?remoteGroup=Far&localGroup=Near", ""), "\"Far\":[\"Close\"]");
        assertHas(expect(200, "DELETE", "federategroupsmap/ab12?remoteGroup=Far", ""), "\"data\":{}");
        assertHas(expect(200, "GET", "federategroupsmap/unknown", ""), "\"data\":{}");

        String limits = "federate-outbound-groups-hop-limit/ab12";
        expect(400, "POST", limits, "{}");
        expect(200, "POST", limits, "{\"groupName\":\"Both\",\"hopLimit\":2}");
        assertHas(expect(200, "POST", limits, "{\"Third\":6}"), "\"hopLimit\":2", "\"hopLimit\":6");
        String kept = expect(200, "DELETE", limits + "?group=Both", "");
        assertHas(kept, "Third");
        assertFalse(kept.contains("Both"), kept);

        expect(200, "PUT", "federatemissions/ab12", "{\"missionFederateDefault\":false,\"missions\":[{\"name\":\"Storm\",\"enabled\":true}]}");
        assertHas(expect(200, "GET", "federatedetails/ab12", ""), "Storm", "\"missionFederateDefault\":false");
        expect(200, "PUT", "federatedetails", "{\"id\":\"ab12\",\"federatedGroupMapping\":false}");
        assertHas(expect(200, "GET", "federateremotegroups/ab12", ""), "\"data\":[]");
        assertHas(expect(200, "GET", "federatecontacts/ab12", ""), "\"data\":[]");
        assertHas(expect(200, "GET", "fednum", ""), "\"data\":0");
        assertHas(expect(200, "GET", "activeconnections", ""), "\"data\":[]");
        expect(200, "GET", "clearFederationEvents", "");
    }

    @Test
    void certificateAuthorities() throws Exception {
        try (Server other = FederationTest.server("Other", FederationTest.freePort())) {
            String fingerprint = CertAuthority.fingerprint(other.ca.cert());
            String shown = FedConfig.colon(fingerprint);
            expect(400, "POST", "federatecertificates", "not a certificate");
            assertHas(expect(200, "POST", "federatecertificates", Pem.certificate(other.ca.cert())), shown);
            assertHas(expect(200, "POST", "federatecertificates", Pem.certificate(other.ca.cert())), "\"data\":[]");
            String ca = "{\"caId\":\"" + fingerprint + "\",";
            expect(400, "POST", "federatecagroups", "{\"caId\":\"zz\",\"group\":\"Allies\"}");
            expect(200, "POST", "federatecagroups", ca + "\"group\":\"Allies\"}");
            assertHas(expect(200, "GET", "federatecagroups/" + fingerprint, ""), "INBOUND", "OUTBOUND");
            expect(200, "DELETE", "federatecagroups/" + fingerprint + "?group=Allies", "");
            assertHas(expect(200, "GET", "federatecagroups/" + fingerprint, ""), "\"data\":[]");
            expect(400, "POST", "federatecahops", ca + "\"maxHops\":101}");
            expect(200, "POST", "federatecahops", ca + "\"maxHops\":2}");
            expect(200, "POST", "federatecatokenauth", ca + "\"allowTokenAuth\":true,\"tokenAuthDuration\":7}");
            assertHas(expect(200, "GET", "federatecertificates", ""), shown, "\"tokenAuthDuration\":7", "\"maxHops\":2", "\"allowTokenAuth\":true");
            expect(200, "POST", "federatecatokenauth", ca + "\"allowTokenAuth\":true,\"tokenAuthDuration\":259200000}");
            assertHas(expect(200, "GET", "federatecertificates", ""), "\"tokenAuthDuration\":3");
            assertHas(expect(200, "GET", "federationconfig/verify", ""), "\"data\":true");
            expect(200, "DELETE", "federatecertificates/" + fingerprint, "");
            expect(404, "DELETE", "federatecertificates/" + fingerprint, "");
            assertEquals(List.of(), Json.objects(server.federation.config.snapshot(), "federateCAs"));
        }
    }

    @Test
    void federationTokens() throws Exception {
        expect(400, "POST", "generateFederationJwtToken", "{}");
        expect(400, "POST", "generateFederationJwtToken", "{\"name\":\"far\",\"expiration\":1000}");
        assertHas(expect(200, "POST", "generateFederationJwtToken", "{\"name\":\"far\"}"), "\"token\":\"", "\"expiration\":-1");
        assertEquals(List.of(), Json.objects(server.federation.config.snapshot(), "federates"));
        long tomorrow = Instant.now().plusSeconds(86_400).toEpochMilli();
        expect(200, "POST", "generateAndSaveFederationJwtToken", "{\"attributes\":{\"name\":\"far\"},\"expiration\":" + tomorrow + "}");
        assertHas(expect(200, "GET", "federatedetails/far", ""), "\"tokenFederate\":true");
        expect(200, "POST", "generateAndSaveFederationJwtToken", "{\"attributes\":{\"name\":\"far\"}}");
        List<Map<String, Object>> saved = Json.objects(server.federation.config.snapshot(), "federates");
        assertEquals(1, saved.size(), "a second token made a second federate");
        assertEquals(0, Json.num(saved.getFirst(), "tokenExpiration", -1));
    }

    @Test
    void outgoingConnections() throws Exception {
        String path = "outgoingconnections";
        String east = "{\"displayName\":\"East\",";
        expect(400, "POST", path, "{\"address\":\"192.0.2.9\"}");
        expect(400, "POST", path, "{\"displayName\":\"East\"}");
        expect(400, "POST", path, east + "\"address\":\"bad address\"}");
        expect(400, "POST", path, east + "\"address\":\"192.0.2.9\",\"port\":70000}");
        expect(400, "POST", path, east + "\"address\":\"192.0.2.9\",\"protocolVersion\":3}");
        expect(404, "PUT", path, east + "\"address\":\"192.0.2.9\"}");
        assertHas(expect(200, "POST", path, east + "\"address\":\"192.0.2.9\",\"protocolVersion\":2,\"enabled\":false,\"useToken\":true}"),
                "\"port\":" + FedConfig.DEFAULT_V2_PORT, "\"connectionStatusValue\":\"DISABLED\"", "\"useToken\":true");
        expect(409, "POST", path, east + "\"address\":\"192.0.2.9\"}");
        assertHas(expect(200, "PUT", path, east + "\"port\":9111,\"useToken\":false,\"reconnectInterval\":0,\"maxRetries\":5,\"groups\":[\"Blue\"]}"),
                "\"port\":9111", "\"useToken\":false", "\"reconnectInterval\":1", "\"maxRetries\":5", "\"address\":\"192.0.2.9\"", "\"protocolVersion\":2");
        assertHas(expect(200, "GET", path, ""), "\"displayName\":\"East\"");
        assertHas(expect(200, "GET", path + "/East", ""), "\"enabled\":false");
        expect(404, "GET", path + "/West", "");
        expect(404, "GET", "outgoingconnectionstatus/West", "");
        assertHas(expect(200, "GET", "outgoingconnectionstatus/East", ""), "\"data\":\"DISABLED\"");
        expect(200, "POST", "outgoingconnectionstatus/East?newStatus=true", "");
        assertHas(expect(200, "GET", path + "/East", ""), "\"enabled\":true");
        expect(200, "POST", "outgoingconnectionstatus/East?newStatus=false", "");
        expect(404, "DELETE", path + "/West", "");
        expect(200, "POST", path, "{\"displayName\":\"North\",\"address\":\"192.0.2.10\",\"enabled\":false}");
        expect(200, "DELETE", path + "/East", "");
        String left = expect(200, "GET", path, "");
        assertHas(left, "\"displayName\":\"North\"");
        assertTrue(!left.contains("East"), left);
        expect(200, "DELETE", path + "/North", "");
        assertHas(expect(200, "GET", path, ""), "\"data\":[]");
    }

    @Test
    void federatesThatConnectedWithoutSettingsAreListed() throws Exception {
        server.store("federates-seen.jsonl").put("aa:bb", Json.map("id", "aa:bb", "name", "Visitor", "remoteGroups", List.of("Rescue"), "lastDisconnected", Instant.now().toString()));
        assertHas(expect(200, "GET", "federates", ""), "Visitor");
        for (String id : List.of("AABB", "visitor", "aa:bb")) {
            assertHas(expect(200, "GET", "federatedetails/" + id, ""), "Visitor");
            assertHas(expect(200, "GET", "federateremotegroups/" + id, ""), "Rescue");
        }
        assertFalse(expect(200, "GET", "federateremotegroups/nobody", "").contains("Rescue"));
        expect(200, "GET", "clearFederationEvents", "");
        assertFalse(expect(200, "GET", "federates", "").contains("Visitor"));
    }

    @Test
    void unusableCertificatesAndSettingsAreRefused() throws Exception {
        for (String upload : List.of("", "words", "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n", "-----BEGIN NOTHING-----\n")) {
            expect(400, "POST", "federatecertificates", upload);
        }
        String fingerprint = CertAuthority.fingerprint(server.ca.cert());
        server.federation.config.update(c -> c.put("trustedCAs", List.of("not a certificate", Pem.certificate(server.ca.cert()))));
        expect(200, "DELETE", "federatecertificates/" + fingerprint, "");
        assertEquals(List.of("not a certificate"), Json.strings(server.federation.config.snapshot(), "trustedCAs"));
        expect(404, "DELETE", "federatecertificates/" + fingerprint, "");
        String other = Pem.certificate(CertAuthority.loadOrCreate(java.nio.file.Files.createTempDirectory("jtak-other-ca"), "Other", "Other", 2048).cert());
        server.federation.config.update(c -> c.put("trustedCAs", List.of(other, Pem.certificate(server.ca.cert()))));
        expect(200, "DELETE", "federatecertificates/" + fingerprint, "");
        assertEquals(List.of(other), Json.strings(server.federation.config.snapshot(), "trustedCAs"), "another authority was removed too");
        server.federation.config.update(c -> c.put("trustedCAs", List.of()));
        for (String bad : List.of("{\"serverPortv1\":0}", "{\"serverPortv2\":70000}", "{\"maxHops\":0}", "{\"federationTokenAuthentication\":{\"port\":0}}",
                "{\"federationTokenAuthentication\":[{\"port\":70000}]}", "{\"groups\":[\"bad\\ngroup\"]}")) {
            expect(400, "PUT", "federationconfig", bad);
        }
        int v1 = FederationTest.freePort();
        int v2 = FederationTest.freePort();
        assertHas(expect(200, "PUT", "federationconfig", Json.write(Json.map("serverPortv1", v1, "serverPortv2", v2, "maxHops", 4, "groups", List.of("Partners")))),
                "\"serverPortv1\":" + v1, "\"serverPortv2\":" + v2, "Partners");
        assertHas(expect(200, "PUT", "federationconfig", "{\"serverPortEnabled\":false,\"serverPortEnabledv2\":false}"), "\"serverPortEnabled\":false", "\"serverPortEnabledv2\":false");
    }

    @Test
    void settingsReadFromThePageCanBeSavedBack() throws Exception {
        expect(400, "PUT", "federationconfig", "{\"serverPortv1\":70000}");
        expect(400, "PUT", "federationconfig", "{\"serverPortv2\":0}");
        expect(200, "PUT", "federationconfig", "{\"serverPortEnabled\":false,\"serverPortEnabledv2\":false,\"maxHops\":3,\"caDownloadEnabled\":true,"
                + "\"allowMissionFederation\":false,\"allowDataFeedFederation\":false,\"allowFederatedDelete\":true}");
        assertHas(expect(200, "GET", "cadownloadenabled", ""), "\"data\":true");
        String page = expect(200, "GET", "federationconfig", "");
        assertHas(page, "\"serverPortEnabled\":false", "\"serverPortEnabledv2\":false", "\"maxHops\":3", "\"allowMissionFederation\":false",
                "\"allowDataFeedFederation\":false", "\"allowFederatedDelete\":true");
        String settings = Json.write(Json.obj(Json.parseObject(page), "data"));
        expect(200, "PUT", "federationconfig", settings);
        assertEquals(settings, Json.write(Json.obj(Json.parseObject(expect(200, "GET", "federationconfig", "")), "data")));
    }

    private void seen(String id, Object... fields) {
        Map<String, Object> record = Json.map(fields);
        record.put("id", id);
        server.store("federates-seen.jsonl").put(id, record);
    }

    @Test
    void aFederateIsListedOnceAndConnectedOnesStay() throws Exception {
        seen("aa:bb", "name", "Known by id");
        seen("cc:dd", "name", "north");
        seen("link:North", "name", "North", "remoteGroups", List.of("Rescue"));
        seen("ee:ff", "name", "Here now");
        expect(200, "PUT", "federatedetails", "{\"id\":\"AABB\",\"name\":\"Own name\"}");
        expect(200, "PUT", "federatedetails", "{\"id\":\"1234\",\"name\":\"North\",\"shareAlerts\":true,\"archive\":true,\"federatedGroupMapping\":true}");
        assertHas(expect(200, "GET", "federatedetails/1234", ""), "\"shareAlerts\":true", "\"archive\":true");
        List<String> names = Json.objects(Json.parseObject(expect(200, "GET", "federates", "")), "data").stream().map(f -> Json.str(f, "name", "")).toList();
        assertEquals(List.of("Here now", "North", "Own name"), names);
        assertHas(expect(200, "GET", "federateremotegroups/1234", ""), "Rescue");
        expect(200, "GET", "clearFederationEvents", "");
        assertHas(expect(200, "GET", "federates", ""), "Here now");
    }

    @Test
    void groupsAreAddedOnceAndPerDirection() throws Exception {
        for (int i = 0; i < 2; i++) {
            expect(200, "POST", "federategroups", "{\"federateId\":\"ab12\",\"group\":\"Out\",\"direction\":\"outbound\"}");
            expect(200, "POST", "federategroupsmap/ab12?remoteGroup=Far&localGroup=Near", "");
        }
        assertHas(expect(200, "GET", "federatedetails/ab12", ""), "\"inboundGroup\":[]", "\"outboundGroup\":[\"Out\"]", "\"inboundGroupMapping\":[\"Far:Near\"]");
        expect(400, "DELETE", "federategroupsmap/ab12?localGroup=Near", "");
        expect(400, "POST", "federategroupsmap/ab12?remoteGroup=Far&localGroup=a%01b", "");
        String ca = "0123456789abcdef";
        for (String direction : List.of("IN", "OUT")) {
            expect(200, "POST", "federatecagroups", Json.write(Json.map("caId", ca, "group", "Only " + direction, "direction", direction)));
        }
        List<Map<String, Object>> groups = Json.objects(Json.parseObject(expect(200, "GET", "federatecagroups/" + ca, "")), "data");
        assertEquals(List.of("Only IN INBOUND", "Only OUT OUTBOUND"), groups.stream().map(g -> g.get("group") + " " + g.get("direction")).toList());
        expect(200, "DELETE", "federatecagroups/" + ca + "?group=Only%20IN&direction=OUTBOUND", "");
        expect(200, "DELETE", "federatecagroups/" + ca + "?group=Only%20OUT&direction=INBOUND", "");
        assertEquals(groups, Json.objects(Json.parseObject(expect(200, "GET", "federatecagroups/" + ca, "")), "data"), "a group was removed from the other direction");
    }

    @Test
    void settingsWrittenByHandDoNotStopThePages() throws Exception {
        for (String list : List.of("federates", "outgoing", "federateCAs")) {
            server.federation.config.update(c -> FedConfig.list(c, list).add("a stray word"));
        }
        java.security.cert.X509Certificate own = server.ca.cert();
        java.security.cert.X509Certificate other = CertAuthority.loadOrCreate(java.nio.file.Files.createTempDirectory("jtak-other-ca"), "Other", "Other", 2048).cert();
        server.federation.config.update(c -> c.put("trustedCAs", List.of("not a certificate", Pem.certificate(own) + Pem.certificate(other))));
        expect(200, "PUT", "federatedetails", "{\"id\":\"ab12\"}");
        expect(200, "DELETE", "federatedetails/ab12", "");
        expect(200, "POST", "outgoingconnections", "{\"displayName\":\"East\",\"address\":\"192.0.2.9\",\"enabled\":false,\"connectionToken\":\" abc \"}");
        assertEquals("abc", FedConfig.outgoing(server.federation.config.snapshot(), "East").get("token"));
        expect(200, "DELETE", "outgoingconnections/East", "");
        expect(200, "DELETE", "federatecertificates/" + CertAuthority.fingerprint(own), "");
        Map<String, Object> left = server.federation.config.snapshot();
        assertEquals(List.of("not a certificate", Pem.certificate(other)), Json.strings(left, "trustedCAs"), "an authority kept together with another could not be removed");
        assertHas(expect(200, "GET", "federationconfig/verify", ""), "\"data\":false");
        assertEquals(List.of(List.of("a stray word"), List.of("a stray word"), List.of("a stray word")), List.of(left.get("federates"), left.get("outgoing"), left.get("federateCAs")));
    }

    @Test
    void namesPortsAndBinaryCertificates() throws Exception {
        for (String bad : List.of("a/b", "x".repeat(101))) {
            expect(400, "POST", "generateFederationJwtToken", Json.write(Json.map("name", bad)));
            expect(400, "POST", "outgoingconnections", Json.write(Json.map("displayName", bad, "address", "192.0.2.9")));
        }
        expect(400, "POST", "outgoingconnections", "{\"displayName\":\"East\",\"address\":\"192.0.2.9\",\"port\":-1}");
        HttpRequest upload = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + API + "federatecertificates"))
                .header("Authorization", ServerTest.basic("chief", "chief-password")).POST(HttpRequest.BodyPublishers.ofByteArray(server.ca.cert().getEncoded())).build();
        assertHas(HttpClient.newHttpClient().send(upload, HttpResponse.BodyHandlers.ofString()).body(), FedConfig.colon(CertAuthority.fingerprint(server.ca.cert())));
    }
}
