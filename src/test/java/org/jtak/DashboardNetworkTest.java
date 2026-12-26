package org.jtak;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Federation, inputs, data feeds and device profiles in the dashboard. */
class DashboardNetworkTest extends BrowserTest {
    private static final String LINKS = "Server links";
    private static final String HUB = "Federation hub";
    private static final String CLUSTER = "Cluster";
    private static final String OUTGOING = "Outgoing connections";
    private static final String TOKENS = "Federation tokens";
    private static final String TRUST = "Trusted certificate authorities";
    private static final int KEY_BITS = 2048;

    @TempDir
    Path dir;

    private void federation() throws Exception {
        signIn(ADMIN);
        open("federation");
    }

    @Test
    void federationIsSetUp() throws Exception {
        federation();
        int v1 = TestPorts.free();
        int v2 = TestPorts.free();
        browser.clickInPanel("Settings", "Turned on");
        browser.fill("Settings", "Version 1 port", true);
        browser.run("[...test.panel('Settings').querySelectorAll('input[type=number]')].slice(0, 2).forEach((e, i) => test.enter(e, [" + v1 + ", " + v2 + "][i]))");
        browser.fill("Settings", "Shared groups", "Blue, Red");
        browser.clickInPanel("Settings", "Save");
        shows("Listening on " + v1);
        shows("Listening on " + v2);
        shows("No federate is connected.");
        assertEquals(List.of("Blue", "Red"), Json.strings(live.server.federation.config.snapshot(), "groups"));
        browser.clickInPanel("Settings", "Turned on");
        browser.clickInPanel("Settings", "Save");
        shows("Federation is off.");
    }

    @Test
    void anOutgoingConnectionIsAddedStoppedAndDeleted() throws Exception {
        federation();
        browser.fill(OUTGOING, "Protocol", "1");
        browser.untilTrue("test.field('Port', test.panel('Outgoing connections')).value === '9000'");
        browser.fill(OUTGOING, "Protocol", "2");
        browser.untilTrue("test.field('Port', test.panel('Outgoing connections')).value === '9001'");
        browser.fill(OUTGOING, "Name", "partner");
        browser.click("Add connection");
        refused("400", "/Marti/api/outgoingconnections", "address");
        browser.fill(OUTGOING, "Address", "127.0.0.1");
        browser.fill(OUTGOING, "Port", String.valueOf(TestPorts.free()));
        browser.fill(OUTGOING, "Sign in with", "token");
        browser.fill(OUTGOING, "Token", "abc");
        browser.click("Add connection");
        browser.clickInRow("partner", "Turn off");
        browser.untilTrue("test.row('partner').innerText.includes('Turned off') && test.row('partner').innerText.includes('Token')");
        browser.clickInRow("partner", "Turn on");
        browser.untilTrue("!!test.button('Turn off', test.row('partner'))");
        browser.clickInRow("partner", "Delete");
        shows("No outgoing connections.");
        browser.fill(OUTGOING, "Name", "second");
        browser.fill(OUTGOING, "Address", "127.0.0.1");
        browser.fill(OUTGOING, "Sign in with", "auto");
        browser.click("Add connection");
        browser.clickInRow("second", "Delete");
        shows("No outgoing connections.");
    }

    @Test
    void anotherAuthorityIsTrusted() throws Exception {
        CertAuthority other = CertAuthority.loadOrCreate(dir.resolve("ca"), "Neighbor CA", "Neighbors", KEY_BITS);
        String pem = Pem.certificate(other.cert());
        federation();
        browser.click("Trust this CA");
        shows("Choose a certificate file or paste a PEM certificate.");
        browser.fill(TRUST, "Or paste PEM", pem);
        browser.click("Trust this CA");
        browser.untilTrue("test.panel('Trusted certificate authorities').innerText.includes('Neighbor CA')");
        browser.clickInPanel(TRUST, "Allowed");
        browser.untilTrue("test.panel('Trusted certificate authorities').querySelector('table input').checked");
        live.get(ADMIN, "/Marti/api/federatecertificates", "\"allowTokenAuth\":true");
        browser.clickInPanel(TRUST, "Remove");
        shows("No certificate authority is trusted yet.");
        browser.choose("#main input[type=file]", Files.writeString(dir.resolve("ca.pem"), pem));
        browser.click("Trust this CA");
        browser.untilTrue("test.panel('Trusted certificate authorities').innerText.includes('Neighbor CA')");
        browser.clickInPanel(TRUST, "Remove");
        shows("No certificate authority is trusted yet.");
    }

    @Test
    void aFederationTokenIsShownOnce() throws Exception {
        federation();
        browser.fill(TOKENS, "Federate name", "partner");
        browser.fill(TOKENS, "Valid for", "-1");
        browser.click("Create token");
        shows("Copy this token now.");
        assertTrue(browser.text("#main .codes.token").split("\\.").length == 3, "that is not a token");
        browser.fill(TOKENS, "Federate name", "");
        browser.click("Create token");
        refused("400", "/Marti/api/generateAndSaveFederationJwtToken", "");
    }

    @Test
    void aServerLinkIsOfferedAndRemoved() throws Exception {
        federation();
        browser.fill(LINKS, "Other server's name", "hq");
        browser.fill(LINKS, "Groups", "Blue");
        browser.click("Create link code");
        shows("Give this code to the other server.");
        browser.untilTrue("document.querySelector('.link-code').value.startsWith('jtak-link:')");
        browser.clickInPanel(LINKS, "Copy code");
        browser.untilTrue("/Copied|Press Ctrl/.test(test.panel('Server links').innerText)");
        browser.fill(LINKS, "Link code", "jtak-link:nonsense");
        browser.clickInPanel(LINKS, "Join");
        refused("400", "/api/links/join", "");
        browser.reload();
        shows("Waiting for the other server");
        browser.clickInPanel(LINKS, "Remove");
        shows("No server links.");
    }

    @Test
    void hubRulesAndTokensAreChanged() throws Exception {
        federation();
        browser.type("#main textarea.mono[aria-label]", "{broken");
        browser.click("Save hub policy");
        shows("The rules are not valid JSON");
        browser.type("#main textarea.mono[aria-label]", json("nodes", List.of(Json.map("id", "group-1", "type", "token", "name", "Partners"))));
        browser.clickInPanel(HUB, "Relay only");
        browser.click("Save hub policy");
        shows("No tokens yet");
        browser.typed = "";
        browser.click("New token");
        Browser.until(() -> browser.questions.contains("Name for the new token in Partners"), "no name was asked for");
        browser.typed = "first";
        browser.click("New token");
        shows("Give this token to the partner server.");
        String token = browser.text("#main pre.mono");
        assertFalse(token.isBlank());
        browser.reload();
        browser.clickInRow("first", "Revoke");
        gone("first");
        shows("No tokens yet");
        live.get(ADMIN, "/api/fedhub/policy", "\"brokerOnly\":true");
    }

    @Test
    void aClusterIsOfferedAndLeft() throws Exception {
        federation();
        browser.fill(CLUSTER, "Join code", "jtak-cluster:nonsense");
        browser.clickInPanel(CLUSTER, "Join");
        refused("400", "/api/cluster/join", "");
        assertTrue(browser.questions.stream().anyMatch(q -> q.startsWith("Joining replaces this server's certificate authority")), "joining asked nothing");
        browser.click("Create join code");
        browser.untilTrue("document.querySelector('.link-code').value.startsWith('jtak-cluster:')");
        browser.clickInPanel(CLUSTER, "Copy code");
        browser.reload();
        shows("No other node is connected.");
        browser.click("Leave the cluster");
        shows("This server is not in a cluster.");
    }

    @Test
    void inputsAndDataFeedsAreAddedAndDeleted() throws Exception {
        signIn(ADMIN);
        open("feeds");
        browser.fill("Add an input", "Name", "gate");
        browser.fill("Add an input", "Port", String.valueOf(live.config.tcpPort));
        browser.click("Add input");
        refused("400", "/Marti/api/inputs", "");
        browser.fill("Add an input", "Port", String.valueOf(TestPorts.free()));
        browser.fill("Add an input", "Groups", List.of("Blue"));
        browser.click("Add input");
        shows("Input added.");
        browser.untilTrue("test.row('gate').innerText.includes('Blue') && test.row('gate').innerText.includes('Listening')");
        browser.fill("Add a data feed", "Name", "ships");
        browser.fill("Add a data feed", "Protocol", "mcast");
        browser.fill("Add a data feed", "Multicast group", "239.2.3.77");
        browser.fill("Add a data feed", "Port", String.valueOf(TestPorts.free()));
        browser.fill("Add a data feed", "Tags", "ais, sea");
        browser.click("Add data feed");
        shows("Data feed added.");
        shows("ais, sea");
        browser.clickInPanel("1 data feed(s)", "Delete");
        shows("0 data feed(s)");
        browser.clickInRow("gate", "Delete");
        gone("gate");
        browser.fill("Messaging", "Hold chat for offline users", true);
        browser.clickInPanel("Messaging", "Save");
        shows("Messaging settings saved.");
        live.get(ADMIN, "/Marti/api/inputs/storeForwardChat/enabled", "true");
    }

    @Test
    void aDeviceProfileIsMadeFilledAndDeleted() throws Exception {
        signIn(ADMIN);
        open("profiles");
        browser.fill("", "Name", "Night gear");
        browser.fill("", "Groups", List.of("Red"));
        browser.click("Create profile");
        shows("No files yet.");
        browser.choose("#main input[type=file]", Files.writeString(dir.resolve("night.pref"), "<preferences/>"));
        browser.click("Add file");
        shows("File added.");
        shows("night.pref");
        browser.fill("", "Send on connect", true);
        browser.fill("", "Active", true);
        browser.click("Save");
        shows("Profile saved.");
        live.get(ADMIN, "/Marti/api/device/profile/Night%20gear", "\"applyOnConnect\":true", "\"active\":true");
        browser.clickInRow("night.pref", "Remove");
        shows("File removed.");
        shows("0 file(s)");
        browser.click("All profiles");
        browser.untilTrue("test.row('Night gear').innerText.includes('On connect') && test.row('Night gear').innerText.includes('Red')");
        browser.click("Night gear");
        browser.click("Delete profile");
        browser.untilTrue("location.hash === '#/profiles' && document.querySelector('#main').innerText.includes('0 profile(s)')");
        browser.fill("", "Name", "GPS set");
        browser.fill("", "Type", "TOOL");
        browser.fill("", "Tool", "gps");
        browser.click("Create profile");
        shows("Tool gps");
        gone("Send on connect");
        open("profiles");
        browser.untilTrue("test.row('GPS set').innerText.includes('Tool gps')");
    }
}
