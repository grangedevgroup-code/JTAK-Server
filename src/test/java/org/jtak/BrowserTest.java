package org.jtak;

import com.sun.net.httpserver.HttpServer;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;

import static org.jtak.LiveServer.PASSWORD;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A server with a browser on its dashboard, where every script error and failed request that a test does not expect fails the test. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class BrowserTest {
    private static final String MAIN = "#main";
    private static final String DRAWN = "!!document.querySelector('#main h1') && document.querySelector('#main > .empty')?.innerText !== 'Loading...'";
    private static final String SOCKET_FAILED = "WebSocket connection to";
    private static final int TILE_PIXELS = 256;
    private static final int FASTER = 20;
    private HttpServer tiles;
    LiveServer live;
    Browser browser;

    /** Settings that a group of tests needs. */
    void configure(Config config) throws IOException {
        // The usual settings of a test server are enough for most pages.
    }

    /** The version the server says it is. */
    String version() {
        return "test";
    }

    @BeforeAll
    void startBrowser() throws Exception {
        browser = new Browser();
        tiles = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ByteArrayOutputStream tile = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(TILE_PIXELS, TILE_PIXELS, BufferedImage.TYPE_INT_RGB), "png", tile);
        tiles.createContext("/", x -> {
            x.getResponseHeaders().add("Content-Type", "image/png");
            UpdatesTest.reply(x, tile.toByteArray());
        });
        tiles.start();
        live = new LiveServer(version(), c -> {
            c.basemap = "custom";
            c.tileUrl = tileAddress();
            configure(c);
        });
    }

    @AfterAll
    void stopBrowser() throws Exception {
        if (live != null) {
            live.close();
        }
        if (browser != null) {
            browser.close();
        }
        if (tiles != null) {
            tiles.stop(0);
        }
    }

    @BeforeEach
    void forgetProblems() throws Exception {
        browser.open("about:blank");
        browser.call("Network.clearBrowserCookies");
        browser.problems.clear();
        browser.questions.clear();
        browser.saysYes = true;
    }

    @AfterEach
    void noPageHadAProblem() {
        assertEquals(List.of(), List.copyOf(browser.problems));
    }

    String tileAddress() {
        return "http://127.0.0.1:" + tiles.getAddress().getPort() + "/{z}/{x}/{y}.png";
    }

    String address() {
        return "http://127.0.0.1:" + live.config.httpPort + "/";
    }

    /** Opens the sign-in page, where the first question of the dashboard is refused as it should be. */
    void openSignIn() throws Exception {
        browser.open(address());
        browser.untilTrue("!!document.querySelector('input[name=username]')");
        expected("401", "/api/me");
    }

    void signIn(String user) throws Exception {
        openSignIn();
        browser.type("input[name=username]", user);
        browser.type("input[name=password]", PASSWORD);
        browser.click("Log in");
        browser.untilTrue("!!document.querySelector('#navmenu') && " + DRAWN);
    }

    /** Forgets one kind of failed request that this test causes on purpose, and fails when it did not happen. */
    void expected(String status, String address) throws Exception {
        Browser.until(() -> browser.problems.removeIf(problem -> problem.contains("status of " + status) && problem.contains(address)), "no request to " + address + " failed with " + status + ", only " + browser.problems);
    }

    /** Waits until the page says why a request was refused, and forgets the failure it caused in the browser. */
    void refused(String status, String address, String reason) throws Exception {
        browser.shows(".error", reason);
        expected(status, address);
        browser.problems.removeIf(problem -> problem.startsWith("script error") && problem.contains(reason));
    }

    /** Answers a request such as "GET /api/me" in place of the server until the page is loaded again, whatever its query is. */
    void answers(String request, int status, Object answer) throws Exception {
        browser.run("""
                if (!window.madeUp) {
                  window.madeUp = new Map();
                  const real = window.fetch;
                  window.fetch = async (address, options) => {
                    const answer = madeUp.get((options?.method || "GET") + " " + String(address).split("?")[0]);
                    if (!answer) return real(address, options);
                    answer.asked++;
                    const isText = typeof answer.body === "string";
                    const textType = String(answer.body).startsWith("<html>") ? "text/html" : "text/plain";
                    return new Response(isText ? answer.body : JSON.stringify(answer.body), { status: answer.status, headers: { "Content-Type": isText ? textType : "application/json" } });
                  };
                }
                """);
        browser.run("madeUp.set(" + Json.write(request) + ", " + Json.write(Json.map("status", status, "body", answer, "asked", 0)) + "); null");
    }

    /** Waits until the page has asked for something that is answered in place of the server. */
    void asked(String request, int times) throws Exception {
        browser.untilTrue("madeUp.get(" + Json.write(request) + ").asked >= " + times);
    }

    /** Lets the server answer everything itself again. */
    void theServerAnswers() throws Exception {
        browser.run("madeUp.clear()");
    }

    /** Makes everything a page repeats come round more often, so a test need not wait for it. */
    void repeatFaster() throws Exception {
        browser.run("{ const real = window.setInterval; window.setInterval = (run, millis) => real(run, millis / " + FASTER + "); }");
    }

    /** Opens a page and waits until it is there. */
    void open(String page) throws Exception {
        String id = page.split("/")[0];
        browser.run("location.hash = " + Json.write("#/" + page));
        browser.untilTrue("document.querySelector('#navmenu a.active')?.dataset.page === " + Json.write(id) + " && " + DRAWN);
    }

    /** Presses a button that saves and draws the page again, and waits for the new page. */
    void saved(String button) throws Exception {
        browser.run("document.querySelector('#main h1').dataset.old = 'yes'");
        browser.click(button);
        browser.untilTrue("!!document.querySelector('#main h1:not([data-old])') && document.querySelector('#main > .empty')?.innerText !== 'Loading...'");
    }

    void signOut() throws Exception {
        browser.run("test.button('Sign out') || document.querySelector('.navtoggle').click()");
        browser.click("Sign out");
        browser.shows("#app", "You have signed out.");
        browser.untilQuiet();
        // Requests that were under way while signing out are refused.
        browser.problems.removeIf(problem -> problem.contains("/api/") && (problem.contains("status of 401") || problem.startsWith(SOCKET_FAILED)));
    }

    void shows(String part) throws Exception {
        browser.shows(MAIN, part);
    }

    void gone(String part) throws Exception {
        browser.untilTrue("!document.querySelector('#main').innerText.includes(" + Json.write(part) + ")");
    }

    List<String> pages() throws IOException {
        List<String> ids = new ArrayList<>();
        for (Object id : (List<?>) browser.run("[...document.querySelectorAll('#navmenu a[data-page]')].map((a) => a.dataset.page)")) {
            ids.add(String.valueOf(id));
        }
        return ids;
    }
}
