package org.jtak;

import java.util.List;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.PASSWORD;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The pages of the dashboard and what an administrator changes on them. */
class DashboardTest extends BrowserTest {
    private static final int FEWEST_PAGES = 35;

    private void visitAll() throws Exception {
        for (String page : pages()) {
            open(page);
            assertFalse(browser.text("#main").contains("[object "), page + " shows a value that is not text");
        }
    }

    @Test
    void everyPageOpensForAnAdministrator() throws Exception {
        signIn(ADMIN);
        assertTrue(pages().size() > FEWEST_PAGES, "only " + pages());
        visitAll();
    }

    @Test
    void everyPageOpensForAUser() throws Exception {
        signIn(BLUE);
        assertFalse(pages().contains("users"), "a user is offered pages for administrators");
        visitAll();
    }

    private String groupsOf(String name) {
        return live.server.directory.user(name).inGroups() + " " + live.server.directory.user(name).outGroups();
    }

    @Test
    void accountsAreMadeChangedAndDeleted() throws Exception {
        signIn(ADMIN);
        open("users");
        browser.fill("", "User name", "casey");
        browser.fill("Add or update an account", "Password", "short");
        browser.click("Save account");
        refused("400", "/api/users", "at least 8 characters");
        browser.fill("Add or update an account", "Password", PASSWORD);
        browser.fill("", "Groups (in)", "Blue, Red");
        browser.fill("", "Groups (out)", "Red");
        browser.click("Save account");
        browser.untilTrue("!!test.row('casey')");
        assertEquals("[Blue, Red] [Red]", groupsOf("casey"));
        browser.clickInRow("casey", "Edit");
        shows("Editing casey");
        browser.fill("", "Administrator", true);
        browser.click("Save account");
        browser.untilTrue("test.row('casey').innerText.includes('Administrator')");
        assertEquals("[Blue, Red] [Red]", groupsOf("casey"), "changing the role changed the groups");
        assertNotNull(live.server.directory.authenticate("casey", PASSWORD), "changing the role changed the password");
        browser.clickInRow("casey", "Disable");
        browser.untilTrue("!!test.button('Enable', test.row('casey'))");
        assertNull(live.server.directory.authenticate("casey", PASSWORD));
        browser.clickInRow("casey", "Enable");
        browser.untilTrue("!!test.button('Disable', test.row('casey'))");
        browser.saysYes = false;
        browser.clickInRow("casey", "Delete");
        Browser.until(() -> browser.questions.contains("Delete the account casey?"), "nothing was asked");
        assertNotNull(live.server.directory.user("casey"), "the account was deleted against the answer");
        browser.saysYes = true;
        browser.clickInRow("casey", "Delete");
        browser.untilTrue("!test.row('casey')");
        assertNull(live.server.directory.user("casey"));
    }

    @Test
    void aRefusedChangeSaysWhy() throws Exception {
        signIn(ADMIN);
        open("users");
        browser.clickInRow(ADMIN, "Disable");
        refused("400", "/api/users/chief/disabled", "you cannot disable your own account");
    }

    private void size(int width) throws Exception {
        browser.call("Emulation.setDeviceMetricsOverride", "width", width, "height", 800, "deviceScaleFactor", 1, "mobile", false);
    }

    @Test
    void theMenuOpensAndClosesTheWayItsScreenNeeds() throws Exception {
        String menu = "document.querySelector('#navmenu')";
        String docked = "document.body.classList.contains('menu-docked')";
        size(1400);
        try {
            signIn(ADMIN);
            browser.run("localStorage.clear()");
            browser.reload();
            browser.untilTrue("!!" + menu);
            assertEquals(true, browser.run(menu + ".hidden"));
            browser.click("Menu");
            browser.untilTrue("!" + menu + ".hidden && " + docked);
            browser.click("Show tools as a list");
            browser.untilTrue(menu + ".classList.contains('view-list') && localStorage.getItem('jtak-menu-view') === 'list'");
            browser.reload();
            browser.untilTrue("!!" + menu + " && !" + menu + ".hidden && " + menu + ".classList.contains('view-list')");
            browser.click("Show tools as a grid");
            browser.untilTrue(menu + ".classList.contains('view-grid')");
            browser.clickOn("#navmenu a[data-page=help]");
            assertEquals(false, browser.run(menu + ".hidden"), "a menu beside the page stays open");
            size(700);
            browser.untilTrue("!" + docked + " && !" + menu + ".hidden");
            size(1400);
            browser.untilTrue(docked);
            browser.click("Close tools");
            browser.untilTrue(menu + ".hidden && !" + docked);
            size(700);
            browser.click("Menu");
            browser.clickOn("#navmenu a[data-page=groups]");
            browser.untilTrue(menu + ".hidden");
            browser.click("Menu");
            browser.call("Input.dispatchKeyEvent", "type", "rawKeyDown", "key", "Escape", "code", "Escape", "windowsVirtualKeyCode", 27);
            browser.untilTrue(menu + ".hidden");
            browser.click("Menu");
            browser.clickOn("#main");
            browser.untilTrue(menu + ".hidden");
        } finally {
            browser.call("Emulation.clearDeviceMetricsOverride");
        }
    }

    @Test
    void aRestartedServerLoadsThePageAgain() throws Exception {
        openSignIn();
        repeatFaster();
        answers("GET /api/status", 200, Json.map("version", "1", "nodeId", "n", "started", "before"));
        browser.type("input[name=username]", ADMIN);
        browser.type("input[name=password]", LiveServer.PASSWORD);
        browser.click("Log in");
        browser.untilTrue("!!document.querySelector('#navmenu')");
        answers("GET /api/status", 503, Json.map("error", "restarting"));
        asked("GET /api/status", 2);
        browser.run("window.isOldPage = true");
        answers("GET /api/status", 200, Json.map("version", "2", "nodeId", "n", "started", "after"));
        browser.untilTrue("!window.isOldPage && !!document.querySelector('#navmenu')");
    }

    @Test
    void someoneWhoIsStillSignedInIsToldSo() throws Exception {
        signIn(ADMIN);
        answers("POST /logout", 503, Json.map("error", "the server is restarting"));
        browser.run("test.button('Sign out') || document.querySelector('.navtoggle').click()");
        browser.click("Sign out");
        browser.shows("#main", "You are still signed in, because signing out failed. the server is restarting");
        theServerAnswers();
        signOut();
        browser.open("about:blank");
        openSignIn();
    }

    /** The button has no place for a message, and the sign-in page already says what happened. */
    @Test
    void anEndedSessionIsNotAlsoShownAsAnError() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "ENDED-1", "Echo")) {
            device.send(ServerTest.sa("ENDED-1", "Echo"));
            signIn(ADMIN);
            open("clients");
            // The page's own timer must not find out first.
            answers("GET /api/status", 200, Json.parse(live.get(ADMIN, "/api/status")));
            browser.call("Network.clearBrowserCookies");
            browser.clickInRow("Echo", "Disconnect");
            browser.shows("#app", "Your session has ended. Log in again.");
            expected("401", "/api/clients/");
            assertEquals(false, browser.run("!!document.querySelector('#announcement')"));
        }
    }

    @Test
    void aFailureWithoutAPlaceIsShownAtTheTop() throws Exception {
        signIn(ADMIN);
        browser.run("Promise.reject(new Error('the first reason')); null");
        browser.shows("#announcement", "the first reason");
        browser.run("Promise.reject('only words'); null");
        browser.shows("#announcement", "only words");
        assertFalse(browser.text("#main").contains("the first reason"));
        browser.problems.removeIf(problem -> problem.contains("the first reason") || problem.contains("only words"));
    }

    /** Holds the page's next reading of the server's status, which is then answered as from a session that has ended. */
    private void holdTheStatus() throws Exception {
        browser.run("""
                {
                  const real = window.fetch;
                  window.held = [];
                  window.isHolding = true;
                  window.fetch = (address, options) => {
                    if (address !== "/api/status" || !isHolding) return real(address, options);
                    return new Promise((answer) => held.push(() => answer(new Response("sign in first", { status: 401 }))));
                  };
                }
                """);
        browser.untilTrue("held.length > 0");
    }

    @Test
    void aSecondRefusalLeavesTheSignInPageAlone() throws Exception {
        openSignIn();
        repeatFaster();
        signIn(ADMIN);
        open("clients");
        holdTheStatus();
        browser.call("Network.clearBrowserCookies");
        browser.click("Refresh");
        browser.shows("#app", "Your session has ended. Log in again.");
        expected("401", "/api/clients");
        browser.type("input[name=username]", "half ty");
        browser.run("held.forEach((answer) => answer()); new Promise((done) => setTimeout(done, 100))");
        assertEquals("half ty", browser.run("document.querySelector('input[name=username]').value"));
        browser.shows("#app", "Your session has ended. Log in again.");
    }

    /** Nobody was signed in, so no session can have ended, not even for the moment before the page is drawn. */
    @Test
    void aFirstVisitorIsNotToldThatTheirSessionEnded() throws Exception {
        browser.call("Page.addScriptToEvaluateOnNewDocument", "source", """
                window.shown = [];
                new MutationObserver((changes) => changes.forEach((change) => change.addedNodes.forEach((node) => shown.push(node.textContent ?? ""))))
                  .observe(document, { childList: true, subtree: true });
                """);
        openSignIn();
        assertEquals(true, browser.run("shown.some((text) => text.includes('Password'))"), "the watcher saw nothing");
        assertEquals(false, browser.run("shown.some((text) => text.includes('session has ended'))"));
    }

    @Test
    void aLateRefusalDoesNotSignOutTheNextPerson() throws Exception {
        openSignIn();
        repeatFaster();
        signIn(ADMIN);
        open("help");
        holdTheStatus();
        signOut();
        browser.run("isHolding = false");
        browser.type("input[name=username]", BLUE);
        browser.type("input[name=password]", PASSWORD);
        browser.click("Log in");
        browser.untilTrue("!!document.querySelector('#main h1')");
        browser.run("held.forEach((answer) => answer()); new Promise((done) => setTimeout(done, 100))");
        assertEquals(true, browser.run("!!document.querySelector('#main h1')"), "the next person was signed out");
    }

    /** The page knows who is signed in a moment before it has drawn its menu. */
    @Test
    void anAddressChangedWhileTheDashboardStartsIsOpened() throws Exception {
        openSignIn();
        browser.type("input[name=username]", ADMIN);
        browser.type("input[name=password]", PASSWORD);
        browser.run("""
                {
                  const real = window.fetch;
                  window.held = [];
                  window.fetch = (address, options) =>
                    address === "/api/status" ? new Promise((answer) => held.push(() => answer(real(address, options)))) : real(address, options);
                }
                """);
        browser.click("Log in");
        browser.untilTrue("held.length > 0");
        browser.run("new Promise((changed) => { window.addEventListener('hashchange', () => setTimeout(changed), { once: true }); location.hash = '#/chat'; })");
        browser.run("held.forEach((answer) => answer()); null");
        browser.untilTrue("document.querySelector('#navmenu a.active')?.dataset.page === 'chat' && document.querySelector('#main h1')?.innerText === 'Chat'");
    }
}
