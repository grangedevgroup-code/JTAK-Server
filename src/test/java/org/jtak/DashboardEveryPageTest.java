package org.jtak;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jtak.pki.CertAuthority;
import org.jtak.util.Json;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Rules that hold for every page of the dashboard, tried on a server that has something to show on each. */
class DashboardEveryPageTest extends BrowserTest {
    private static final String REFUSAL = "a made-up refusal";
    private static final int SETTLE_MILLIS = 60;
    private static final int FEWEST_CHANGES = 100;
    private static final int FEWEST_QUESTIONS = 25;

    // With the usual ports these pages would show a server that is off whenever another program has the port.
    @Override
    void configure(Config c) throws IOException {
        c.voice.putAll(Json.map("enabled", true, "port", TestPorts.free()));
        c.video.putAll(Json.map("enabled", true, "rtspPort", TestPorts.free(), "rtpPort", 0, "rtmpPort", TestPorts.free()));
    }

    @BeforeAll
    void fillTheServer() throws Exception {
        live.server.directory.ensureGroup("Night shift");
        live.server.tokens.create(ADMIN, "script", 1);
        CertAuthority.Issued issued = live.server.ca.issueClient(BLUE, Duration.ofDays(1));
        live.server.directory.recordCert(issued.cert(), BLUE, "", "test");
        live.expect(200, BLUE, "POST", "/Marti/ErrorLog?uid=LOGS-1&callsign=Logger", "it broke");
        live.expect(200, BLUE, "POST", "/Marti/sync/upload?name=plan.txt&uid=PLAN-FILE", "the plan");
        live.expect(200, ADMIN, "POST", "/Marti/api/datafeeds", json("name", "planes", "port", TestPorts.free()));
        live.expect(200, ADMIN, "POST", "/Marti/api/maplayers", json("name", "Contours", "url", tileAddress(), "enabled", true));
        live.expect(200, ADMIN, "POST", "/Marti/api/injectors/cot/uid", json("uid", "INJ-UID", "toInject", "<color argb='-1'/>"));
        live.expect(200, BLUE, "POST", "/Marti/api/video", Json.write(Json.map("uuid", "gate", "alias", "Gate", "feeds", List.of(Json.map("url", "rtsp://192.0.2.9:554/gate")))));
        live.expect(200, BLUE, "POST", "/Marti/api/excheck/template?clientUid=X-1&name=Convoy", "Number,Task\nLineNumber,Text\n1,Check fuel\n");
        byte[] report = MapPointsTest.zip(Map.of("a/report.xml", "<report id=\"R-1\" type=\"SPOT\" title=\"Bridge out\" userCallsign=\"Otter\" dateTime=\"2026-12-01T10:00:00Z\""
                + " location=\"POINT (-65.4 12.3)\" importance=\"HIGH\"/>"));
        assertEquals(201, live.send(BLUE, "POST", "/Marti/api/citrap?clientUid=OTTER", report).statusCode());
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/Patrol?groups=Blue&creatorUid=PATROL-1", null);
        String plan = Json.str(live.server.files.get("PLAN-FILE"), "hash", "");
        live.expect(200, BLUE, "PUT", "/Marti/api/missions/Patrol/contents?creatorUid=PATROL-1", json("hashes", List.of(plan), "uids", List.of("POINT-1")));
        live.expect(201, BLUE, "POST", "/Marti/api/missions/logs/entries", json("content", "left the gate", "creatorUid", "PATROL-1", "missionNames", List.of("Patrol")));
        live.expect(200, ADMIN, "POST", "/Marti/api/device/profile/Standard?group=Blue", null);
    }

    private static String prints(String page) {
        return page.replaceAll("\\d[\\d.,:]*", "#").replaceAll("# (s|min|h) ago", "# ago").replaceAll("# [KMGT]?B\\b", "# B");
    }

    private Map<String, String> everyPage() throws Exception {
        List<String> all = new ArrayList<>(pages());
        all.removeAll(List.of("map", "performance"));
        all.addAll(List.of("missions/Patrol", "profiles/Standard"));
        Map<String, String> shown = new LinkedHashMap<>();
        for (String page : all) {
            open(page);
            shown.put(page, prints(browser.text("#main")));
        }
        return shown;
    }

    /** What the server leaves out must read the same as what it sends empty, whichever version of it answers. */
    @Test
    void emptyValuesMayBeLeftOut() throws Exception {
        signIn(ADMIN);
        // Some pages only look the same once each of them was open before.
        everyPage();
        Map<String, String> usual = everyPage();
        browser.run("""
                {
                  const real = window.fetch;
                  const isEmpty = (v) => v === null || v === "" || v === false || (typeof v === "object" && Object.keys(v).length === 0);
                  const without = (v) => {
                    if (Array.isArray(v)) return v.map(without);
                    if (v === null || typeof v !== "object") return v;
                    return Object.fromEntries(Object.entries(v).map(([k, inner]) => [k, without(inner)]).filter(([, inner]) => !isEmpty(inner)));
                  };
                  window.fetch = async (address, options) => {
                    const answer = await real(address, options);
                    if ((options?.method || "GET") !== "GET" || !(answer.headers.get("Content-Type") || "").includes("json")) return answer;
                    return new Response(JSON.stringify(without(await answer.json())), { status: answer.status, headers: { "Content-Type": "application/json" } });
                  };
                }
                """);
        Map<String, String> sparse = everyPage();
        assertEquals(String.join("\n\n", usual.values()), String.join("\n\n", sparse.values()));
    }

    @Test
    void aPageThatCannotLoadSaysWhy() throws Exception {
        signIn(ADMIN);
        List<String> all = new ArrayList<>(pages());
        all.removeAll(List.of("search", "backup"));
        browser.run("window.fetch = async () => new Response(JSON.stringify({ error: " + Json.write(REFUSAL) + " }), { status: 500, headers: { 'Content-Type': 'application/json' } }); null");
        List<String> silent = new ArrayList<>();
        for (String page : all) {
            open(page);
            if (!browser.text("#main").contains(REFUSAL)) {
                silent.add(page + ": " + browser.text("#main"));
            }
        }
        assertEquals(List.of(), silent);
    }

    /** Fills every form and keeps a list of the changes a page asks for, which are all refused. */
    private void refuseEveryChange() throws Exception {
        browser.run("""
                {
                  const real = window.fetch;
                  window.changes = [];
                  window.fetch = async (address, options) => {
                    const method = options?.method || "GET";
                    if (method === "GET") return real(address, options);
                    changes.push(method + " " + address);
                    return new Response(JSON.stringify({ error: "%s" }), { status: 500, headers: { "Content-Type": "application/json" } });
                  };
                  window.buttons = () => [...document.querySelectorAll("#main button, #main input[type=checkbox]")].filter((b) => test.isShown(b) && !b.disabled);
                  const example = { number: "1", email: "a@example.org", url: "https://example.org" };
                  window.fillIn = () => {
                    for (const e of document.querySelectorAll("#main input, #main textarea, #main select")) {
                      if (e.type === "file") {
                        const chosen = new DataTransfer();
                        for (const name of ["x.jar", "x.sig"].slice(0, e.multiple ? 2 : 1)) chosen.items.add(new File(["x"], name));
                        e.files = chosen.files;
                      } else if (e.tagName === "SELECT") {
                        if (e.selectedIndex < 1 && e.options.length > 1) e.selectedIndex = 1;
                      } else if (!e.value && e.type !== "checkbox" && e.type !== "radio") {
                        e.value = example[e.type] || "x";
                      }
                    }
                  };
                }
                """.formatted(REFUSAL));
    }

    /** What pressing one button did, with the changes it asked for and whether the page asked a question first. */
    private record Press(String page, String button, String changes, boolean isAsked, String shown) {
        @Override
        public String toString() {
            return page + ", " + button.strip().replace("\n", " ") + ": " + changes;
        }
    }

    private List<Press> pressEverything() throws Exception {
        List<Press> presses = new ArrayList<>();
        List<String> all = new ArrayList<>(pages());
        all.remove("map");
        all.addAll(List.of("missions/Patrol", "profiles/Standard"));
        for (String page : all) {
            open(page);
            int count = ((Number) browser.run("buttons().length")).intValue();
            for (int i = 0; i < count; i++) {
                open("help");
                open(page);
                browser.questions.clear();
                Object button = browser.run("changes.length = 0; fillIn(); { const b = buttons()[" + i + "]; if (b) b.click(); b ? b.innerText || b.parentElement.innerText : 'gone'; }");
                browser.run("new Promise((done) => setTimeout(done, " + SETTLE_MILLIS + "))");
                assertEquals("object", browser.run("typeof window.changes"), page + ", " + button + " left the page");
                presses.add(new Press(page, String.valueOf(button), String.valueOf(browser.run("changes.join()")), !browser.questions.isEmpty(), String.valueOf(browser.run("document.body.innerText"))));
            }
        }
        browser.problems.removeIf(problem -> problem.startsWith("script error") && problem.contains(REFUSAL));
        // The made-up recording has no film behind it.
        expected("404", "/api/video/recordings/gate/a.mp4");
        return presses;
    }

    @Test
    void everyRefusedChangeSaysWhy() throws Exception {
        signIn(ADMIN);
        browser.typed = "something";
        rareStates();
        refuseEveryChange();
        List<Press> changes = pressEverything().stream().filter(press -> !press.changes.isEmpty()).toList();
        assertEquals(List.of(), changes.stream().filter(press -> !press.shown.contains(REFUSAL)).toList());
        assertTrue(changes.size() > FEWEST_CHANGES, changes.size() + " changes were tried: " + changes);
    }

    @Test
    void answeringNoChangesNothing() throws Exception {
        signIn(ADMIN);
        browser.saysYes = false;
        rareStates();
        refuseEveryChange();
        List<Press> asked = pressEverything().stream().filter(Press::isAsked).toList();
        assertEquals(List.of(), asked.stream().filter(press -> !press.changes.isEmpty()).toList());
        assertTrue(asked.size() > FEWEST_QUESTIONS, asked.size() + " buttons asked first: " + asked);
    }

    /** States a test server is rarely in, so that their buttons are there to be pressed too. */
    private void rareStates() throws Exception {
        String then = "\"2026-12-24T18:00:00Z\"";
        Map<String, String> states = new LinkedHashMap<>();
        states.put("/api/video/streams", "{\"enabled\":true,\"publishURL\":\"rtsp://h/NAME\",\"rtmpURL\":\"rtmp://h\",\"rtmpPort\":1935,\"rtspPort\":8554,\"streams\":[{\"path\":\"gate\",\"publisher\":\"kim\",\"codecs\":[\"H264\"],\"readers\":1,\"started\":" + then + ",\"rtsp\":\"rtsp://h/gate\"},"
                + "{\"path\":\"yard\",\"readers\":0,\"started\":" + then + ",\"rtsp\":\"rtsp://h/yard\"}]}");
        states.put("/api/video/recordings", "[{\"path\":\"gate\",\"file\":\"a.mp4\",\"start\":" + then + ",\"size\":10,\"duration\":5,\"width\":64,\"height\":48}]");
        states.put("/api/cluster", "{\"enabled\":true,\"url\":\"https://one\",\"nodes\":[{\"name\":\"two\",\"url\":\"https://two\",\"state\":\"connected\",\"synced\":true,\"devices\":2,\"received\":3,\"sent\":4},"
                + "{\"name\":\"three\",\"url\":\"https://three\",\"state\":\"connected\",\"synced\":false},{\"name\":\"four\",\"state\":\"connecting\",\"error\":\"refused\"},{\"name\":\"five\",\"state\":\"connecting\"}]}");
        states.put("/api/fedhub/policy", "{\"enabled\":true,\"rules\":[],\"edges\":[],\"groupSets\":{},\"nodes\":[{\"id\":\"n1\",\"type\":\"token\",\"name\":\"Partners\",\"tokens\":[{\"id\":\"t1\",\"name\":\"first\",\"expires\":1800000000}]},"
                + "{\"id\":\"n2\",\"type\":\"token\"},{\"id\":\"n3\",\"type\":\"token\",\"tokens\":[{\"id\":\"t2\",\"name\":\"second\"}]}]}");
        states.put("/api/fedhub/connections", "[{\"name\":\"north\",\"kind\":\"federate\",\"direction\":\"INBOUND\",\"remote\":\"10.0.0.1\",\"nodes\":[\"n1\",\"n9\"]},{\"name\":\"south\",\"kind\":\"link\",\"remote\":\"10.0.0.2\",\"nodes\":[]}]");
        states.put("/Marti/api/activeconnections", "{\"data\":[{\"name\":\"north\",\"direction\":\"INBOUND\",\"version\":\"2\",\"since\":" + then + ",\"messagesReceived\":1,\"messagesSent\":2,\"contacts\":3},"
                + "{\"name\":\"south\",\"direction\":\"OUTBOUND\",\"version\":\"1\",\"since\":" + then + ",\"messagesReceived\":1,\"messagesSent\":2,\"contacts\":3}]}");
        String outgoing = "\"address\":\"h\",\"port\":9001,\"protocolVersion\":2,\"enabled\":";
        states.put("/Marti/api/outgoingconnections", "{\"data\":[{\"outgoingConnection\":{\"displayName\":\"up\",\"useToken\":true," + outgoing + "true},\"connectionInfoSummary\":{\"connectionStatusValue\":\"CONNECTED\"}},"
                + "{\"outgoingConnection\":{\"displayName\":\"off\"," + outgoing + "false}},{\"outgoingConnection\":{\"displayName\":\"trying\"," + outgoing + "true},\"connectionInfoSummary\":{\"connectionStatusValue\":\"CONNECTING\"}},"
                + "{\"outgoingConnection\":{\"displayName\":\"failing\"," + outgoing + "true},\"connectionInfoSummary\":{\"connectionStatusValue\":\"WAITING_TO_RETRY\",\"lastError\":\"no route\"}}]}");
        states.put("/api/voice", "{\"enabled\":true,\"address\":\"h\",\"port\":64738,\"url\":\"mumble://h\",\"packets\":5,\"users\":[{\"session\":1,\"name\":\"kim\",\"since\":" + then + ",\"remote\":\"10.0.0.1\"}]}");
        states.put("/api/clients", "[{\"id\":\"1\",\"callsign\":\"\",\"user\":\"kim\",\"kind\":\"tls\",\"remote\":\"10.0.0.1:5\",\"received\":1,\"sent\":2,\"connected\":" + then + ",\"lastSeen\":" + then + "},"
                + "{\"id\":\"2\",\"callsign\":\"Lima\",\"user\":\"lee\",\"kind\":\"tls\",\"remote\":\"10.0.0.2:5\",\"received\":1,\"sent\":2,\"connected\":" + then + ",\"lastSeen\":" + then + "}]");
        states.put("/api/subscriptions/static", "[{\"uid\":\"fixed\",\"protocol\":\"udp\",\"host\":\"h\",\"port\":1,\"state\":\"failed\",\"error\":\"no route\"},{\"uid\":\"second\",\"protocol\":\"tcp\",\"host\":\"h\",\"port\":1,\"state\":\"open\",\"groups\":[\"Blue\"],\"sent\":4}]");
        states.put("/api/emergencies", "[{\"uid\":\"SOS-1\",\"callsign\":\"\",\"type\":\"911\",\"time\":" + then + ",\"lat\":1,\"lon\":2},{\"uid\":\"SOS-2\",\"callsign\":\"Mike\",\"type\":\"911\",\"time\":" + then + ",\"lat\":1,\"lon\":2}]");
        states.put("/Marti/api/token", "{\"data\":[{\"token\":\"a\",\"username\":\"kim\",\"expired\":true,\"expiresAt\":" + then + "},{\"token\":\"b\",\"username\":\"lee\",\"expired\":false}]}");
        states.put("/Marti/api/subscriptions/all", "{\"data\":[{\"clientUid\":\"D-1\",\"takClient\":true,\"callsign\":\"Kilo\",\"username\":\"kim\"},{\"clientUid\":\"D-2\",\"takClient\":true},{\"clientUid\":\"D-3\"}]}");
        states.put("/api/plugins", "[{\"id\":\"p\",\"name\":\"Tool\",\"file\":\"p.apk\",\"package\":\"org.p\",\"version\":\"1\",\"revision\":3,\"atakVersion\":\"5.5\",\"size\":5,\"enrollment\":true,\"connection\":true},"
                + "{\"id\":\"q\",\"name\":\"Other\",\"file\":\"q.apk\",\"package\":\"org.q\",\"version\":\"1\",\"size\":5}]");
        states.put("/api/users", "[{\"name\":\"kim\",\"inGroups\":[],\"outGroups\":[],\"pending\":\"verify\",\"created\":" + then + "},{\"name\":\"lee\",\"inGroups\":[],\"outGroups\":[],\"twoFactor\":\"totp\",\"created\":" + then + "}]");
        for (String kind : List.of("cert", "enroll", "tcp")) {
            states.put("/api/packages/" + kind, "{}");
        }
        states.put("/api/account", "{\"email\":\"kim@example.org\",\"emailEnabled\":true,\"twoFactor\":\"\"}");
        states.put("/api/control", "{\"version\":\"1\",\"agent\":{\"version\":\"0\",\"serviceManager\":\"systemd\",\"os\":\"Linux\",\"vpn\":{\"tailscale\":{\"installed\":true,\"state\":\"\"},\"zerotier\":{\"installed\":true,\"networks\":[{\"id\":\"01\",\"name\":\"n\",\"status\":\"OK\"}]}}}}");
        states.put("/api/update", "{\"current\":\"1\",\"latest\":\"2\",\"url\":\"https://example.org\",\"available\":true,\"newer\":true,\"checked\":" + then + ",\"settings\":{\"auto\":false,\"hour\":-1}}");
        for (Map.Entry<String, String> state : states.entrySet()) {
            answers("GET " + state.getKey(), 200, Json.parse(state.getValue()));
        }
    }

    private void row(String cell, String... parts) throws Exception {
        for (String part : parts) {
            browser.untilTrue("test.row(" + Json.write(cell) + ").innerText.includes(" + Json.write(part) + ")");
        }
    }

    @Test
    void rareStatesAreSaidInWords() throws Exception {
        signIn(ADMIN);
        rareStates();
        open("federation");
        row("up", "Token", "Connected");
        row("off", "Certificate", "Turned off");
        row("trying", "Connecting");
        row("failing", "Retrying", "no route");
        shows("They connected");
        shows("We connected");
        row("10.0.0.1", "federate, INBOUND", "Partners, n9");
        row("10.0.0.2", "link", "None");
        row("Partners", "first", "2027");
        row("n3", "second", "Never");
        row("two", "Connected, in sync", "2", "3", "4");
        row("three", "Connected, syncing");
        row("four", "Connecting", "refused");
        open("users");
        row("kim", "Email not confirmed");
        row("lee", "App");
        open("clients");
        row("fixed", "failed (no route)", "Everyone");
        row("second", "Blue", "4");
        open("issuedtokens");
        row("kim", "Expired");
        row("lee", "Never", "Active");
        open("atakplugins");
        row("Tool", "1 (3)", "5.5", "enrollment, connection");
        row("Other", "Any", "Nothing");
        open("emergency");
        row("SOS-1", "911");
        row("Mike", "911");
    }

    private void everyPageHolds() throws Exception {
        List<String> faults = new ArrayList<>();
        for (String page : pages()) {
            open(page);
            String shown = browser.text("#main");
            for (String part : List.of("undefined", "[object ", "NaN", "Cannot read", "Invalid Date", "is not a function")) {
                if (shown.contains(part)) {
                    faults.add(page + " shows " + part + ": " + shown);
                }
            }
        }
        assertEquals(List.of(), faults);
    }

    @Test
    void everyPageHoldsInRareStates() throws Exception {
        for (String user : List.of(ADMIN, BLUE)) {
            signIn(user);
            rareStates();
            everyPageHolds();
            signOut();
        }
    }

    @Test
    void everyPageHoldsOnAnEmptyServer() throws Exception {
        signIn(ADMIN);
        browser.run("""
                {
                  const real = window.fetch;
                  window.fetch = async (address, options) => {
                    const answer = await real(address, options);
                    if (!(answer.headers.get("Content-Type") || "").includes("json")) return answer;
                    let body = await answer.json();
                    if (Array.isArray(body)) body = [];
                    else if (Array.isArray(body?.data) && !String(address).includes("exchecktemplates")) delete body.data;
                    return new Response(JSON.stringify(body), { status: answer.status, headers: { "Content-Type": "application/json" } });
                  };
                }
                """);
        everyPageHolds();
    }
}
