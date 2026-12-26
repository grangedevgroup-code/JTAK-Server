package org.jtak;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jtak.util.Json;
import org.jtak.voice.VoiceUser;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.PASSWORD;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The pages that watch and control the running server, where a made-up control service answers instead of the real one. */
class DashboardControlTest extends BrowserTest {
    private static final String UPDATES = "Updates";
    private static final String VPN = "Tailscale";
    private static final String NETWORKS = "ZeroTier";
    private static final String VERSION = "0.9.0";

    private int voicePort;

    private HttpServer releases;
    private volatile String releaseList = "[]";

    @TempDir
    Path dir;

    @Override
    String version() {
        return VERSION;
    }

    @Override
    void configure(Config c) throws IOException {
        voicePort = TestPorts.free();
        releases = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        releases.createContext("/releases", x -> UpdatesTest.reply(x, releaseList.getBytes(StandardCharsets.UTF_8)));
        releases.createContext("/dl", x -> UpdatesTest.reply(x, "unsigned".getBytes(StandardCharsets.UTF_8)));
        releases.start();
        c.updates = Json.map("url", releasesAddress() + "/releases");
        c.voice = Json.map("enabled", true, "port", voicePort);
    }

    private String releasesAddress() {
        return "http://127.0.0.1:" + releases.getAddress().getPort();
    }

    @AfterAll
    void stopReleases() {
        if (releases != null) {
            releases.stop(0);
        }
    }

    @BeforeEach
    void noControlService() throws IOException {
        Files.deleteIfExists(results().resolve("agent.json"));
        for (Path request : requests()) {
            Files.delete(request);
        }
    }

    private Path results() throws IOException {
        return Files.createDirectories(live.server.agentFiles.results());
    }

    private List<Path> requests() throws IOException {
        try (var files = Files.list(Files.createDirectories(live.server.agentFiles.requests()))) {
            return files.filter(file -> file.toString().endsWith(".json")).toList();
        }
    }

    private void controlServiceRuns(String version, Map<String, Object> vpn) throws IOException {
        Files.writeString(results().resolve("agent.json"), Json.write(Json.map("alive", Instant.now().toString(), "version", version, "os", "made-up", "serviceManager", "none", "vpn", vpn)));
    }

    /** Answers the oldest request to the control service and returns what was asked. */
    private Map<String, Object> answer(boolean ok, String message, String output) throws Exception {
        Browser.until(() -> !requests().isEmpty(), "nothing was asked of the control service");
        Path file = requests().getFirst();
        Map<String, Object> asked = Json.parseObject(Files.readString(file));
        Files.delete(file);
        Files.writeString(results().resolve(Json.str(asked, "id", "") + ".json"), Json.write(Json.map("ok", ok, "message", message, "output", output)));
        return asked;
    }

    private void page(String name) throws Exception {
        signIn(ADMIN);
        open(name);
    }

    @Test
    void withoutTheControlServiceThePagesSayHowToAddIt() throws Exception {
        page("overview");
        shows("need the JTAK control service");
        shows("This server does not update itself: server control is not running");
        open("remote");
        shows("Joining needs the JTAK control service.");
    }

    @Test
    void theServerIsRestartedAndTheComputerRebooted() throws Exception {
        controlServiceRuns("0.8.0", Json.map());
        page("overview");
        shows("The control service still runs an older version.");
        browser.click("Restart JTAK Server");
        assertEquals("restart", answer(true, "", "").get("action"));
        shows("Restarting. This page reloads when the server is back.");
        browser.typed = "no";
        browser.click("Reboot this computer");
        assertEquals(List.of(), requests());
        browser.typed = "REBOOT";
        browser.click("Reboot this computer");
        assertEquals("reboot", answer(false, "not allowed here", "said the computer").get("action"));
        shows("not allowed here");
        shows("said the computer");
    }

    @Test
    void aProgramIsInstalledOnlyWithItsSignature() throws Exception {
        controlServiceRuns(VERSION, Json.map());
        page("overview");
        browser.click("Install update");
        shows("Choose both the release program (.jar) and its signature (.sig).");
        byte[] program = UpdatesTest.jar("9.9.9");
        Path jar = Files.write(dir.resolve("jtak-server.jar"), program);
        Path signature = Files.writeString(dir.resolve("jtak-server.jar.sig"), UpdatesTest.sign(UpdatesTest.newKey(), "9.9.9", program));
        browser.choose("input[type=file]", jar, signature);
        browser.click("Install update");
        refused("400", "/api/control/update", "does not exist");
        Files.createDirectories(live.server.agentFiles.staged());
        browser.click("Install update");
        refused("400", "/api/control/update", "that program is not signed");
        assertEquals(List.of(), requests());
        // Only the owner of the release key can sign a program, so here the server's answer to a signed one is made up.
        browser.run("{ const real = window.fetch; window.fetch = (address, options) => String(address) === '/api/control/update' ? Promise.resolve(new Response('{}', { status: 202 })) : real(address, options); }");
        browser.click("Install update");
        shows("Update uploaded. The server installs it and restarts");
    }

    @Test
    void newReleasesAreFoundAndInstalled() throws Exception {
        controlServiceRuns(VERSION, Json.map());
        page("overview");
        shows("Not checked yet");
        releaseList = "broken";
        browser.click("Check now");
        shows("Last error");
        releaseList = Json.write(List.of(UpdatesTest.release("v0.9.1", false, false, releasesAddress())));
        browser.click("Check now");
        browser.untilTrue("!!test.button('Install 0.9.1')");
        assertEquals(releasesAddress() + "/r/v0.9.1", browser.run("test.row('Newest release').querySelector('a').href"));
        browser.click("Install 0.9.1");
        browser.untilTrue("!!test.panel('Updates').querySelector('.error')");
        Browser.until(() -> browser.problems.removeIf(problem -> problem.contains("/api/update/install")), "an unsigned release was installed");
        browser.run("{ const real = window.fetch; window.fetch = (address, options) => String(address) === '/api/update/install' ? Promise.resolve(new Response('{\"version\":\"0.9.1\"}', { status: 200, headers: { 'Content-Type': 'application/json' } })) : real(address, options); }");
        browser.click("Install 0.9.1");
        shows("Version 0.9.1 is installing.");
        browser.run("test.panel('Updates').querySelector('input[type=checkbox]').click()");
        browser.fill(UPDATES, "At", "3");
        browser.clickInPanel(UPDATES, "Save");
        shows("Update settings saved.");
        assertEquals("false 3 " + releasesAddress() + "/releases", live.server.config().updates.get("auto") + " " + ((Number) live.server.config().updates.get("hour")).intValue() + " " + live.server.config().updates.get("url"));
        live.server.changeConfig(c -> c.updates = Json.map("url", releasesAddress() + "/releases"));
    }

    @Test
    void theServerJoinsAndLeavesVpns() throws Exception {
        controlServiceRuns(VERSION, Json.map("tailscale", Json.map("installed", false), "zerotier", Json.map("installed", false)));
        page("remote");
        shows("No, it is installed when you connect");
        shows("Not in any network.");
        browser.fill(VPN, "Auth key", "tskey-auth-made-up");
        browser.fill(VPN, "Device name", "jtak");
        browser.click("Connect");
        Map<String, Object> asked = answer(true, "", "");
        assertEquals("tailscale-up {\"authKey\":\"tskey-auth-made-up\",\"hostname\":\"jtak\"}", asked.get("action") + " " + Json.write(asked.get("args")));
        controlServiceRuns(VERSION, Json.map("tailscale", Json.map("installed", true, "state", "Running", "dnsName", "jtak.example.ts.net", "addresses", List.of("100.64.0.7"), "tailnet", "example"),
                "zerotier", Json.map("installed", true, "node", "0123456789", "networks", List.of(Json.map("id", "1111111111111111", "name", "home", "status", "OK", "addresses", List.of("10.9.8.7")),
                        Json.map("id", "2222222222222222", "name", "", "status", "ACCESS_DENIED"), Json.map("id", "3333333333333333", "name", "far", "status", "NOT_FOUND")))));
        open("overview");
        open("remote");
        shows("jtak.example.ts.net");
        shows("Waiting for approval");
        shows("NOT_FOUND");
        browser.click("Disconnect");
        assertEquals("tailscale-down", answer(false, "still busy", "").get("action"));
        browser.untilTrue("!!test.button('Disconnect')");
        browser.clickInRow("1111111111111111", "Leave");
        assertEquals("zerotier-leave", answer(true, "", "").get("action"));
        browser.untilTrue("!!test.field('Network id', test.panel('ZeroTier'))");
        browser.fill(NETWORKS, "Network id", "not a network");
        browser.click("Join");
        refused("400", "/api/control/actions", "");
        browser.fill(NETWORKS, "Network id", "4444444444444444");
        browser.click("Join");
        assertEquals("4444444444444444", Json.str(Json.obj(answer(true, "", ""), "args"), "network", ""));
        live.server.changeConfig(c -> c.extraHostNames = List.of("jtak.example.ts.net"));
        open("overview");
        shows("New addresses were added for this server.");
        open("remote");
        shows("New VPN addresses were added.");
        live.server.changeConfig(c -> c.extraHostNames = List.of());
    }

    @Test
    void connectedDevicesAreListedAndDisconnected() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "DEV-1", "Bravo One")) {
            page("clients");
            browser.click("Refresh");
            browser.clickInRow("Bravo One", "Disconnect");
            gone("Bravo One");
            assertTrue(browser.questions.toString().contains("Disconnect Bravo One?"));
            live.gone("DEV-1");
            assertTrue(device.socket.isConnected());
        }
        String subscription = "1 static subscription(s)";
        String none = "0 static subscription(s)";
        browser.fill(none, "Name", "recorder");
        browser.fill(none, "Protocol", "udp");
        // This is refused without asking a name server, which can take minutes on a Mac.
        browser.fill(none, "Address", "[bad address");
        browser.fill(none, "Port", TestPorts.free());
        browser.click("Add static subscription");
        shows("cannot resolve [bad address");
        browser.clickInRow("recorder", "Delete");
        shows("No static subscriptions.");
        browser.fill(none, "Name", "recorder");
        browser.fill(none, "Protocol", "udp");
        browser.fill(none, "Port", TestPorts.free());
        browser.fill(none, "Address", "127.0.0.1");
        browser.fill(none, "Groups", "Blue");
        browser.click("Add static subscription");
        browser.clickInPanel(subscription, "Delete");
        shows("No static subscriptions.");
        browser.untilTrue("!test.panel(" + Json.write(subscription) + ")");
    }

    private void alarm(ServerTest.TakClient device, String uid, String callsign) throws Exception {
        org.jtak.cot.CotEvent sos = org.jtak.cot.CotEvent.create(uid, "b-a-o-tbl", 600);
        sos.detail.add("contact").attr("callsign", callsign);
        sos.detail.add("emergency").attr("type", "911 Alert").text = callsign;
        device.send(sos.toXmlString());
        live.until(ADMIN, "/api/emergencies", callsign);
    }

    @Test
    void emergenciesAreShownAndStopped() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "SOS-DEV", "Sierra")) {
            alarm(device, "SOS-1", "Sierra One");
            alarm(device, "SOS-2", "Sierra Two");
            page("overview");
            shows("Active emergencies");
            browser.clickInRow("Sierra One", "Clear");
            gone("Sierra One");
            open("emergency");
            browser.clickInRow("Sierra Two", "Stop repeating");
            shows("There are no active emergency alerts.");
            browser.fill("Repeater", "Repeat every (seconds)", 45);
            browser.clickInPanel("Repeater", "Save");
            shows("Alerts now repeat every 45 seconds.");
            browser.run("test.panel('Repeater').querySelector('form').noValidate = true");
            browser.fill("Repeater", "Repeat every (seconds)", 0);
            browser.clickInPanel("Repeater", "Save");
            refused("400", "/Marti/api/repeater/period", "");
        }
    }

    @Test
    void backgroundJobsAreRunPausedAndResumed() throws Exception {
        page("performance");
        browser.untilTrue("document.querySelectorAll('canvas.chart').length === 4");
        String name = String.valueOf(browser.run("[...document.querySelectorAll('#main tbody tr')].find((r) => test.button('Pause', r)).cells[0].innerText.trim()"));
        browser.clickInRow(name, "Run now");
        shows("Started. Refresh to see the result.");
        browser.clickInRow(name, "Pause");
        browser.untilTrue("!!test.button('Resume', test.row(" + Json.write(name) + "))");
        browser.clickInRow(name, "Resume");
        browser.untilTrue("!!test.button('Pause', test.row(" + Json.write(name) + "))");
        browser.click("Refresh");
        browser.run("document.querySelector('.themetoggle').click()");
        browser.untilTrue("document.documentElement.dataset.theme === 'light'");
        browser.run("document.querySelector('.themetoggle').click()");
    }

    @Test
    void peopleOnVoiceAreListedAndDisconnected() throws Exception {
        try (VoiceUser talker = new VoiceUser(voicePort, live.server.ca.cert(), BLUE, PASSWORD)) {
            talker.mute(false);
            page("voice");
            browser.untilTrue("test.row('blair')?.innerText.includes('Muted') || (test.button('Refresh').click(), false)");
            talker.mute(true);
            browser.untilTrue("test.row('blair')?.innerText.includes('Deafened') || (test.button('Refresh').click(), false)");
            browser.clickInRow("blair", "Disconnect");
            shows("Nobody is on voice.");
        }
        browser.fill("Voice settings", "Voice server", false);
        saved("Save");
        shows("The voice server is off. Turn it on below.");
        browser.fill("Voice settings", "Voice server", true);
        browser.fill("Voice settings", "Welcome message", "Hello there");
        saved("Save");
        shows("Nobody is on voice.");
        assertEquals("Hello there", live.server.config().voice.get("welcome"));
    }
}
