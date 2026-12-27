package org.jtak;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jtak.core.ServerPlugins;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the pages show for states that a test server cannot be brought into, with made-up answers in the server's form. */
class DashboardStatesTest extends BrowserTest {
    private static final String THEN = "\"2026-12-24T18:00:00Z\"";

    private void answersWith(String request, String json) throws Exception {
        answers(request, 200, Json.parse(json));
    }

    private void row(String cell, String... parts) throws Exception {
        for (String part : parts) {
            browser.untilTrue("test.row(" + Json.write(cell) + ").innerText.includes(" + Json.write(part) + ")");
        }
    }

    private void again(String page) throws Exception {
        open("help");
        open(page);
    }

    private void chosen(String... names) throws Exception {
        browser.run("{ const files = new DataTransfer(); for (const name of " + Json.write(List.of(names)) + ") files.items.add(new File(['x'], name)); document.querySelector('#main input[type=file]').files = files.files; }");
    }

    private String system(String cpu, String memory, String gpus, String network, String temperatures, String process) {
        return "{\"cpu\":" + cpu + ",\"memory\":" + memory + ",\"gpus\":" + gpus + ",\"network\":" + network + ",\"temperatures\":" + temperatures + ",\"process\":" + process
                + ",\"disk\":{\"totalBytes\":1000,\"usedBytes\":950,\"freeBytes\":50,\"readBytesPerSecond\":-1,\"writeBytesPerSecond\":2048},\"os\":\"Linux 7\",\"hostname\":\"made-up\"}";
    }

    @Test
    void aPageThatIsReplacedWhileItIsAskedIsAskedAgain() throws Exception {
        openSignIn();
        browser.untilTrue("sessionStorage.again === 'yes' || (sessionStorage.again = 'yes', location.reload(), new Promise(() => {}))");
        browser.untilTrue("!!document.querySelector('input[name=username]')");
        expected("401", "/api/me");
        browser.run("sessionStorage.clear()");
    }

    @Test
    void theReadingsOfAComputerAreShown() throws Exception {
        signIn(ADMIN);
        answersWith("GET /api/system", system("{\"model\":\"Fast One\",\"cores\":8,\"systemPercent\":75.5,\"processPercent\":3,\"load\":[1.5,1,0.25]}",
                "{\"totalBytes\":1000,\"usedBytes\":100,\"swapTotalBytes\":100,\"swapUsedBytes\":99,\"heapUsedBytes\":1,\"heapMaxBytes\":2,\"processResidentBytes\":1048576,\"nonHeapUsedBytes\":5}",
                "[{\"name\":\"Card A\",\"busyPercent\":40,\"memoryUsedBytes\":1024,\"memoryTotalBytes\":2048,\"temperatureC\":60,\"powerWatts\":33.33},"
                        + "{\"name\":\"Card B\",\"busyPercent\":-1,\"memoryUsedBytes\":-1,\"memoryTotalBytes\":-1,\"temperatureC\":-1,\"powerWatts\":-1}]",
                "[{\"name\":\"eth0\",\"state\":\"up\",\"speedMbps\":2500,\"rxBytesPerSecond\":10,\"txBytesPerSecond\":20,\"rxBytes\":5,\"txBytes\":6},"
                        + "{\"name\":\"tun0\",\"state\":\"\",\"speedMbps\":-1,\"rxBytesPerSecond\":0,\"txBytesPerSecond\":0,\"rxBytes\":0,\"txBytes\":0}]",
                "[{\"sensor\":\"core\",\"label\":\"Hot spot\",\"celsius\":91.26},{\"sensor\":\"disk\",\"label\":\"Cool spot\",\"celsius\":30}]",
                "{\"pid\":7,\"threads\":9,\"peakThreads\":12,\"openFiles\":5,\"maxOpenFiles\":1024,\"gcCount\":2,\"gcMillis\":1500}"));
        open("overview");
        shows("75.5% of 8 cores");
        shows("1.50, 1.00, 0.25 (1, 5, 15 min)");
        assertEquals(List.of("mid", "low", "low", "high", "low", "high"),
                browser.run("[...document.querySelectorAll('.meter-fill')].slice(0, 6).map((m) => m.className.split(' ')[1])"), "the colors of the meters");
        row("Card A", "40%", "1.00 KB of 2.00 KB", "60 °C", "33.3 W");
        row("Card B", "n/a");
        row("eth0", "Up", "2500 Mb/s");
        row("tun0", "unknown");
        assertEquals(List.of(true, false), browser.run("['Hot spot', 'Cool spot'].map((s) => !!test.row(s).querySelector('.status-alert'))"), "only the hot reading is marked");
        shows("5 of 1024");
        shows("2 runs, 1.5 s total");
    }

    @Test
    void aComputerWithoutListsOfReadingsIsShown() throws Exception {
        signIn(ADMIN);
        answersWith("GET /api/system", system("{\"model\":\"\",\"cores\":4,\"systemPercent\":1,\"processPercent\":1}",
                "{\"totalBytes\":2,\"usedBytes\":1,\"swapTotalBytes\":0,\"swapUsedBytes\":0,\"heapUsedBytes\":1,\"heapMaxBytes\":2,\"processResidentBytes\":1,\"nonHeapUsedBytes\":5}",
                "null", "null", "null", "{\"pid\":7,\"threads\":9,\"peakThreads\":12,\"openFiles\":-1,\"maxOpenFiles\":-1,\"gcCount\":0,\"gcMillis\":0}"));
        open("overview");
        shows("4 cores");
        shows("No graphics card readings are available on this host.");
        shows("No network interfaces could be read.");
        shows("No temperature sensors could be read.");
        row("Load average", "n/a");
    }

    @Test
    void aComputerThatHidesItsReadingsSaysSo() throws Exception {
        signIn(ADMIN);
        answersWith("GET /api/system", system("{\"model\":\"\",\"cores\":2,\"systemPercent\":-1,\"processPercent\":-1,\"load\":[]}",
                "{\"totalBytes\":-1,\"usedBytes\":-1,\"swapTotalBytes\":0,\"swapUsedBytes\":0,\"heapUsedBytes\":1,\"heapMaxBytes\":2,\"processResidentBytes\":-1,\"nonHeapUsedBytes\":5}",
                "[]", "[]", "[]", "{\"pid\":7,\"threads\":9,\"peakThreads\":12,\"openFiles\":-1,\"maxOpenFiles\":-1,\"gcCount\":0,\"gcMillis\":0}"));
        open("overview");
        shows("2 cores");
        shows("No graphics card readings are available on this host.");
        shows("No network interfaces could be read.");
        shows("No temperature sensors could be read.");
        row("Load average", "n/a");
        row("Open files", "n/a");
        assertFalse(browser.text("#main").contains("-1%"), browser.text("#main"));
        answersWith("GET /api/system", system("{\"model\":\"\",\"cores\":2,\"systemPercent\":1,\"processPercent\":1,\"load\":[0.5]}",
                "{\"totalBytes\":10,\"usedBytes\":1,\"swapTotalBytes\":0,\"swapUsedBytes\":0,\"heapUsedBytes\":1,\"heapMaxBytes\":2,\"processResidentBytes\":-1,\"nonHeapUsedBytes\":5}",
                "[]", "[]", "[]", "{\"pid\":7,\"threads\":9,\"peakThreads\":12,\"openFiles\":3,\"maxOpenFiles\":-1,\"gcCount\":0,\"gcMillis\":0}"));
        row("Load average", "0.50");
        assertFalse(browser.text("#main").contains("15 min"), "one load figure covers one time only");
        assertEquals("3", browser.run("test.row('Open files').cells[1].innerText"));
    }

    @Test
    void backgroundWorkIsShownAsItGoes() throws Exception {
        signIn(ADMIN);
        String job = "\"every\":\"1h\",\"lastRun\":" + THEN + ",\"durationMs\":1.5,\"paused\":false,";
        answersWith("GET /api/jobs", "[{\"id\":\"a\",\"name\":\"Now going\",\"running\":true,\"error\":\"\",\"runs\":1," + job.replaceAll(",$", "") + "},"
                + "{\"id\":\"b\",\"name\":\"Went wrong\",\"running\":false,\"error\":\"disk full\",\"runs\":2," + job.replaceAll(",$", "") + "},"
                + "{\"id\":\"c\",\"name\":\"Not yet\",\"running\":false,\"error\":\"\",\"runs\":0," + job.replaceAll(",$", "") + "}]");
        answersWith("GET /api/metrics", "{\"now\":{\"os\":\"Linux\",\"java\":\"25\",\"processors\":4,\"load\":-1,\"heapUsedMB\":1,\"heapMaxMB\":2,\"diskFreeMB\":2048,\"diskTotalMB\":4096},"
                + "\"series\":[{\"clients\":1,\"messagesPerSecond\":0,\"heapMB\":5,\"load\":0},{\"clients\":3,\"messagesPerSecond\":9,\"heapMB\":6,\"load\":0}]}");
        open("performance");
        row("Now going", "Running");
        row("Went wrong", "disk full");
        row("Load average", "Not available");
        shows("2 GB free of 4 GB");
        String corner = "(() => { const c = document.querySelector('canvas.chart'); return [...c.getContext('2d').getImageData(c.width - 2, 2, 1, 1).data].slice(0, 3).join(); })()";
        browser.untilTrue(corner + " !== '0,0,0'");
        Object before = browser.run(corner);
        browser.run("document.querySelector('.themetoggle').click()");
        browser.untilTrue(corner + " !== " + Json.write(before));
        Object after = browser.run(corner);
        browser.run("document.querySelector('.themetoggle').click()");
        browser.untilTrue(corner + " === " + Json.write(before));
        assertEquals(List.of(true, true), java.util.stream.Stream.of(before, after).map(String::valueOf).sorted().map(color -> color.matches("1[234],1[234],1[234]|25[45],25[45],25[45]")).toList(),
                "a chart is black on dark pages and white on light ones, not " + before + " and " + after);
        open("help");
        browser.run("document.querySelector('.themetoggle').click()");
        browser.run("document.querySelector('.themetoggle').click()");
    }

    @Test
    void theTelegramBridgeTellsItsState() throws Exception {
        signIn(ADMIN);
        answersWith("GET /api/telegram", "{\"running\":true,\"bot\":\"harbor_bot\",\"received\":4,\"sent\":6,\"error\":\"\"}");
        answersWith("POST /api/telegram", "{}");
        open("chat");
        shows("Running as @harbor_bot");
        browser.clickInPanel("Telegram", "Send a test message");
        shows("Test message sent.");
        answersWith("GET /api/telegram", "{\"running\":true,\"received\":0,\"sent\":0}");
        open("help");
        open("chat");
        browser.untilTrue("test.row('Status').cells[1].innerText === 'Running'");
        live.server.changeConfig(c -> c.telegram.put("enabled", true));
        try {
            answersWith("GET /api/telegram", "{\"running\":false,\"received\":0,\"sent\":0,\"error\":\"the token was refused\"}");
            open("help");
            open("chat");
            shows("Not running, check the token and chat id");
            row("Last error", "the token was refused");
        } finally {
            live.server.changeConfig(c -> c.telegram.put("enabled", false));
        }
    }

    @Test
    void theStateOfAFreeCertificateIsShown() throws Exception {
        signIn(ADMIN);
        answersWith("GET /api/letsencrypt", "{\"running\":false,\"expires\":" + THEN + ",\"names\":[\"tak.example.org\",\"b.example.org\"]}");
        open("security");
        shows("for tak.example.org, b.example.org");
        answersWith("GET /api/letsencrypt", "{\"running\":true,\"error\":\"the name was not found\"}");
        open("help");
        open("security");
        shows("Requesting a certificate");
        shows("the name was not found");
        answersWith("POST /api/ldap/test", "{\"ok\":true,\"message\":\"Found kim\",\"groups\":[]}");
        browser.run("[...document.querySelectorAll('#main button')].find((b) => b.innerText === 'Test').click()");
        shows("Found kim. Groups: none");
    }

    @Test
    void aControlledServerSaysHowAnActionWent() throws Exception {
        signIn(ADMIN);
        browser.run("{ const real = window.setTimeout; window.setTimeout = (run, millis, ...more) => real(run, millis >= 2000 ? 1 : millis, ...more); }");
        answersWith("GET /api/control", "{\"version\":\"1\",\"certNeedsRestart\":true,\"agent\":{\"version\":\"1\",\"serviceManager\":\"systemd\",\"os\":\"Linux\",\"vpn\":{"
                + "\"tailscale\":{\"installed\":true,\"state\":\"Running\",\"dnsName\":\"jtak.tail.net\",\"addresses\":[\"100.64.0.9\"],\"tailnet\":\"team\"},"
                + "\"zerotier\":{\"installed\":true,\"node\":\"abcdef0123\",\"networks\":[{\"id\":\"0123456789abcdef\",\"name\":\"field\",\"status\":\"OK\",\"addresses\":[\"10.1.2.3\"]}]}}}}");
        open("remote");
        shows("Restart the server from Server status");
        row("State", "Connected");
        row("Tailnet", "team");
        row("Addresses", "100.64.0.9");
        row("0123456789abcdef", "10.1.2.3");
        answersWith("POST /api/control/actions", "{\"id\":\"action-1\"}");
        answers("GET /api/control/actions/action-1", 503, Json.map("error", "restarting"));
        browser.click("Disconnect");
        asked("GET /api/control/actions/action-1", 3);
        answersWith("GET /api/control/actions/action-1", "{\"running\":true}");
        asked("GET /api/control/actions/action-1", 3);
        answersWith("GET /api/control/actions/action-1", "{\"ok\":false,\"message\":\"tailscale did not stop\",\"output\":\"line one\"}");
        browser.untilTrue("document.querySelector('pre.log')?.innerText === 'line one'");
        shows("tailscale did not stop");
        answersWith("GET /api/control/actions/action-1", "{\"pending\":true}");
        open("overview");
        browser.click("Restart JTAK Server");
        shows("Still working. Check back in a minute.");
        answersWith("GET /api/control/actions/action-1", "{\"ok\":true}");
        browser.click("Restart JTAK Server");
        shows("Restarting. This page reloads when the server is back.");
        assertFalse(browser.text("#main").contains("null"), browser.text("#main"));
    }

    @Test
    void anActionThatEndsLaterLeavesTheNextPageAlone() throws Exception {
        signIn(ADMIN);
        browser.run("{ const real = window.setTimeout; window.setTimeout = (run, millis, ...more) => real(run, millis >= 2000 ? 1 : millis, ...more); }");
        answersWith("GET /api/control", "{\"version\":\"1\",\"agent\":{\"version\":\"1\",\"serviceManager\":\"systemd\",\"os\":\"Linux\",\"vpn\":{\"tailscale\":{\"installed\":true,\"state\":\"Running\"}}}}");
        answersWith("POST /api/control/actions", "{\"id\":\"action-1\"}");
        answersWith("GET /api/control/actions/action-1", "{\"running\":true}");
        open("remote");
        browser.click("Disconnect");
        asked("GET /api/control/actions/action-1", 1);
        open("settings");
        browser.fill("General", "Server name", "Not saved yet");
        answersWith("GET /api/control/actions/action-1", "{\"ok\":true}");
        browser.run("new Promise((done) => setTimeout(done, 500))");
        assertEquals("Not saved yet", browser.run("test.field('Server name', test.panel('General')).value"), "the end of an action on another page emptied this form");
    }

    @Test
    void theNewestReleaseIsNamed() throws Exception {
        signIn(ADMIN);
        String more = "\"current\":\"1.0.0\",\"settings\":{\"auto\":true,\"hour\":4},\"published\":" + THEN;
        answersWith("GET /api/update", "{\"latest\":\"1.2.0\",\"url\":\"\",\"checked\":" + THEN + ",\"blocked\":\"it runs from a build folder\",\"error\":\"no answer\"," + more + "}");
        open("overview");
        browser.untilTrue("test.row('Newest release').cells[1].innerText === '1.2.0'");
        row("Last error", "no answer");
        shows("This server does not update itself: it runs from a build folder.");
        answersWith("GET /api/update", "{\"latest\":\"1.2.0\",\"url\":\"https://example.org/r\",\"checked\":\"\"," + more + "}");
        open("help");
        open("overview");
        browser.untilTrue("test.row('Newest release').querySelector('a').href === 'https://example.org/r'");
        row("Last check", "Never");
        answersWith("GET /api/update", "{\"latest\":\"\",\"checked\":" + THEN + "," + more + "}");
        open("help");
        open("overview");
        browser.untilTrue("test.row('Newest release').cells[1].innerText === 'Unknown'");
    }

    @Test
    void pluginsOfAnyKindAreShownAndSwitched() throws Exception {
        signIn(ADMIN);
        String more = "\"command\":\"java\",\"dir\":\"/data/plugins\",\"version\":\"2\"";
        answersWith("GET /api/server-plugins", "[{\"name\":\"Weather\",\"state\":\"restarting\",\"enabled\":true,\"admin\":true,\"groups\":[\"Blue\"],\"restarts\":3,\"lastExit\":\"exit 4\",\"pid\":77,"
                + "\"url\":\"/plugins/Weather/\",\"args\":[\"-jar\",\"w.jar\"],\"description\":\"Adds rain\",\"schema\":[{\"key\":\"unit\",\"type\":\"select\",\"options\":[\"C\",\"F\"],\"help\":\"Shown on the map\"},"
                + "{\"key\":\"rain\",\"label\":\"Rain\",\"type\":\"boolean\"}],\"settings\":{\"unit\":\"F\"}," + more + "},"
                + "{\"name\":\"Broken\",\"state\":\"failed\",\"enabled\":true,\"restarts\":0," + more + "},{\"name\":\"Quiet\",\"state\":\"disabled\",\"enabled\":false,\"restarts\":0," + more + "}]");
        answersWith("GET /api/server-plugins/Weather/logs", "[]");
        answers("GET /api/server-plugins/Broken/logs", 500, Json.map("error", "the log is gone"));
        answersWith("GET /Marti/api/plugins/info/all", "{\"data\":[{\"name\":\"In\",\"className\":\"org.a.In\",\"interceptor\":true,\"receiver\":true,\"started\":true,\"version\":\"1\"},"
                + "{\"name\":\"Out\",\"className\":\"org.a.Out\",\"interceptor\":false,\"sender\":true,\"started\":false,\"exceptionMessage\":\"no route\"},"
                + "{\"name\":\"Idle\",\"className\":\"org.a.Idle\",\"interceptor\":false,\"started\":false},{\"name\":\"An ATAK plugin\"}]}");
        answersWith("POST /Marti/api/plugins/info/enabled", "{}");
        open("plugins");
        shows("Restarting");
        shows("failed");
        shows("3, last: exit 4");
        shows("plugin-weather (administrator), groups Blue");
        assertEquals("F", browser.run("test.field('unit').value"));
        browser.clickInPanel("Weather 2", "Show output");
        shows("No output yet.");
        browser.clickInPanel("Broken 2", "Show output");
        shows("the log is gone");
        shows("3 TAK Server plugin(s)");
        row("In", "Interceptor, Receiver", "Running");
        row("Out", "Sender", "Failed: no route");
        row("Idle", "Stopped");
        browser.clickInRow("In", "Stop");
        shows("In stopped.");
        browser.clickInRow("Out", "Start");
        shows("Out started.");
    }

    @Test
    void partnerServersAreShownInEveryState() throws Exception {
        signIn(ADMIN);
        answersWith("GET /api/links", "[{\"name\":\"north\",\"url\":\"wss://north\",\"role\":\"joined\",\"state\":\"connected\",\"contacts\":3,\"received\":10,\"sent\":11},"
                + "{\"name\":\"south\",\"url\":\"\",\"role\":\"invited\",\"state\":\"waiting\",\"contacts\":0,\"received\":0,\"sent\":0},"
                + "{\"name\":\"east\",\"url\":\"wss://east\",\"role\":\"joined\",\"state\":\"stopped\",\"contacts\":0,\"received\":0,\"sent\":0},"
                + "{\"name\":\"west\",\"url\":\"wss://west\",\"role\":\"joined\",\"state\":\"retrying\",\"error\":\"no route to host\",\"contacts\":0,\"received\":0,\"sent\":0}]");
        open("federation");
        row("north", "We joined", "Connected", "10", "11");
        row("south", "They joined", "Waiting for the other server");
        row("east", "Stopped");
        row("west", "Retrying", "no route to host");
    }

    @Test
    void peopleAndDevicesAreShownInEveryState() throws Exception {
        signIn(ADMIN);
        answersWith("GET /api/voice", "{\"enabled\":true,\"address\":\"tak.example.org\",\"port\":64738,\"url\":\"mumble://tak.example.org\",\"anonymous\":true,\"packets\":5,\"users\":["
                + "{\"session\":1,\"name\":\"kim\",\"channel\":\"\",\"muted\":true,\"since\":" + THEN + ",\"remote\":\"10.0.0.1\"},"
                + "{\"session\":2,\"name\":\"lee\",\"channel\":\"Blue\",\"deafened\":true,\"muted\":true,\"since\":" + THEN + ",\"remote\":\"10.0.0.2\"}]}");
        open("voice");
        row("kim", "Root", "Muted");
        row("lee", "Blue", "Deafened");
        shows("or any name as a guest");
        browser.saysYes = false;
        browser.clickInRow("kim", "Disconnect");
        browser.saysYes = true;
        String times = "\"connected\":" + THEN + ",\"lastSeen\":" + THEN;
        answersWith("GET /api/clients", "[{\"id\":\"1\",\"callsign\":\"\",\"user\":\"kim\",\"kind\":\"tls\",\"protobuf\":true,\"remote\":\"10.0.0.1:5\",\"received\":1,\"sent\":2,\"dropped\":3," + times + "},"
                + "{\"id\":\"2\",\"callsign\":\"Lima\",\"user\":\"lee\",\"team\":\"Red\",\"role\":\"HQ\",\"kind\":\"tcp\",\"remote\":\"10.0.0.2:5\",\"received\":1,\"sent\":2," + times + "}]");
        open("clients");
        row("(not identified)", "tls (protobuf)", "1 / 2 (3 dropped)");
        row("Lima", "Red / HQ");
        browser.clickInRow("(not identified)", "Disconnect");
        Browser.until(() -> browser.questions.contains("Disconnect 10.0.0.1:5?"), "only " + browser.questions);
        expected("404", "/api/clients/1");
        Browser.until(() -> browser.problems.removeIf(problem -> problem.startsWith("script error") && problem.contains("no such connection")), "the page did not report the refusal, only " + browser.problems);
    }

    /** The rules that keep others from framing the dashboard must not keep a plugin's page out of it. */
    @Test
    void aPluginAddsItsOwnPage() throws Exception {
        ServerPlugins.writeDefs(live.server.dataDir.resolve("plugins.json"), List.of(PluginPagesTest.host(live, "weather", "{\"http\":true,\"page\":\"Rain map\"}")));
        live.server.plugins.reload();
        live.until(BLUE, "/plugins/weather/", "weather got GET /");
        signIn(BLUE);
        browser.untilTrue("!!document.querySelector('#navmenu a[data-page=plugin-weather]')");
        open("plugin-weather");
        browser.untilTrue("document.querySelector('#main iframe').contentDocument.body.innerText.includes('weather got GET /')");
        assertEquals("Rain map", browser.run("document.querySelector('#main iframe').title"));
        assertTrue(String.valueOf(browser.run("test.button('Open in a new tab').href")).endsWith("/plugins/weather/"));
        ServerPlugins.writeDefs(live.server.dataDir.resolve("plugins.json"), List.of());
        live.server.plugins.reload();
    }

    @Test
    void numbersAndTimesAreWrittenForPeople() throws Exception {
        signIn(BLUE);
        assertEquals(List.of("5 s ago", "2 min ago", "3 h ago", "2 d ago", "1d 1h 1m", "0h 2m", "12 B", "1.5 KB", "2.0 MB", "n/a", "0 B"), browser.run("""
                import("/web/format.js").then((f) => {
                  const ago = (seconds) => f.fmtAgo(new Date(Date.now() - seconds * 1000).toISOString());
                  return [ago(5), ago(120), ago(3 * 3600), ago(2 * 86400), f.fmtUptime(90060), f.fmtUptime(120), f.fmtSize(12), f.fmtSize(1536), f.fmtSize(2 * 1048576), f.fmtBytes(-1), f.fmtBytes(0)];
                })"""));
    }

    private void bareUploadsFail(String request, String button) throws Exception {
        answers(request, 500, "");
        browser.click(button);
        shows("request failed (500)");
    }

    @Test
    void anUploadThatFailsWithoutAReasonSaysSo() throws Exception {
        signIn(ADMIN);
        open("files");
        chosen("x.txt");
        bareUploadsFail("POST /api/files", "Upload");
        answersWith("GET /api/control", "{\"version\":\"1\",\"agent\":{\"version\":\"1\",\"serviceManager\":\"systemd\",\"os\":\"Linux\",\"vpn\":{}}}");
        open("overview");
        chosen("x.jar", "x.sig");
        answers("POST /api/control/update", 502, "<html>gateway</html>");
        browser.click("Install update");
        shows("request failed (502)");
    }

    @Test
    void codesAreCopiedOrSelected() throws Exception {
        signIn(ADMIN);
        answersWith("POST /api/cluster/invite", "{\"code\":\"jtak-cluster:abc\"}");
        browser.run("window.copied = []; Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText: async (text) => { copied.push(text); } } })");
        open("federation");
        browser.click("Create join code");
        browser.click("Copy code");
        browser.untilTrue("test.panel('Cluster').innerText.includes('Copied.') && copied.join() === 'jtak-cluster:abc'");
        browser.run("navigator.clipboard.writeText = () => Promise.reject(new Error('not allowed'))");
        browser.click("Copy code");
        browser.untilTrue("test.panel('Cluster').innerText.includes('Press Ctrl+C to copy.')");
        assertEquals("jtak-cluster:abc", browser.run("(() => { const box = document.activeElement; return box.value.substring(box.selectionStart, box.selectionEnd); })()"));
    }

    @Test
    void aVideoAddressIsCopied() throws Exception {
        signIn(BLUE);
        answersWith("GET /api/video/streams", "{\"enabled\":true,\"publishURL\":\"rtsp://h/NAME\",\"streams\":[{\"path\":\"gate\",\"codecs\":[\"H264\"],\"readers\":1,\"browser\":true,\"started\":" + THEN + ",\"rtsp\":\"rtsp://h/gate\"}]}");
        answersWith("GET /api/video/recordings", "[{\"path\":\"gate\",\"file\":\"a.mp4\",\"start\":" + THEN + ",\"size\":10,\"duration\":5,\"width\":64,\"height\":48}]");
        browser.run("window.copied = []; Object.defineProperty(navigator, 'clipboard', { value: { writeText: async (text) => { copied.push(text); } } })");
        open("video");
        browser.clickInRow("gate", "Copy RTSP link");
        shows("Copied rtsp://h/gate");
        for (String reserved : List.of("Record", "Stop", "Delete")) {
            assertEquals(false, browser.run("!!test.button(" + Json.write(reserved) + ")"), reserved + " is offered to someone who may not use it");
        }
    }

    @Test
    void aMissionIsShownToSomeoneWhoMayOnlyRead() throws Exception {
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/Bare?groups=Blue&creatorUid=BARE-1", null);
        signIn(BLUE);
        answersWith("GET /Marti/api/missions/Bare", "{\"data\":[{\"name\":\"Bare\",\"createTime\":" + THEN + ",\"uids\":[{\"data\":\"P-1\",\"details\":{\"type\":\"a-f-G\",\"location\":{\"lat\":1,\"lon\":2}}}],\"contents\":[{\"data\":{\"hash\":\"abc123\",\"size\":3}}],"
                + "\"logs\":[{\"id\":\"l\",\"content\":\"only one\",\"dtg\":" + THEN + "}]}]}");
        answersWith("GET /Marti/api/missions/Bare/role", "{\"data\":{\"type\":\"MISSION_READONLY_SUBSCRIBER\"}}");
        answersWith("GET /Marti/api/missions/Bare/subscriptions/roles", "{\"data\":[{\"clientUid\":\"D-1\",\"username\":\"kim\",\"role\":{\"type\":\"MISSION_CUSTOM\"}}]}");
        open("missions/Bare");
        shows("1 map item(s)");
        shows("P-1");
        shows("abc123");
        shows("1 log entry");
        shows("MISSION_CUSTOM");
        row("Groups", "Everyone");
        for (String reserved : List.of("Remove", "Delete", "Send invitation", "Add", "Save")) {
            assertEquals(false, browser.run("!!test.button(" + Json.write(reserved) + ", document.querySelector('#main'))"), reserved + " is offered to someone who may only read");
        }
        answersWith("GET /Marti/api/missions/Bare", "{\"data\":[{\"name\":\"Bare\",\"createTime\":" + THEN + "}]}");
        answersWith("GET /Marti/api/missions/Bare/subscriptions/roles", "{}");
        again("missions/Bare");
        shows("0 map item(s)");
        shows("0 file(s)");
        shows("0 log entries");
    }

    @Test
    void aFileWithoutANameIsOfferedByItsHash() throws Exception {
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/Empty?groups=Blue&creatorUid=EMPTY-1", null);
        signIn(BLUE);
        answersWith("GET /Marti/api/missions/Empty", "{\"data\":[{\"name\":\"Empty\",\"createTime\":" + THEN + "}]}");
        answersWith("GET /Marti/api/missions/Empty/role", "{\"data\":{\"type\":\"MISSION_OWNER\",\"permissions\":[\"MISSION_WRITE\"]}}");
        answersWith("GET /Marti/api/files/metadata", "{\"data\":[{\"hash\":\"feed01\",\"size\":1}]}");
        open("missions/Empty");
        assertEquals("feed01", browser.run("[...document.querySelectorAll('#main select option')].find((o) => o.value === 'feed01').innerText"));
    }

    @Test
    void aReporterWhoIsAnOwnerSeesNobodyToInvite() throws Exception {
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/Alone?groups=Blue&creatorUid=ALONE-1", null);
        signIn(ADMIN);
        answers("GET /Marti/api/subscriptions/all", 403, Json.map("error", "not for you"));
        open("missions/Alone");
        shows("No TAK devices are connected to invite or send to.");
        shows("0 log entries");
        answersWith("GET /Marti/api/subscriptions/all", "{\"data\":[{\"clientUid\":\"D-1\",\"takClient\":true,\"callsign\":\"Kilo\",\"username\":\"kim\"}]}");
        answers("PUT /Marti/api/missions/Alone/invite/clientUid/D-1", 500, Json.map("error", "it left"));
        open("help");
        open("missions/Alone");
        browser.click("Send invitation");
        shows("Choose a device first.");
        browser.type("select[aria-label=Device]", "D-1");
        browser.click("Send invitation");
        shows("it left");
    }

    @Test
    void someoneWithoutAnAccountHereSeesNoAccountForms() throws Exception {
        signIn(BLUE);
        answers("GET /api/account", 404, Json.map("error", "no account"));
        open("account");
        shows("Change password");
        assertFalse(browser.text("#main").contains("Two-step"), browser.text("#main"));
        answersWith("GET /api/account", "{\"email\":\"blair@example.org\",\"emailEnabled\":true,\"twoFactor\":\"\"}");
        answers("POST /api/account/2fa/enable", 503, Json.map("error", "mail is down"));
        open("help");
        open("account");
        browser.click("Use emailed codes");
        shows("mail is down");
        answersWith("GET /api/account", "{\"email\":\"\",\"twoFactor\":\"email\",\"recoveryCodes\":3}");
        open("help");
        open("account");
        row("Method", "Emailed code");
    }

    @Test
    void aPictureThatCannotBeLoadedSaysSo() throws Exception {
        signIn(ADMIN);
        answersWith("GET /Marti/api/files/metadata", "{\"data\":[{\"hash\":\"nothing\",\"mimeType\":\"image/png\"},{\"hash\":\"text\"}]}");
        open("annotate");
        assertEquals("nothing", browser.run("document.querySelector('#main select').options[1].text"));
        browser.type("#main select", "nothing");
        shows("The image could not be loaded.");
        expected("404", "hash=nothing");
        browser.type("#main select", "");
        browser.click("Save a copy");
        shows("Choose an image first.");
    }

    @Test
    void feedsAndInputsSayWhatIsWrong() throws Exception {
        signIn(ADMIN);
        String input = "\"port\":1,\"protocol\":\"tcp\",\"auth\":\"\"";
        answersWith("GET /Marti/api/inputs", "{\"data\":[{\"input\":{\"name\":\"busy\"," + input + "},\"error\":\"port in use\",\"numClients\":0,\"messagesReceived\":0},"
                + "{\"input\":{\"name\":\"halted\"," + input + ",\"filtergroup\":[\"Blue\"]},\"running\":false,\"numClients\":0,\"messagesReceived\":0},"
                + "{\"input\":{\"name\":\"fed\"," + input + "},\"dataFeedUuid\":\"u\",\"running\":true,\"numClients\":0,\"messagesReceived\":0}]}");
        answersWith("GET /Marti/api/datafeeds", "{\"data\":[{\"name\":\"failing\",\"uuid\":\"a\",\"error\":\"no route\",\"protocol\":\"tcp\",\"port\":5},{\"name\":\"rule\",\"uuid\":\"b\",\"type\":\"Predicate\",\"enabled\":false},"
                + "{\"name\":\"plain\",\"uuid\":\"c\",\"enabled\":true,\"lastSeen\":" + THEN + "}]}");
        open("feeds");
        row("busy", "port in use", "Anonymous group");
        row("halted", "Stopped", "Blue");
        row("fed", "Listening", "Everyone");
        row("failing", "no route", "TCP 5", "None yet");
        row("rule", "Predicate", "Off");
        row("plain", "Listening", "ago");
        answersWith("PUT /Marti/api/inputs/config", "{}");
        for (String way : List.of("disable", "enable")) {
            live.server.changeConfig(c -> c.storeForwardChat = "disable".equals(way));
            again("feeds");
            answersWith("PUT /Marti/api/inputs/storeForwardChat/" + way, "{}");
            browser.run("[...document.querySelectorAll('#main input[type=checkbox]')].forEach((box) => { box.checked = " + "enable".equals(way) + "; })");
            browser.run("[...document.querySelectorAll('#main form')].find((f) => f.innerText.includes('chat')).requestSubmit()");
            asked("PUT /Marti/api/inputs/storeForwardChat/" + way, 1);
            shows("Messaging settings saved.");
        }
    }

    @Test
    void smallThingsAreSaidInEveryState() throws Exception {
        signIn(ADMIN);
        answersWith("GET /api/calls", "{\"enabled\":false}");
        open("calls");
        shows("Calls are turned off. Turn them on below.");
        answersWith("GET /Marti/ErrorLog", "[{\"id\":\"a\",\"uid\":\"OLD-1\",\"time\":\"2026-12-01T00:00:00Z\",\"filename\":\"a.txt\",\"size\":1},{\"id\":\"b\",\"uid\":\"NEW-1\",\"callsign\":\"November\",\"time\":" + THEN + ",\"filename\":\"b.txt\",\"size\":1}]");
        open("logs");
        shows("2 device log(s)");
        assertTrue(browser.text("#main").indexOf("November") < browser.text("#main").indexOf("OLD-1"), "the newest log is not first");
        answersWith("GET /api/status", Json.write(Json.map("version", "1", "ports", Json.map("enroll", -1, "tls", 7000))));
        open("help");
        shows("enroll on port 8446.");
        shows(":7000");
        answersWith("GET /api/storage", "{\"stores\":[{\"name\":\"resting\",\"records\":-1,\"bytes\":5}]}");
        open("database");
        browser.untilTrue("document.querySelector('#main h1').innerText === 'Database'");
        answersWith("GET /api/chat", "[{\"uid\":\"m\",\"to\":\"All\",\"text\":\"unsigned\",\"time\":" + THEN + "}]");
        open("chat");
        shows("Unknown");
        open("connect");
        String address = String.valueOf(browser.run("location.href"));
        browser.run("document.querySelectorAll('#main form').forEach((form) => form.requestSubmit())");
        assertEquals(address, browser.run("location.href"), "pressing Enter in a form left the page");
    }

    /** A number field that is emptied means the usual value, not zero. */
    @Test
    void emptiedNumbersMeanTheUsualValues() throws Exception {
        live.server.changeConfig(c -> c.emailPort = 2525);
        signIn(ADMIN);
        browser.run("{ const real = window.fetch; window.bodies = []; window.fetch = async (address, options) => { if ((options?.method || 'GET') === 'GET') return real(address, options); bodies.push(String(options.body)); return new Response('{}', { headers: { 'Content-Type': 'application/json' } }); }; }");
        for (String[] one : new String[][] {{"voice", "\"port\":64738"}, {"security", "\"challengePort\":80"}, {"calls", "\"turnPort\":0"}, {"settings", "\"email\":{\"port\":0}"}}) {
            open(one[0]);
            browser.run("bodies.length = 0; document.querySelectorAll('#main input[type=number]').forEach((field) => { field.value = ''; field.required = false; })");
            browser.run("document.querySelectorAll('#main form').forEach((form) => { form.noValidate = true; form.requestSubmit(); })");
            browser.untilTrue("bodies.some((body) => body.includes(" + Json.write(one[1]) + "))");
            assertFalse(String.valueOf(browser.run("bodies.join()")).contains("null,"), one[0] + " sends " + browser.run("bodies.join()"));
        }
    }

    /** A refused download says why on the page it was asked for, which stays open. */
    @Test
    void aRefusedDownloadLeavesThePageOpen() throws Exception {
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/Lost?groups=Blue&creatorUid=LOST-1", null);
        signIn(ADMIN);
        browser.run("window.isSamePage = true");
        Map<String, List<String>> downloads = new LinkedHashMap<>();
        downloads.put("connect", List.of("Package with certificate", "Enrollment package", "Unencrypted TCP package"));
        downloads.put("search", List.of("KML tracks", "CoT XML", "CSV"));
        downloads.put("missions/Lost", List.of("Export KML"));
        for (String address : List.of("/api/packages/cert", "/api/packages/enroll", "/api/packages/tcp", "/api/cot/export", "/Marti/api/missions/Lost/kml")) {
            answers("GET " + address, 403, "not for you");
        }
        for (Map.Entry<String, List<String>> page : downloads.entrySet()) {
            for (String button : page.getValue()) {
                open("help");
                open(page.getKey());
                browser.click(button);
                browser.untilTrue("document.body.innerText.includes('not for you')");
                assertEquals(true, browser.run("window.isSamePage"), button);
            }
        }
        browser.problems.removeIf(problem -> problem.startsWith("script error") && problem.contains("not for you"));
    }

    /** The server itself turns these down, because the mission is gone and the session has ended. */
    @Test
    void aLargeDownloadThatFailsLeavesThePageOpen() throws Exception {
        browser.call("Browser.setDownloadBehavior", "behavior", "allow", "downloadPath", live.dir.toString());
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/Gone?groups=Blue&creatorUid=GONE-1", null);
        signIn(ADMIN);
        browser.run("window.isSamePage = true");
        open("missions/Gone");
        live.expect(200, BLUE, "DELETE", "/Marti/api/missions/Gone?creatorUid=GONE-1", null);
        browser.click("Download as data package");
        browser.run("new Promise((done) => setTimeout(done, 1000))");
        assertEquals(true, browser.run("window.isSamePage"), "the page was replaced by the server's answer");
        shows("Download as data package");
        open("backup");
        answers("GET /api/status", 200, Json.parse(live.get(ADMIN, "/api/status")));
        browser.call("Network.clearBrowserCookies");
        browser.click("Download backup");
        browser.untilTrue("document.body.innerText.includes('Your session has ended. Log in again.')");
        assertEquals(true, browser.run("window.isSamePage"));
        expected("401", "/api/me");
    }

    @Test
    void theSignInPageWorksWithoutItsExtras() throws Exception {
        signIn(ADMIN);
        open("help");
        answers("GET /api/auth/options", 500, "");
        signOut();
        assertEquals(false, browser.run("document.querySelector('#app').innerText.includes('Forgot your password?')"));
        answers("POST /api/password/forgot", 503, Json.map("error", "mail is down"));
        browser.run("location.hash = '#/forgot'");
        browser.untilTrue("!!document.querySelector('#app input[autocomplete=username]') && !document.querySelector('#app input[type=password]')");
        browser.type("#app input[autocomplete=username]", ADMIN);
        browser.run("document.querySelector('#app form').requestSubmit()");
        browser.shows("#app", "mail is down");
    }

    @Test
    void oneFailedReadingOfTheStatusDoesNotEndTheReadings() throws Exception {
        openSignIn();
        repeatFaster();
        signIn(ADMIN);
        answers("GET /api/status", 503, "busy");
        asked("GET /api/status", 2);
        Map<String, Object> status = Json.parseObject(live.get(ADMIN, "/api/status"));
        status.put("nodeId", "another-id");
        answers("GET /api/status", 200, status);
        browser.untilTrue("document.body.innerText.includes('another-id')");
    }

    @Test
    void profilesMissingTheirDetailsAreShown() throws Exception {
        signIn(ADMIN);
        answers("GET /api/groups", 500, "");
        answersWith("GET /Marti/api/device/profile", "{\"data\":[{\"id\":1,\"name\":\"Idle\",\"type\":\"\"},{\"id\":2,\"name\":\"Eager\",\"active\":true,\"applyOnEnrollment\":true,\"groupNames\":[\"Blue\",\"Red\"]}]}");
        open("profiles");
        row("Idle", "Never", "Everyone", "Off");
        row("Eager", "On enrollment", "Blue, Red", "Active");
        answersWith("GET /Marti/api/device/profile/Idle", "{\"data\":{\"id\":1,\"name\":\"Idle\",\"type\":\"\"}}");
        answersWith("GET /Marti/api/device/profile/Idle/files", "{\"data\":[]}");
        open("profiles/Idle");
        shows("Everyone");
        open("feeds");
        shows("Data feeds");
    }

    @Test
    void aProfileIsDownloadedAsADataPackage() throws Exception {
        browser.call("Browser.setDownloadBehavior", "behavior", "allow", "downloadPath", live.dir.toString());
        signIn(ADMIN);
        live.expect(200, ADMIN, "POST", "/Marti/api/device/profile/Packed?group=Blue", null);
        live.expect(200, ADMIN, "PUT", "/Marti/api/device/profile/Packed/file?filename=note.txt", "hello");
        open("profiles/Packed");
        browser.click("Download as data package");
        Browser.until(() -> {
            try (var files = java.nio.file.Files.list(live.dir)) {
                return files.anyMatch(file -> file.toString().endsWith(".zip"));
            }
        }, "no data package was saved");
    }

    @Test
    void actionsSayWhatTheControlServiceAnswered() throws Exception {
        signIn(ADMIN);
        String control = "{\"version\":\"1\",\"agent\":{\"version\":\"1\",\"serviceManager\":\"systemd\",\"os\":\"Linux\",\"vpn\":{}}}";
        answersWith("GET /api/control", control);
        answersWith("GET /api/update", "{\"current\":\"1\",\"settings\":{\"auto\":false,\"hour\":-1}}");
        open("remote");
        row("Installed", "No, it is installed when you connect");
        shows("No, it is installed when you join");
        open("overview");
        Map<String, Object> config = Json.parseObject(live.get(ADMIN, "/api/config"));
        config.remove("updates");
        answers("GET /api/config", 200, config);
        answersWith("PATCH /api/config", "{\"config\":{}}");
        browser.run("[...document.querySelectorAll('#main form')].find((form) => form.querySelector('select option[value=\"-1\"]')).requestSubmit()");
        asked("PATCH /api/config", 1);
        shows("Update settings saved.");
        answers("GET /api/update", 500, "");
        answers("GET /api/cluster", 500, "");
        again("overview");
        gone("Update settings");
        open("federation");
        gone("Create join code");
    }

    @Test
    void joiningAClusterSaysWhatHappensNext() throws Exception {
        signIn(ADMIN);
        answersWith("POST /api/cluster/join", "{\"message\":\"Joined. The server restarts.\"}");
        open("federation");
        browser.fill("Cluster", "Join code", "jtak-cluster:abc");
        browser.clickInPanel("Cluster", "Join");
        shows("Joined. The server restarts.");
    }

    @Test
    void checklistsAndTemplatesAreNamedAsWellAsTheyCanBe() throws Exception {
        signIn(ADMIN);
        answers("GET /Marti/api/excheck/checklist/active", 200, "<checklists><checklist><checklistDetails><name>Bridge</name><creatorUid>D-7</creatorUid><uid>c</uid></checklistDetails></checklist></checklists>");
        open("checklists");
        row("Bridge", "D-7");
        browser.run("{ const real = window.fetch; window.types = []; window.fetch = async (address, options) => { if (options?.method !== 'POST') return real(address, options); types.push(options.headers['Content-Type']); return new Response('no', { status: 400 }); }; }");
        for (String name : List.of("tasks.csv", "TASKS.XML")) {
            chosen(name);
            browser.run("{ const form = document.querySelector('#main input[type=file]').form; form.querySelector('input[type=text]').value = 'Tasks'; form.requestSubmit(); }");
            browser.untilTrue("types.length > 0 && test.isShown(document.querySelector('#main .error'))");
        }
        browser.untilTrue("types.join() === 'text/csv,application/xml'");
    }

    @Test
    void aPictureThatCannotBeSavedSaysWhy() throws Exception {
        signIn(ADMIN);
        String hash = String.valueOf(browser.run("""
                (async () => {
                  const canvas = document.createElement("canvas");
                  const picture = await new Promise((done) => canvas.toBlob(done));
                  const answer = await fetch("/api/files?name=plain.png", { method: "POST", headers: { "Content-Type": "image/png" }, body: picture });
                  return (await answer.json()).hash;
                })()
                """));
        open("annotate");
        browser.type("#main select", hash);
        browser.untilTrue("test.isShown(document.querySelector('canvas.annotate'))");
        answers("POST /api/files", 507, "the disk is full");
        browser.click("Save a copy");
        shows("the disk is full");
    }

    @Test
    void recordsWithoutANameAreCalledByTheirId() throws Exception {
        signIn(ADMIN);
        browser.saysYes = false;
        answersWith("GET /api/files", "[{\"uid\":\"FILE-1\",\"hash\":\"aa\",\"size\":1}]");
        answersWith("GET /Marti/ErrorLog", "[{\"id\":\"a\",\"uid\":\"LOG-1\",\"time\":" + THEN + ",\"filename\":\"a.txt\",\"size\":1}]");
        answersWith("GET /Marti/api/citrap", "[{\"id\":\"REPORT-1\",\"dateTime\":" + THEN + "}]");
        for (Map.Entry<String, String> one : Map.of("files", "Delete FILE-1?", "logs", "Delete this log from LOG-1?", "reports", "Delete the report REPORT-1?").entrySet()) {
            open(one.getKey());
            browser.questions.clear();
            browser.run("test.button('Delete', document.querySelector('#main table')).click()");
            assertEquals(List.of(one.getValue()), List.copyOf(browser.questions));
        }
    }

    /** Settings from an older version may lack whole parts, which then show their usual values. */
    @Test
    void settingsWithoutTheirPartsAreShown() throws Exception {
        signIn(ADMIN);
        Map<String, Object> config = Json.parseObject(live.get(ADMIN, "/api/config"));
        config.keySet().removeAll(List.of("email", "name", "voice", "acme", "vbm"));
        answers("GET /api/config", 200, config);
        answers("GET /api/letsencrypt", 500, "");
        answersWith("GET /api/voice", "{\"enabled\":true,\"address\":\"h\",\"port\":64738,\"url\":\"mumble://h\",\"packets\":5,\"users\":[]}");
        answers("GET /Marti/api/plugins/info/all", 500, "");
        answersWith("GET /vbm/api/config", "{}");
        for (String page : List.of("settings", "security", "voice", "vbm", "plugins")) {
            open(page);
            assertFalse(browser.text("#main").contains("undefined"), browser.text("#main"));
        }
        open("security");
        shows("No certificate yet");
        answersWith("GET /api/letsencrypt", "{\"expires\":" + THEN + "}");
        again("security");
        shows("Valid until");
        open("voice");
        assertEquals(true, browser.run("[...document.querySelectorAll('#main input, #main textarea')].some((field) => field.placeholder === 'Welcome to JTAK Server voice.')"));
    }

    @Test
    void pluginSettingsWithoutValuesOrChoicesAreShown() throws Exception {
        signIn(ADMIN);
        answersWith("GET /api/server-plugins", "[{\"name\":\"bare\",\"schema\":[{\"key\":\"mode\",\"type\":\"select\"},{\"key\":\"title\"}]}]");
        open("plugins");
        shows("bare");
    }

    @Test
    void tokensSayWhenTheyExpire() throws Exception {
        signIn(ADMIN);
        answersWith("GET /api/tokens", "[{\"id\":\"a\",\"name\":\"forever\"},{\"id\":\"b\",\"name\":\"for now\",\"expires\":" + THEN + "}]");
        open("tokens");
        row("forever", "Never");
        row("for now", "2026-12-24");
    }

    @Test
    void emptiedHubRulesCountAsNone() throws Exception {
        signIn(ADMIN);
        answersWith("PUT /api/fedhub/policy", "{}");
        open("federation");
        browser.run("{ const save = test.button('Save hub policy'); save.form.querySelector('textarea').value = ''; save.click(); }");
        asked("PUT /api/fedhub/policy", 1);
    }

    @Test
    void chartsOfAPageThatWasLeftAreNotDrawn() throws Exception {
        signIn(ADMIN);
        browser.run("window.held = []; { const wait = window.setTimeout; window.setTimeout = (run, millis) => (millis === 0 ? held.push(run) : wait(run, millis)); }");
        open("performance");
        browser.untilTrue("held.length > 0");
        browser.run("window.left = document.querySelector('canvas.chart'); window.width = left.width");
        open("help");
        browser.run("held.forEach((draw) => draw())");
        assertEquals(true, browser.run("left.width === width"));
    }

    @Test
    void aSavedFileIsLetGoAfterAWhile() throws Exception {
        signIn(ADMIN);
        browser.run("{ const wait = window.setTimeout; window.setTimeout = (run, millis) => wait(run, millis > 10000 ? 1 : millis); const real = URL.revokeObjectURL; window.letGo = []; URL.revokeObjectURL = (address) => { letGo.push(address); real.call(URL, address); }; }");
        answers("GET /api/cot/export", 200, "a,b");
        open("search");
        browser.click("CSV");
        browser.untilTrue("letGo.length === 1 && letGo[0].startsWith('blob:')");
    }
}
