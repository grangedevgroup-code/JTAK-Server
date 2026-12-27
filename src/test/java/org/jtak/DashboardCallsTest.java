package org.jtak;

import java.util.List;
import java.util.Map;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.PASSWORD;
import static org.jtak.LiveServer.RED;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Calls between two browsers with made-up cameras and microphones. */
class DashboardCallsTest extends BrowserTest {
    private static final String OTHERS_ARE_SEEN = "[...document.querySelectorAll('.call-tile:not(.me) video')].filter((v) => v.videoWidth > 0 && v.currentTime > 0.2).length";
    private static final String NO_CALL = "!document.querySelector('.call-overlay')";
    private Browser guest;

    @Override
    void configure(Config c) {
        c.calls = Json.map("turnPort", -1);
    }

    @BeforeAll
    void startGuest() throws Exception {
        guest = new Browser();
        for (Browser each : List.of(browser, guest)) {
            each.call("Page.addScriptToEvaluateOnNewDocument", "source",
                    """
                    window.sockets = [];
                    window.WebSocket = class extends WebSocket {
                      constructor(address) {
                        super(address);
                        window.sockets.push(this);
                        this.addEventListener("message", (got) => { if (got.data.includes('"hello"')) window.callId = JSON.parse(got.data).id; });
                      }
                    };
                    """);
        }
    }

    @AfterAll
    void stopGuest() throws Exception {
        if (guest != null) {
            guest.close();
        }
    }

    @AfterEach
    void theGuestHadNoProblem() throws Exception {
        List<String> problems = List.copyOf(guest.problems);
        guest.problems.clear();
        guest.open("about:blank");
        assertEquals(List.of(), problems);
    }

    private void page(Browser on, String user) throws Exception {
        on.call("Network.clearBrowserCookies");
        on.open(address());
        on.untilTrue("!!document.querySelector('input[name=username]')");
        on.type("input[name=username]", user);
        on.type("input[name=password]", PASSWORD);
        on.click("Log in");
        on.untilTrue("!!document.querySelector('#navmenu')");
        Browser.until(() -> on.problems.removeIf(problem -> problem.contains("/api/me")), "the sign-in page did not ask who is signed in");
        on.run("location.hash = '#/calls'");
        on.untilTrue("!!document.querySelector('#call_list')");
    }

    private void bothAreReady() throws Exception {
        page(browser, ADMIN);
        page(guest, BLUE);
        guest.shows("#call_list", ADMIN);
        browser.shows("#call_list", BLUE);
    }

    private static void inCall(Browser on, int others) throws Exception {
        on.untilTrue(OTHERS_ARE_SEEN + " === " + others);
    }

    private static void press(Browser on, String within, String name) throws Exception {
        on.untilTrue("!!test.button(" + Json.write(name) + ", document.querySelector(" + Json.write(within) + "))");
        on.run("test.button(" + Json.write(name) + ", document.querySelector(" + Json.write(within) + ")).click()");
    }

    private void callTheGuest() throws Exception {
        press(browser, "#call_list", "Video");
        guest.shows(".call-ring", "Video call from " + ADMIN);
        guest.click("Answer");
        inCall(browser, 1);
        inCall(guest, 1);
    }

    @Test
    void twoPeopleSeeEachOtherUntilOneHangsUp() throws Exception {
        bothAreReady();
        callTheGuest();
        for (String button : List.of("Mute", "Unmute", "Camera off", "Camera on")) {
            press(browser, ".call-bar", button);
        }
        browser.untilTrue("!!test.button('Mute') && !!test.button('Camera off')");
        press(browser, ".call-bar", "Add people");
        browser.shows(".call-pick", "No one else is online.");
        assertEquals("No one else is online.", browser.text(".call-pick").strip());
        press(browser, ".call-bar", "Hang up");
        browser.untilTrue(NO_CALL);
        inCall(guest, 0);
        guest.untilTrue("document.querySelectorAll('.call-tile').length === 1");
        press(guest, ".call-bar", "Hang up");
        guest.untilTrue(NO_CALL);
    }

    /** The picture goes directly between the browsers, but the server's connection is how they find each other. */
    @Test
    void aCallGoesOnAfterTheConnectionToTheServerWasLost() throws Exception {
        bothAreReady();
        callTheGuest();
        browser.run("window.sockets.at(-1).close()");
        browser.untilTrue("window.sockets.length === 2 && window.sockets.at(-1).readyState === 1");
        inCall(guest, 1);
        inCall(browser, 1);
        guest.untilTrue("document.querySelectorAll('.call-tile').length === 2");
        browser.untilTrue("document.querySelectorAll('.call-tile').length === 2");
        press(browser, ".call-bar", "Hang up");
        guest.untilTrue("document.querySelectorAll('.call-tile').length === 1");
        press(guest, ".call-bar", "Hang up");
    }

    @Test
    void aConnectionThatCannotBeOpenedIsTriedAgain() throws Exception {
        bothAreReady();
        String nobody = address().replace("http", "ws") + "api/nobody";
        browser.run("window.RealSocket = WebSocket; "
                + "window.WebSocket = class { constructor() { window.WebSocket = RealSocket; return new RealSocket(" + Json.write(nobody) + "); } }; sockets.at(-1).close()");
        browser.untilTrue("sockets.length === 3 && sockets[1].readyState === 3 && sockets[2].readyState === 1");
        Browser.until(() -> browser.problems.removeIf(problem -> problem.startsWith(Browser.SOCKET_FAILED) && problem.contains(nobody)),
                "the connection to an address nobody answers did not fail");
        callTheGuest();
        press(browser, ".call-bar", "Hang up");
        press(guest, ".call-bar", "Hang up");
    }

    @Test
    void aCallIsDeclinedOrGivenUp() throws Exception {
        bothAreReady();
        press(guest, "#call_list", "Voice");
        browser.shows(".call-ring", "Voice call from " + BLUE);
        browser.click("Decline");
        guest.shows(".call-note", ADMIN + " declined the call.");
        press(guest, ".call-bar", "Hang up");
        press(guest, "#call_list", "Voice");
        browser.shows(".call-ring", "Voice call from " + BLUE);
        press(guest, ".call-bar", "Hang up");
        browser.untilTrue("!document.querySelector('.call-ring')");
        guest.run("navigator.mediaDevices.getUserMedia = () => Promise.reject(new Error('none here'))");
        press(guest, "#call_list", "Voice");
        guest.shows(".call-note", "The microphone is not available: none here");
        browser.untilTrue("!document.querySelector('.call-ring')");
        guest.untilTrue(NO_CALL);
    }

    @Test
    void aGroupCallTakesInMorePeople() throws Exception {
        bothAreReady();
        browser.click("Group call");
        browser.shows(".call-note", "Tick the people to call first.");
        browser.run("document.querySelector('#call_list input').click()");
        browser.click("Group call");
        guest.shows(".call-ring", "Video call from " + ADMIN);
        guest.click("Answer");
        inCall(browser, 1);
        SocketPagesTest.Page third = new SocketPagesTest.Page(live, RED, "/api/calls/ws");
        browser.shows("#call_list", RED);
        press(browser, ".call-bar", "Add people");
        browser.run("document.querySelector('.call-pick input').click()");
        press(browser, ".call-pick", "Ring");
        Map<String, Object> ring = Json.parseObject(third.next("\"ring\""));
        third.say(Json.write(Json.map("t", "join", "room", ring.get("room"))));
        browser.untilTrue("document.querySelectorAll('.call-tile').length === 3");
        assertEquals("repeat(2, minmax(0px, 1fr))", browser.run("document.querySelector('.call-grid').style.gridTemplateColumns"));
        third.socket.abort();
        browser.untilTrue("document.querySelectorAll('.call-tile').length === 2");
        press(browser, ".call-bar", "Hang up");
        press(guest, ".call-bar", "Hang up");
    }

    @Test
    void aComputerWithoutACameraJoinsWithItsMicrophone() throws Exception {
        bothAreReady();
        guest.run("{ const real = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices); navigator.mediaDevices.getUserMedia = (want) => want.video ? Promise.reject(new Error('no camera')) : real(want); }");
        press(browser, "#call_list", "Video");
        guest.shows(".call-ring", "Video call from " + ADMIN);
        guest.click("Answer");
        guest.shows(".call-note", "No camera, joining with the microphone only.");
        inCall(guest, 1);
        assertEquals(true, guest.run("[...document.querySelectorAll('.call-bar button')].find((b) => b.innerText === 'Camera off').disabled"));
        press(browser, "#call_list", "Voice");
        browser.untilTrue("!!document.querySelector('.call-overlay')");
        press(browser, ".call-bar", "Hang up");
        press(guest, ".call-bar", "Hang up");
    }

    @Test
    void theScreenIsShared() throws Exception {
        bothAreReady();
        callTheGuest();
        browser.run("navigator.mediaDevices.getDisplayMedia = undefined");
        press(browser, ".call-bar", "Share screen");
        browser.shows(".call-note", "This browser cannot share its screen.");
        browser.run("navigator.mediaDevices.getDisplayMedia = () => Promise.reject(new Error('closed the window'))");
        press(browser, ".call-bar", "Share screen");
        browser.run("{ const c = document.createElement('canvas'); c.width = 320; c.height = 200; const g = c.getContext('2d'); window.painting = setInterval(() => g.fillRect(0, 0, 320, 200), 50); navigator.mediaDevices.getDisplayMedia = async () => c.captureStream(20); }");
        press(browser, ".call-bar", "Share screen");
        browser.untilTrue("!!test.button('Stop sharing')");
        guest.untilTrue("document.querySelector('.call-tile:not(.me) video').videoWidth === 320");
        press(browser, ".call-bar", "Stop sharing");
        guest.untilTrue("document.querySelector('.call-tile:not(.me) video').videoWidth !== 320");
        press(browser, ".call-bar", "Hang up");
        press(guest, ".call-bar", "Hang up");
    }

    @Test
    void someoneWhoLeftTheDashboardCannotBeCalledUntilTheyComeBack() throws Exception {
        bothAreReady();
        press(browser, "#call_list", "Voice");
        guest.shows(".call-ring", "Voice call from " + ADMIN);
        guest.open("about:blank");
        browser.untilTrue("!document.querySelector('#call_list').innerText.includes(" + Json.write(BLUE) + ")");
        guest.run("history.back()");
        guest.untilTrue("!!document.querySelector('#call_list')");
        browser.shows("#call_list", BLUE);
        guest.untilTrue("!document.querySelector('.call-ring')");
        // A page that is shown again repeats what it logged before.
        guest.problems.removeIf(problem -> problem.contains("/api/me"));
        press(browser, ".call-bar", "Hang up");
    }

    @Test
    void theRelayIsSetAndCallsAreTurnedOff() throws Exception {
        page(browser, ADMIN);
        browser.shows("#call_list", "No one you can call has the dashboard open right now.");
        String settings = "Call settings";
        browser.fill(settings, "Relay port", TestPorts.free());
        browser.fill(settings, "Relay address", "127.0.0.1");
        live.server.changeConfig(c -> c.calls = Json.map("savedMeanwhile", "stays"));
        browser.clickInPanel(settings, "Save");
        browser.untilTrue("!!document.querySelector('.status-on')");
        assertEquals("127.0.0.1 stays", live.server.config().calls.get("relayAddress") + " " + live.server.config().calls.get("savedMeanwhile"));
        browser.fill(settings, "Relayed ports", "nonsense");
        browser.run("test.panel('Call settings').dataset.before = 'saving'");
        browser.clickInPanel(settings, "Save");
        browser.untilTrue("!test.panel('Call settings').dataset.before");
        browser.fill(settings, "Calls", false);
        browser.clickInPanel(settings, "Save");
        shows("Calls are turned off. Turn them on below.");
        live.server.changeConfig(c -> c.calls = Json.map("turnPort", -1));
        open("chat");
        browser.run("Object.defineProperty(window, 'isSecureContext', { value: false }); null");
        open("calls");
        shows("Open the dashboard over HTTPS to make calls.");
    }

    @Test
    void aSecondOfferThatArrivesEarlyIsNotLost() throws Exception {
        bothAreReady();
        // The page with the lower id gives way to no one, so it is the one that could drop an offer.
        boolean isGuestLower = String.valueOf(guest.run("window.callId")).compareTo(String.valueOf(browser.run("window.callId"))) < 0;
        Browser joins = isGuestLower ? guest : browser;
        Browser calls = isGuestLower ? browser : guest;
        joins.run("""
                {
                  const media = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
                  navigator.mediaDevices.getUserMedia = (want) => want.video ? Promise.reject(new Error("no camera")) : media(want);
                  const real = RTCPeerConnection.prototype.setRemoteDescription;
                  let before = Promise.resolve();
                  RTCPeerConnection.prototype.setRemoteDescription = function (description) {
                    const slow = description.type === "answer" ? 500 : 0;
                    before = before.then(() => new Promise((done) => setTimeout(done, slow))).then(() => real.call(this, description));
                    return before;
                  };
                }
                """);
        press(calls, "#call_list", "Video");
        calls.untilTrue("!!document.querySelector('.call-overlay')");
        joins.shows(".call-ring", "Video call from ");
        joins.click("Answer");
        inCall(joins, 1);
        press(calls, ".call-bar", "Hang up");
        press(joins, ".call-bar", "Hang up");
    }

    private static final String SHARES_ITS_SCREEN = "{ const c = document.createElement('canvas'); c.width = 320; c.height = 200; const g = c.getContext('2d'); "
            + "setInterval(() => g.fillRect(0, 0, 320, 200), 50); navigator.mediaDevices.getDisplayMedia = async () => c.captureStream(20); }";
    private static final String OTHER_PICTURE = "document.querySelector('.call-tile:not(.me) video')";
    private static final String IS_HEARD = OTHER_PICTURE + ".currentTime > 0.2 && " + OTHER_PICTURE + ".srcObject.getTracks().map((t) => t.kind).join() === 'audio'";
    private static final String HEARD_AND_SEEN = OTHER_PICTURE + ".videoWidth === 320 && " + OTHER_PICTURE + ".srcObject.getTracks().map((t) => t.kind).sort().join() === 'audio,video'";
    // Keeps every stream of the camera and the microphone, so a test can see whether they were let go.
    private static final String REMEMBERS_MEDIA = "{ window.streams = []; const real = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices); "
            + "navigator.mediaDevices.getUserMedia = async (want) => { const s = await real(want); streams.push(s); return s; }; }";
    private static final String COUNTS_RINGS = "{ window.rings = 0; new MutationObserver((changes) => changes.forEach((c) => c.addedNodes.forEach((n) => { "
            + "if (n.classList?.contains('call-ring')) rings++; }))).observe(document.body, { childList: true }); }";
    private static final String MEDIA_IS_OFF = "streams.every((s) => s.getTracks().every((t) => t.readyState === 'ended'))";

    private void voiceCallTheGuest() throws Exception {
        press(browser, "#call_list", "Voice");
        guest.shows(".call-ring", "Voice call from " + ADMIN);
        guest.click("Answer");
        for (Browser each : List.of(browser, guest)) {
            each.untilTrue(IS_HEARD);
        }
    }

    @Test
    void aSharedScreenKeepsTheVoiceAndReachesThoseWhoComeLater() throws Exception {
        bothAreReady();
        browser.run(SHARES_ITS_SCREEN);
        voiceCallTheGuest();
        for (int round = 0; round < 2; round++) {
            press(browser, ".call-bar", "Share screen");
            guest.untilTrue(HEARD_AND_SEEN);
            press(browser, ".call-bar", "Stop sharing");
            guest.untilTrue(IS_HEARD);
        }
        press(browser, ".call-bar", "Share screen");
        guest.untilTrue(HEARD_AND_SEEN);
        guest.run("window.sockets.at(-1).close()");
        guest.untilTrue("window.sockets.length === 2 && window.sockets.at(-1).readyState === 1");
        guest.untilTrue(HEARD_AND_SEEN);
        press(browser, ".call-bar", "Hang up");
        press(guest, ".call-bar", "Hang up");
    }

    @Test
    void pressingTwiceMakesOneCallAndLetsGoOfTheCamera() throws Exception {
        bothAreReady();
        browser.run(REMEMBERS_MEDIA);
        guest.run(COUNTS_RINGS);
        browser.run("{ const b = test.button('Video', document.querySelector('#call_list')); b.click(); b.click(); }");
        guest.click("Answer");
        inCall(browser, 1);
        inCall(guest, 1);
        browser.untilTrue("streams.length === 2 && streams.filter((s) => s.active).length === 1");
        assertEquals(1L, ((Number) guest.run("rings")).longValue(), "pressing twice rang more than once");
        press(browser, ".call-bar", "Hang up");
        browser.untilTrue(MEDIA_IS_OFF);
        press(guest, ".call-bar", "Hang up");
    }

    @Test
    void theCameraStaysOffForSomeoneWhoLoggedOutMeanwhile() throws Exception {
        bothAreReady();
        browser.run(REMEMBERS_MEDIA);
        browser.run("{ const ready = navigator.mediaDevices.getUserMedia; navigator.mediaDevices.getUserMedia = async (want) => { await new Promise((go) => { window.allow = go; }); return ready(want); }; }");
        press(browser, "#call_list", "Video");
        browser.untilTrue("!!window.allow");
        browser.clickOn(".signout");
        browser.untilTrue("!!document.querySelector('input[name=username]')");
        browser.run("allow()");
        browser.untilTrue("streams.length === 1 && " + MEDIA_IS_OFF);
        browser.untilTrue(NO_CALL);
    }

    @Test
    void aSecondCallerTakesThePlaceOfTheFirstWhoIsTold() throws Exception {
        bothAreReady();
        SocketPagesTest.Page third = new SocketPagesTest.Page(live, RED, "/api/calls/ws");
        browser.shows("#call_list", RED);
        press(guest, "#call_list", "Voice");
        browser.shows(".call-ring", "Voice call from " + BLUE);
        third.say(Json.write(Json.map("t", "ring", "room", "ab".repeat(12), "to", List.of(ADMIN), "video", false)));
        browser.shows(".call-ring", "Voice call from " + RED);
        guest.shows(".call-note", ADMIN + " declined the call.");
        assertEquals(1L, ((Number) browser.run("document.querySelectorAll('.call-ring').length")).longValue());
        press(guest, ".call-bar", "Hang up");
        browser.click("Decline");
        third.socket.abort();
        browser.untilTrue("!document.querySelector('#call_list').innerText.includes(" + Json.write(RED) + ")");
    }

    @Test
    void aCallNobodyAnswersEnds() throws Exception {
        guest.open("about:blank");
        page(browser, ADMIN);
        page(guest, BLUE);
        guest.run("{ const real = setTimeout; window.setTimeout = (run, ms, ...more) => real(run, ms > 30000 ? 300 : ms, ...more); }");
        browser.shows("#call_list", BLUE);
        press(browser, "#call_list", "Voice");
        browser.shows(".call-note", BLUE + " declined the call.");
        guest.untilTrue("!document.querySelector('.call-ring')");
        press(browser, ".call-bar", "Hang up");
    }

    @Test
    void aBrokenPathBetweenTheBrowsersIsLookedForAgain() throws Exception {
        bothAreReady();
        browser.run("{ window.paths = []; const Real = RTCPeerConnection; window.RTCPeerConnection = class extends Real { constructor(...a) { super(...a); paths.push(this); } "
                + "restartIce() { this.restarted = true; super.restartIce(); } }; }");
        voiceCallTheGuest();
        browser.run("Object.defineProperty(paths[0], 'connectionState', { value: 'failed', configurable: true }); paths[0].dispatchEvent(new Event('connectionstatechange'))");
        browser.untilTrue("paths[0].restarted && !!document.querySelector('.call-tile.weak')");
        browser.run("delete paths[0].connectionState; paths[0].dispatchEvent(new Event('connectionstatechange'))");
        browser.untilTrue("!document.querySelector('.call-tile.weak') && paths[0].signalingState === 'stable'");
        browser.untilTrue(IS_HEARD);
        guest.untilTrue(IS_HEARD);
        press(browser, ".call-bar", "Hang up");
        press(guest, ".call-bar", "Hang up");
    }

    @Test
    void aScreenChosenAfterTheCallEndedIsNotShared() throws Exception {
        bothAreReady();
        browser.run(SHARES_ITS_SCREEN);
        browser.run("{ const real = navigator.mediaDevices.getDisplayMedia; navigator.mediaDevices.getDisplayMedia = async () => { await new Promise((go) => { window.choose = go; }); "
                + "window.shared = await real(); return shared; }; }");
        voiceCallTheGuest();
        press(browser, ".call-bar", "Share screen");
        press(browser, ".call-bar", "Hang up");
        browser.run("choose()");
        browser.untilTrue("!!window.shared && shared.getTracks()[0].readyState === 'ended'");
        browser.untilTrue(NO_CALL);
        press(guest, ".call-bar", "Hang up");
    }

    // Gives a page a message as if the server had sent it.
    private static void hears(Browser on, Object... message) throws Exception {
        on.run("sockets.at(-1).onmessage({ data: " + Json.write(Json.write(Json.map(message))) + " })");
    }

    @Test
    void whatCannotBeUsedDoesNotEndACall() throws Exception {
        bothAreReady();
        browser.run("window.warnings = []; console.warn = (text) => warnings.push(text)");
        voiceCallTheGuest();
        browser.run("sockets.at(-1).onmessage({ data: 'not JSON' })");
        String other = String.valueOf(guest.run("callId"));
        hears(browser, "t", "joined", "peer", other, "user", BLUE);
        hears(browser, "t", "left", "peer", "stranger");
        hears(browser, "t", "something new");
        hears(browser, "t", "signal", "from", other, "user", BLUE, "data", Json.map("candidate", Json.map("candidate", "nonsense", "sdpMid", "9")));
        hears(browser, "t", "signal", "from", other, "user", BLUE, "data", Map.of());
        hears(browser, "t", "error", "error", "The call is full.");
        browser.shows(".call-note", "The call is full.");
        browser.untilTrue("warnings.join('; ') === 'ignored a call message that was not JSON; could not apply a call signal'");
        assertEquals(2L, ((Number) browser.run("document.querySelectorAll('.call-tile').length")).longValue());
        browser.untilTrue(IS_HEARD);
        browser.run("RTCPeerConnection.prototype.setLocalDescription = () => Promise.reject(new Error('out of memory'))");
        browser.run(SHARES_ITS_SCREEN);
        press(browser, ".call-bar", "Share screen");
        browser.untilTrue("warnings.at(-1) === 'could not renegotiate the call'");
        press(browser, ".call-bar", "Hang up");
        press(guest, ".call-bar", "Hang up");
        hears(browser, "t", "signal", "from", other, "user", BLUE, "data", Json.map("candidate", Map.of()));
        hears(browser, "t", "error", "error", "The call has ended or you were not invited.");
        browser.shows(".call-note", "The call has ended");
        browser.untilTrue(NO_CALL);
        hears(browser, "t", "hello", "id", "again");
        hears(browser, "t", "presence");
        browser.shows("#call_list", "No one you can call has the dashboard open right now.");
    }

    @Test
    void withoutHttpsNobodyCallsOrAnswers() throws Exception {
        bothAreReady();
        guest.run("Object.defineProperty(window, 'isSecureContext', { value: false }); null");
        press(guest, "#call_list", "Voice");
        guest.shows(".call-note", "Calls need the HTTPS dashboard");
        guest.run("document.querySelector('.call-note').remove()");
        press(browser, "#call_list", "Voice");
        guest.shows(".call-ring", "Voice call from " + ADMIN);
        guest.click("Answer");
        guest.shows(".call-note", "Calls need the HTTPS dashboard");
        browser.shows(".call-note", BLUE + " declined the call.");
        press(browser, ".call-bar", "Hang up");
    }

    @Test
    void aBrowserWithoutSoundOrLiveConnectionsStillShowsThePage() throws Exception {
        bothAreReady();
        guest.run("window.AudioContext = undefined");
        press(browser, "#call_list", "Voice");
        guest.shows(".call-ring", "Voice call from " + ADMIN);
        guest.click("Decline");
        press(browser, ".call-bar", "Hang up");
        guest.run("window.WebSocket = class { constructor() { throw new Error('blocked'); } }; sockets.at(-1).close()");
        browser.untilTrue("!document.querySelector('#call_list').innerText.includes(" + Json.write(BLUE) + ")");
        guest.run("location.hash = '#/chat'");
        guest.untilTrue("location.hash === '#/chat' && !document.querySelector('#call_list')");
    }

    /** Offers that cross on their way must not end with one of the pictures missing. */
    @Test
    void screensSharedAtTheSameMomentBothArrive() throws Exception {
        bothAreReady();
        List<Browser> both = List.of(browser, guest);
        for (Browser each : both) {
            each.run(SHARES_ITS_SCREEN);
        }
        voiceCallTheGuest();
        for (int round = 0; round < 3; round++) {
            for (Browser each : both) {
                each.run("{ const s = sockets.at(-1); const real = s.onmessage; window.held = []; s.onmessage = (m) => held.push(m); window.letGo = () => { s.onmessage = real; held.forEach((m) => real.call(s, m)); }; }");
            }
            for (Browser each : both) {
                press(each, ".call-bar", "Share screen");
            }
            for (Browser each : both) {
                each.untilTrue("held.some((m) => m.data.includes('offer'))");
            }
            for (Browser each : both) {
                each.run("letGo()");
            }
            for (Browser each : both) {
                each.untilTrue(HEARD_AND_SEEN);
            }
            for (Browser each : both) {
                press(each, ".call-bar", "Stop sharing");
            }
            for (Browser each : both) {
                each.untilTrue(IS_HEARD);
            }
        }
        press(browser, ".call-bar", "Hang up");
        press(guest, ".call-bar", "Hang up");
    }

    @Test
    void sharingTwiceKeepsOneScreenAndLetsGoOfIt() throws Exception {
        bothAreReady();
        browser.run(SHARES_ITS_SCREEN);
        browser.run("{ const real = navigator.mediaDevices.getDisplayMedia; window.screens = []; navigator.mediaDevices.getDisplayMedia = async () => { const s = await real(); screens.push(s); return s; }; }");
        voiceCallTheGuest();
        browser.run("{ const b = test.button('Share screen'); b.click(); b.click(); }");
        guest.untilTrue(HEARD_AND_SEEN);
        browser.untilTrue("screens.length === 2 && screens.filter((s) => s.active).length === 1");
        press(browser, ".call-bar", "Hang up");
        browser.untilTrue("screens.every((s) => !s.active)");
        browser.run("screens.forEach((s) => s.getTracks()[0].dispatchEvent(new Event('ended')))");
        browser.untilTrue(NO_CALL);
        press(guest, ".call-bar", "Hang up");
    }
}
