package org.jtak;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import org.jtak.auth.Accounts;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.PASSWORD;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Signing up, signing in, the account page and the pages that manage accounts, with a mail server that keeps what it gets. */
class DashboardAccountTest extends BrowserTest {
    private static final String NEW_PASSWORD = "Another-pass-2026";
    private static final String CHANGE = "Change password";
    private static final String EMAIL = "Email address";
    private static final String TWO_STEP = "Two-step sign-in";
    private static final String INVITE = "Invite by email";
    private static final int CODE_SECONDS = 30;
    private static final String LOGIN = "#app";

    private AccountsTest.FakeSmtp smtp;

    @Override
    void configure(Config c) throws IOException {
        smtp = new AccountsTest.FakeSmtp();
        c.emailEnabled = true;
        c.emailHost = "127.0.0.1";
        c.emailPort = smtp.port();
        c.emailSecurity = "none";
        c.emailUsername = "mailer";
        c.emailPassword = "mailpass";
        c.emailFrom = "JTAK <jtak@example.com>";
        c.allowRegistration = true;
        c.approveRegistrations = true;
        c.allowedDomains = List.of("example.org");
        c.registrationGroups = List.of("Blue");
    }

    @AfterAll
    void stopMail() throws IOException {
        if (smtp != null) {
            smtp.close();
        }
    }

    private void addUser(String name) throws Exception {
        live.addUser(name, false, "Blue");
        live.server.accounts.claimEmail(name, name + "@example.org");
    }

    private void enter(String name, String password) throws Exception {
        browser.untilTrue("!!document.querySelector('input[name=username]')");
        browser.type("input[name=username]", name);
        browser.type("input[name=password]", password);
        browser.click("Log in");
    }

    private void inside() throws Exception {
        browser.untilTrue("!!document.querySelector('#navmenu')");
    }

    private void account(String name) throws Exception {
        openSignIn();
        enter(name, PASSWORD);
        inside();
        open("account");
    }

    // Leaves the code of the last step out, because a code counts once.
    private static String code(String secret, int step) {
        return Accounts.totp(secret, Instant.now().getEpochSecond() / CODE_SECONDS + step);
    }

    @Test
    void aForgottenPasswordIsReplacedThroughAMail() throws Exception {
        addUser("forgetful");
        openSignIn();
        enter("forgetful", "not the password");
        refused("401", "/login", "");
        assertEquals("", browser.run("document.querySelector('input[name=password]').value"));
        browser.click("Forgot your password?");
        browser.untilTrue("test.button('Send a reset link') !== undefined");
        browser.type("form input", "forgetful");
        browser.click("Send a reset link");
        browser.untilTrue("!!document.querySelector('form .ok')");
        browser.click("Back to log in");
        browser.untilTrue("!!document.querySelector('input[name=password]')");
        String token = AccountsTest.link(smtp.next("forgetful@example.org").body(), "/#/reset/");
        browser.run("location.hash = " + Json.write("#/reset/" + token));
        browser.untilTrue("document.querySelectorAll('input[type=password]').length === 2");
        browser.type("input[type=password]", NEW_PASSWORD);
        browser.type("label:nth-of-type(2) + input", PASSWORD);
        browser.click(CHANGE);
        browser.shows(LOGIN, "The passwords do not match.");
        browser.type("label:nth-of-type(2) + input", NEW_PASSWORD);
        browser.click(CHANGE);
        browser.shows(LOGIN, "Your password was changed. Log in with the new one.");
        enter("forgetful", NEW_PASSWORD);
        inside();
        browser.open(address() + "#/reset/" + token);
        browser.untilTrue("document.querySelectorAll('input[type=password]').length === 2");
        browser.type("input[type=password]", PASSWORD);
        browser.type("label:nth-of-type(2) + input", PASSWORD);
        browser.click(CHANGE);
        refused("400", "/api/password/reset", "");
    }

    private void signUp(String name, String address) throws Exception {
        browser.type("form input[autocomplete=username]", name);
        browser.type("form input[type=email]", address);
        browser.type("form input[type=password]", PASSWORD);
        browser.click("Create account");
    }

    @Test
    void aNewPersonSignsUpAndIsApproved() throws Exception {
        openSignIn();
        browser.click("Create an account");
        browser.untilTrue("test.button('Create account') !== undefined");
        signUp("newcomer", "newcomer@evil.test");
        refused("403", "/api/register", "");
        signUp("newcomer", "newcomer@example.org");
        browser.untilTrue("!!document.querySelector('form .ok')");
        String token = AccountsTest.link(smtp.next("newcomer@example.org").body(), "/#/verify/");
        browser.run("location.hash = " + Json.write("#/verify/" + token));
        browser.shows(LOGIN, "approve");
        enter("newcomer", PASSWORD);
        refused("401", "/login", "");
        browser.run("location.hash = " + Json.write("#/verify/" + token));
        expected("400", "/api/register/verify");
        browser.untilTrue("!!document.querySelector('form .notice')");
        enter(ADMIN, PASSWORD);
        inside();
        open("users");
        browser.untilTrue("test.row('newcomer').innerText.includes('Waiting for approval')");
        browser.clickInRow("newcomer", "Approve");
        browser.untilTrue("test.row('newcomer').innerText.includes('Active')");
        signOut();
        enter("newcomer", PASSWORD);
        inside();
    }

    @Test
    void anInvitedPersonMakesAnAccount() throws Exception {
        signIn(ADMIN);
        open("users");
        browser.fill(INVITE, "Email address", "guest@example.org");
        browser.fill(INVITE, "Groups", "Red, Blue");
        browser.click("Send invitation");
        shows("Invitation sent to guest@example.org.");
        assertEquals("", browser.run("test.field('Email address', test.panel('Invite by email')).value"));
        assertTrue(smtp.next("guest@example.org").body().contains("http"));
        smtp.close();
        try {
            browser.fill(INVITE, "Email address", "late@example.org");
            browser.click("Send invitation");
            browser.untilTrue("!!test.panel('Invite by email').querySelector('.error')");
            Browser.until(() -> browser.problems.removeIf(problem -> problem.contains("/register/admin/invite")), "the failed invitation was not refused");
        } finally {
            AccountsTest.FakeSmtp next = new AccountsTest.FakeSmtp();
            live.server.changeConfig(c -> c.emailPort = next.port());
            smtp = next;
        }
    }

    @Test
    void aPasswordIsChanged() throws Exception {
        addUser("changer");
        account("changer");
        shows("changer");
        browser.fill(CHANGE, "Current password", "wrong");
        browser.fill(CHANGE, "New password", NEW_PASSWORD);
        browser.fill(CHANGE, "New password again", PASSWORD);
        browser.clickInPanel(CHANGE, CHANGE);
        shows("The new passwords do not match.");
        browser.fill(CHANGE, "New password again", NEW_PASSWORD);
        browser.clickInPanel(CHANGE, CHANGE);
        Browser.until(() -> browser.problems.removeIf(problem -> problem.contains("/api/me/password")), "a wrong current password was accepted");
        browser.fill(CHANGE, "Current password", PASSWORD);
        browser.clickInPanel(CHANGE, CHANGE);
        shows("Password changed.");
        signOut();
        enter("changer", NEW_PASSWORD);
        inside();
    }

    @Test
    void anEmailAddressIsSavedAndRemoved() throws Exception {
        addUser("mover");
        account("mover");
        browser.fill(EMAIL, "Email address", "moved@example.org");
        browser.fill(EMAIL, "Current password", "wrong");
        browser.click("Save email address");
        Browser.until(() -> browser.problems.removeIf(problem -> problem.contains("/api/account/email")), "a wrong password was accepted");
        browser.untilTrue("!!test.panel('Email address').querySelector('.error')");
        browser.fill(EMAIL, "Current password", PASSWORD);
        browser.click("Save email address");
        shows("Email address saved.");
        assertEquals("moved@example.org", live.server.accounts.get("mover").email());
        browser.fill(EMAIL, "Email address", "");
        browser.fill(EMAIL, "Current password", PASSWORD);
        browser.click("Save email address");
        shows("Email address removed.");
    }

    @Test
    void twoStepSignInWithAnAppIsTurnedOnUsedAndTurnedOff() throws Exception {
        addUser("careful");
        account("careful");
        browser.click("Use an authenticator app");
        browser.untilTrue("document.querySelector('img.qr')?.naturalWidth > 0");
        String secret = String.valueOf(browser.run("test.panel('Two-step sign-in').querySelector('.mono').innerText"));
        browser.fill(TWO_STEP, "Code", "000000");
        browser.click("Turn on");
        refused("400", "/api/account/2fa/enable", "");
        browser.fill(TWO_STEP, "Code", code(secret, 0));
        browser.click("Turn on");
        shows("Two-step sign-in is on.");
        String recovery = String.valueOf(browser.run("document.querySelector('pre.codes').innerText")).lines().findFirst().orElseThrow();
        browser.click("Done");
        shows("Authenticator app");
        signOut();
        enter("careful", PASSWORD);
        browser.shows(LOGIN, "from your authenticator app");
        browser.type("form input", "000000");
        browser.click("Verify");
        browser.untilTrue("!!document.querySelector('form .error')");
        Browser.until(() -> browser.problems.removeIf(problem -> problem.contains("/api/login/verify")), "a wrong code was accepted");
        browser.type("form input", code(secret, 1));
        browser.click("Verify");
        inside();
        signOut();
        enter("careful", PASSWORD);
        browser.shows(LOGIN, "Lost your device?");
        browser.click("Start over");
        enter("careful", PASSWORD);
        browser.shows(LOGIN, "Lost your device?");
        browser.type("form input", recovery);
        browser.click("Verify");
        inside();
        open("account");
        browser.fill(TWO_STEP, "Current password", "wrong");
        browser.saysYes = false;
        browser.click("Turn off two-step sign-in");
        browser.saysYes = true;
        browser.click("Turn off two-step sign-in");
        browser.untilTrue("!!test.panel('Two-step sign-in').querySelector('.error')");
        Browser.until(() -> browser.problems.removeIf(problem -> problem.contains("/api/account/2fa")), "a wrong password was accepted");
        browser.fill(TWO_STEP, "Current password", PASSWORD);
        browser.click("Turn off two-step sign-in");
        browser.untilTrue("!!test.button('Use an authenticator app')");
        assertEquals("", live.server.accounts.get("careful").twoFactor());
    }

    @Test
    void twoStepSignInByEmailIsTurnedOnAndResetByAnAdministrator() throws Exception {
        addUser("mailed");
        account("mailed");
        browser.click("Use emailed codes");
        shows("We emailed a 6-digit code to mailed@example.org.");
        browser.fill(TWO_STEP, "Code", AccountsTest.link(smtp.next("mailed@example.org").body().replaceAll("(?s).*?\\b(\\d{6})\\b.*", "code=$1"), "code="));
        browser.click("Turn on");
        shows("Two-step sign-in is on.");
        signOut();
        enter("mailed", PASSWORD);
        browser.shows(LOGIN, "Enter the 6-digit code we emailed you.");
        browser.click("Start over");
        enter(ADMIN, PASSWORD);
        inside();
        open("users");
        browser.untilTrue("test.row('mailed').innerText.includes('Email')");
        browser.clickInRow("mailed", "Reset two-step");
        browser.untilTrue("test.button('Reset two-step', test.row('mailed')) === undefined");
        assertFalse(browser.questions.isEmpty());
        assertEquals("", live.server.accounts.get("mailed").twoFactor());
        assertNotNull(live.server.directory.user("mailed"));
    }
}
