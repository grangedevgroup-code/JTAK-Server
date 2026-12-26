package org.jtak;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.jtak.pki.CertAuthority;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The pages that list what the server keeps, with the changes they offer. */
class DashboardRecordsTest extends BrowserTest {
    private static final String TELEGRAM = "Telegram";

    @TempDir
    Path dir;

    @Test
    void groupsAreAddedAndDeleted() throws Exception {
        signIn(ADMIN);
        open("groups");
        browser.click("Add group");
        refused("400", "/api/groups", "");
        browser.fill("", "Name", "Night shift");
        browser.fill("", "Description", "After dark");
        browser.click("Add group");
        shows("After dark");
        browser.clickInRow("Night shift", "Delete");
        gone("After dark");
        assertTrue(browser.questions.contains("Delete the group Night shift?"));
        live.get(ADMIN, "/api/groups", "!Night shift");
    }

    @Test
    void tokensAreMadeAndRevoked() throws Exception {
        signIn(BLUE);
        open("tokens");
        browser.click("Create token");
        refused("400", "/api/tokens", "give the token a name");
        browser.fill("", "Name", "my script");
        browser.fill("", "Expires after", "30");
        browser.click("Create token");
        shows("Copy this token now");
        String token = browser.text("#main .ok .mono");
        live.expect(200, token, "GET", "/api/me", null, "\"" + BLUE + "\"");
        open("tokens/again");
        shows("my script");
        assertFalse(browser.text("#main").contains(token), "the token is shown again");
        browser.clickInRow("my script", "Revoke");
        gone("my script");
        live.expect(401, token, "GET", "/api/me", null);
    }

    @Test
    void anAdministratorRevokesTheTokensOfOthers() throws Exception {
        String token = live.server.tokens.create(RED, "forgotten", 1).token();
        signIn(ADMIN);
        open("issuedtokens");
        shows("forgotten");
        browser.click("Show expired tokens");
        shows("Hide expired tokens");
        open("issuedtokens");
        shows("Show expired tokens");
        browser.saysYes = false;
        browser.clickInRow("forgotten", "Revoke");
        Browser.until(() -> !browser.questions.isEmpty(), "nothing was asked");
        live.expect(200, token, "GET", "/api/me", null);
        browser.saysYes = true;
        browser.clickInRow("forgotten", "Revoke");
        gone("forgotten");
        live.expect(401, token, "GET", "/api/me", null);
    }

    @Test
    void certificatesAreListedAndRevoked() throws Exception {
        CertAuthority.Issued lost = live.server.ca.issueClient(RED, Duration.ofDays(1));
        live.server.directory.recordCert(lost.cert(), RED, "", "test");
        String serial = lost.cert().getSerialNumber().toString(16);
        signIn(ADMIN);
        open("certificates");
        browser.clickInRow(serial, "Revoke");
        browser.untilTrue("test.row(" + Json.write(serial) + ").innerText.includes('Revoked')");
        assertTrue(live.server.directory.isRevoked(lost.cert()));
    }

    @Test
    void retentionIsSavedAndRunAtOnce() throws Exception {
        signIn(ADMIN);
        open("retention");
        browser.fill("", "Keep message history (days)", "7");
        browser.fill("", "Keep data packages (days)", "9");
        browser.click("Save");
        shows("Retention policy saved");
        assertEquals(List.of(7, 9), List.of(live.server.config().historyDays, live.server.config().fileDays));
        browser.fill("", "Keep message history (days)", "-1");
        browser.click("Save");
        browser.untilTrue("document.querySelector('#main input:invalid') !== null");
        browser.click("Run now");
        shows("Retention ran. 0 file(s) removed.");
    }

    @Test
    void recordStoresAreCompacted() throws Exception {
        signIn(ADMIN);
        open("database");
        shows("Free disk space");
        browser.click("Compact record stores");
        shows("store(s) compacted.");
        Thread.sleep(500);
        shows("store(s) compacted.");
    }

    @Test
    void bannersAreSaved() throws Exception {
        signIn(ADMIN);
        open("vbm");
        browser.click("Turn on VBM mode");
        browser.fill("", "Classifications", " LOW \n\n HIGH ");
        browser.click("Save");
        shows("Saved.");
        live.get(ADMIN, "/vbm/api/config", "\"vbmEnabled\":true", "[\"LOW\",\"HIGH\"]");
    }

    @Test
    void anInjectorIsAddedAndRemoved() throws Exception {
        signIn(ADMIN);
        open("injectors");
        browser.fill("", "Device UID", "CAM-1");
        browser.fill("", "XML element", "<broken");
        browser.click("Add");
        refused("400", "/Marti/api/injectors/cot/uid", "");
        browser.fill("", "XML element", "<__video url=\"rtsp://camera/stream\"/>");
        browser.click("Add");
        shows("1 injector(s)");
        browser.clickInRow("CAM-1", "Delete");
        shows("0 injector(s)");
    }

    @Test
    void chatReachesDevicesAndShowsTheirAnswers() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "CHAT-1", "Falcon")) {
            signIn(ADMIN);
            open("chat/CHAT-1");
            browser.untilTrue("document.querySelector('#main select').value === 'CHAT-1'");
            browser.click("Send");
            browser.type(".chat-input", "Hello <b>there</b>");
            browser.click("Send");
            shows("Hello <b>there</b>");
            assertTrue(device.next("b-t-f", 10_000).detail.child("remarks").text.contains("Hello <b>there</b>"));
            live.expect(200, BLUE, "POST", "/api/chat", json("toUid", "", "text", "Loud and clear"));
            shows("Loud and clear");
            open("chat/GONE");
            shows("That device is not connected");
        }
    }

    @Test
    void theTelegramBridgeSaysWhatIsMissing() throws Exception {
        signIn(ADMIN);
        open("chat");
        browser.clickInPanel(TELEGRAM, "Send a test message");
        refused("502", "/api/telegram", "turn on the Telegram bridge");
        browser.fill(TELEGRAM, "Chat id", "-100123");
        browser.fill(TELEGRAM, "TAK group", "Blue");
        browser.clickInPanel(TELEGRAM, "Accept shared locations");
        browser.clickInPanel(TELEGRAM, "Save");
        Browser.until(() -> "-100123".equals(live.server.config().telegram.get("chatId")), "the settings were not saved");
        assertEquals(List.of("Blue", false, true, false), List.of("group", "locations", "chat", "enabled").stream().map(live.server.config().telegram::get).toList());
    }

    @Test
    void deviceLogsAreListedAndDeleted() throws Exception {
        live.expect(200, BLUE, "POST", "/Marti/ErrorLog?uid=LOGS-1&callsign=Logger", "it broke");
        signIn(ADMIN);
        open("logs");
        shows("Logger");
        String before = browser.text("#main .log");
        java.util.logging.Logger.getLogger("org.jtak.Test").info("a line that arrives later");
        shows("a line that arrives later");
        assertTrue(browser.text("#main .log").startsWith(before.strip().split("\n")[0]), "the lines before it are gone");
        browser.clickInRow("Logger", "Delete");
        gone("Logger");
    }

    @Test
    void devicesAreListedAndDisconnected() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "SEEN-1", "Kestrel")) {
            signIn(ADMIN);
            open("devices");
            browser.untilTrue("test.row('Kestrel').innerText.includes('Online')");
            open("clients");
            browser.click("Refresh");
            browser.clickInRow("Kestrel", "Disconnect");
            live.gone("SEEN-1");
            assertTrue(browser.questions.contains("Disconnect Kestrel?"));
            assertNotNull(device);
            open("devices");
            browser.untilTrue("test.row('Kestrel').innerText.includes('Offline')");
        }
    }

    @Test
    void trafficIsSentToAFixedAddress() throws Exception {
        String title = "0 static subscription(s)";
        signIn(ADMIN);
        open("clients");
        browser.fill(title, "Name", "recorder");
        browser.fill(title, "Protocol", "udp");
        browser.fill(title, "Address", "127.0.0.1");
        browser.fill(title, "Port", String.valueOf(TestPorts.free()));
        browser.fill(title, "Groups", "Blue");
        browser.click("Add static subscription");
        shows("1 static subscription(s)");
        shows("udp://127.0.0.1:");
        browser.clickInPanel("1 static subscription(s)", "Delete");
        shows(title);
    }

    @Test
    void filesAreUploadedAndDeleted() throws Exception {
        Path file = Files.writeString(dir.resolve("plan.txt"), "meet at the bridge");
        signIn(ADMIN);
        open("files");
        browser.choose("#main input[type=file]", file);
        browser.click("Upload");
        shows("plan.txt");
        live.get(ADMIN, "/api/files", "plan.txt");
        browser.clickInRow("plan.txt", "Delete");
        gone("plan.txt");
        browser.fill("", "Upload limit (MB)", "1");
        browser.click("Save limit");
        shows("Uploads are limited to 1 MB");
        browser.choose("#main input[type=file]", Files.write(dir.resolve("big.bin"), new byte[2 << 20]));
        browser.click("Upload");
        refused("413", "/api/files", "larger than the server limit");
    }

    @Test
    void reportsAreListedAndDeleted() throws Exception {
        byte[] report = MapPointsTest.zip(Map.of("a/report.xml", "<report id=\"R-1\" type=\"SPOT\" title=\"Bridge out\" userCallsign=\"Otter\" dateTime=\"2026-12-01T10:00:00Z\""
                + " location=\"POINT (-65.4 12.3)\" importance=\"HIGH\"/>"));
        assertEquals(201, live.send(BLUE, "POST", "/Marti/api/citrap?clientUid=OTTER", report).statusCode());
        signIn(ADMIN);
        open("reports");
        shows("Bridge out");
        browser.clickInRow("Bridge out", "Delete");
        shows("0 report(s)");
    }

    @Test
    void savedMessagesAreSearched() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "PAST-1", "Heron")) {
            assertNotNull(device);
            signIn(ADMIN);
            open("search");
            browser.fill("", "Callsign contains", "hero");
            browser.click("Search");
            shows("PAST-1");
            saveOldCopy("PAST-1", "PAST-OLD", Instant.now().minus(Duration.ofDays(3)));
            browser.fill("", "From", "");
            browser.click("Search");
            shows("PAST-OLD");
            shows("One search covers up to 31 days");
            browser.fill("", "To", "2026-01-01T00:00");
            browser.click("Search");
            shows("No messages match.");
            browser.fill("", "To", "");
            browser.fill("", "Type starts with", "a-f");
            browser.click("Search");
            shows("PAST-1");
            browser.fill("", "UID", "NOBODY");
            browser.click("Search");
            shows("No messages match.");
        }
    }

    // Saves a copy of today's report under another uid, as if it had arrived earlier.
    private void saveOldCopy(String uid, String oldUid, Instant received) throws IOException {
        Path logs = live.dir.resolve("db/history");
        String report = Files.readAllLines(logs.resolve(LocalDate.now(ZoneOffset.UTC) + ".jsonl")).stream().filter(line -> line.contains(uid)).findFirst().orElseThrow();
        Map<String, Object> old = Json.parseObject(report.replace(uid, oldUid));
        old.put("received", received.toString());
        Files.writeString(logs.resolve(LocalDate.ofInstant(received, ZoneOffset.UTC) + ".jsonl"), Json.write(old) + "\n");
    }
}
