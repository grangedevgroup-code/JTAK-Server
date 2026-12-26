package org.jtak;

import java.util.List;
import java.util.logging.Logger;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Pages that keep themselves up to date go on after the server could not be reached for a while, and say so meanwhile. */
class DashboardRefreshTest extends BrowserTest {
    private static final String NOT_UPDATING = "not updating";
    private static final String BUSY = "the server is busy";

    private void page(String name) throws Exception {
        signIn(ADMIN);
        repeatFaster();
        open(name);
    }

    private void notUpdating() throws Exception {
        browser.shows("#main .error", NOT_UPDATING);
        browser.shows("#main .error", BUSY);
    }

    private void updatingAgain() throws Exception {
        theServerAnswers();
        browser.untilTrue("![...document.querySelectorAll('#main .error')].some((e) => test.isShown(e) && e.innerText.includes('" + NOT_UPDATING + "'))");
    }

    private void say(String text) throws Exception {
        live.expect(200, BLUE, "POST", "/api/chat", json("toUid", "", "text", text));
    }

    @Test
    void chatGoesOnAfterAFailedRefresh() throws Exception {
        page("chat");
        say("before the gap");
        browser.shows(".chat-log", "before the gap");
        answers("GET /api/chat", 503, Json.map("error", BUSY));
        asked("GET /api/chat", 2);
        theServerAnswers();
        say("after the gap");
        browser.shows(".chat-log", "after the gap");
    }

    @Test
    void chatSaysThatItIsNotUpdating() throws Exception {
        page("chat");
        answers("GET /api/chat", 503, Json.map("error", BUSY));
        notUpdating();
        updatingAgain();
    }

    @Test
    void theLogGoesOnAfterAFailedRefresh() throws Exception {
        page("logs");
        answers("GET /api/logs", 503, Json.map("error", BUSY));
        asked("GET /api/logs", 2);
        notUpdating();
        updatingAgain();
        Logger.getLogger("org.jtak").info("written after the gap");
        browser.shows("pre.log", "written after the gap");
    }

    /** Signs in and makes the list of device logs, which the log page waits for, arrive long after the first refresh is due. */
    private void theRestOfTheLogPageIsSlow() throws Exception {
        signIn(ADMIN);
        repeatFaster();
        browser.run("""
                {
                  const real = window.fetch;
                  window.logRequests = 0;
                  window.fetch = async (address, options) => {
                    if (String(address).startsWith("/api/logs")) logRequests++;
                    if (String(address).startsWith("/Marti/ErrorLog")) await new Promise((done) => setTimeout(done, 1500));
                    return real(address, options);
                  };
                }
                """);
    }

    @Test
    void theLogIsKeptUpToDateWhenTheRestOfThePageIsSlow() throws Exception {
        theRestOfTheLogPageIsSlow();
        open("logs");
        Logger.getLogger("org.jtak").info("written after the page was drawn");
        browser.shows("pre.log", "written after the page was drawn");
    }

    @Test
    void aPageThatIsLeftBeforeItIsDrawnAsksForNothingMore() throws Exception {
        theRestOfTheLogPageIsSlow();
        browser.run("location.hash = '#/logs'");
        browser.untilTrue("logRequests > 0");
        open("help");
        browser.run("new Promise((done) => setTimeout(done, 2000))");
        assertEquals(1, ((Number) browser.run("logRequests")).intValue());
    }

    /** A slow answer must not be asked for again meanwhile, because both answers would add the same lines. */
    @Test
    void theLogShowsEachLineOnceWhenTheServerIsSlow() throws Exception {
        page("logs");
        browser.run("{ const real = window.fetch; window.fetch = async (address, options) => { if (String(address).startsWith('/api/logs')) await new Promise((done) => setTimeout(done, 700)); return real(address, options); }; }");
        for (int k = 0; k < 5; k++) {
            Logger.getLogger("org.jtak").info("slow line " + k + ".");
            Thread.sleep(200);
        }
        browser.shows("pre.log", "slow line 4.");
        browser.run("new Promise((done) => setTimeout(done, 1500))");
        assertEquals(1, ((Number) browser.run("document.querySelector('pre.log').innerText.split('slow line 2.').length - 1")).intValue());
    }

    @Test
    void theReadingsGoOnAfterAFailedRefresh() throws Exception {
        page("overview");
        answers("GET /api/system", 503, Json.map("error", BUSY));
        asked("GET /api/system", 2);
        notUpdating();
        updatingAgain();
    }

    @Test
    void theMapGoesOnAfterAFailedRefreshAndEndsWithItsPage() throws Exception {
        page("map");
        answers("GET /api/map", 503, Json.map("error", BUSY));
        notUpdating();
        answers("GET /api/map", 200, List.of());
        browser.untilTrue("![...document.querySelectorAll('#main .error')].some((e) => test.isShown(e))");
        browser.run("""
                {
                  window.ended = new Set();
                  for (const [kind, name] of [[AbortController, "abort"], [ResizeObserver, "disconnect"]]) {
                    const real = kind.prototype[name];
                    kind.prototype[name] = function (...values) {
                      ended.add(name);
                      return real.apply(this, values);
                    };
                  }
                }
                """);
        open("help");
        browser.untilTrue("ended.has('abort') && ended.has('disconnect')");
        browser.run("new Promise((done) => setTimeout(done, 1000))");
        answers("GET /api/map", 200, List.of());
        browser.run("new Promise((done) => setTimeout(done, 1000))");
        assertEquals(0, ((Number) browser.run("madeUp.get('GET /api/map').asked")).intValue());
    }

    /** A problem with something else on the map stays until it is read, whatever the refresh says. */
    @Test
    void aMapProblemStaysWhenTheMapIsRefreshed() throws Exception {
        page("map");
        answers("GET /api/tracks", 503, Json.map("error", BUSY));
        browser.click("Tracks, last hour");
        browser.shows("#main .error", "The tracks did not load. " + BUSY);
        browser.run("new Promise((done) => setTimeout(done, 1000))");
        browser.shows("#main .error", "The tracks did not load. " + BUSY);
        theServerAnswers();
        browser.click("Tracks, last hour");
        browser.untilTrue("![...document.querySelectorAll('#main .error')].some((e) => test.isShown(e))");
    }
}
