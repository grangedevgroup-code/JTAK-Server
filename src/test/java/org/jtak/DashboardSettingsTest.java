package org.jtak;

import java.io.IOException;
import java.util.List;
import org.jtak.auth.DirectoryServer;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The settings and security pages, where what one form saves must stay when another one is saved. */
class DashboardSettingsTest extends BrowserTest {
    private static final String GENERAL = "General";
    private static final String MAIL = "Email and sign-up";
    private static final String DIRECTORY = "Directory (LDAP or Active Directory)";
    private static final String DIRECTORY_TEST = "Test the directory";
    private static final String PROVIDER = "Identity provider (OpenID Connect)";
    private static final String CERTIFICATE = "Let's Encrypt";

    private void page(String name) throws Exception {
        signIn(ADMIN);
        open(name);
    }

    private void raw(String change) throws Exception {
        browser.run("{ const box = document.querySelector('#main textarea'); const c = JSON.parse(box.value); " + change + "; test.enter(box, JSON.stringify(c)); }");
    }

    @Test
    void generalSettingsAndTheWholeFileStayInStep() throws Exception {
        page("settings");
        browser.fill(GENERAL, "Server name", "Harbor");
        browser.fill(GENERAL, "Default groups", "Blue, Red");
        browser.fill(GENERAL, "Keep history (days)", 12);
        browser.fill(GENERAL, "Keep files (days)", 34);
        browser.fill(GENERAL, "Send latest positions", false);
        assertTrue(live.server.config().mapSources, "devices get maps unless that is turned off");
        browser.fill(GENERAL, "Maps for devices", false);
        saved("Save settings");
        shows("Settings saved.");
        assertFalse(live.server.config().mapSources);
        assertEquals("Harbor", live.server.config().name);
        assertEquals(List.of("Blue", "Red"), live.server.config().defaultGroups);
        assertEquals("12 34 false", live.server.config().historyDays + " " + live.server.config().fileDays + " " + live.server.config().sendLatestSa);
        raw("c.retention.historyDays = 56");
        saved("Save all settings");
        browser.untilTrue("test.field('Keep history (days)', test.panel('General')).value === '56'");
        assertEquals("Harbor 56", live.server.config().name + " " + live.server.config().historyDays, "saving the whole file undid what the form above it had saved");
        saved("Save settings");
        shows("Settings saved.");
        assertEquals(56, live.server.config().historyDays, "saving the form undid what the whole file had saved");
        browser.run("test.enter(document.querySelector('#main textarea'), '{ broken')");
        browser.click("Save all settings");
        shows("The settings are not valid JSON: ");
        browser.fill(GENERAL, "Public address", "not an address!");
        browser.click("Save settings");
        refused("400", "/api/config", "cannot be used");
    }

    @Test
    void mailSettingsAreSavedAndTried() throws Exception {
        try (AccountsTest.FakeSmtp smtp = new AccountsTest.FakeSmtp()) {
            page("settings");
            browser.fill(MAIL, "Send a test to", "ops@example.org");
            browser.click("Send test message");
            browser.untilTrue("!!test.panel('Email and sign-up').querySelector('.error')");
            Browser.until(() -> browser.problems.removeIf(problem -> problem.contains("/api/settings/email/test")), "a message was sent without a mail server");
            browser.fill(MAIL, "Send email", true);
            browser.fill(MAIL, "Mail server", "127.0.0.1");
            browser.fill(MAIL, "Port", smtp.port());
            browser.fill(MAIL, "Encryption", "none");
            browser.fill(MAIL, "User name", "mailer");
            browser.fill(MAIL, "Password", "mailpass");
            browser.fill(MAIL, "From address", "JTAK <jtak@example.com>");
            browser.fill(MAIL, "Allowed domains", "example.org, example.net");
            saved("Save email settings");
            shows("Settings saved.");
            browser.fill(MAIL, "Blocked domains", "evil.test");
            saved("Save email settings");
            browser.untilTrue("test.field('Blocked domains', test.panel('Email and sign-up')).value === 'evil.test'");
            assertEquals("mailpass", live.server.config().emailPassword, "a password left empty was not kept");
            assertEquals(List.of("example.org", "example.net"), live.server.config().allowedDomains);
            browser.fill(MAIL, "Send a test to", "ops@example.org");
            browser.click("Send test message");
            shows("Test message sent to ops@example.org.");
            assertFalse(smtp.next("ops@example.org").body().isBlank());
        }
    }

    @Test
    void peopleOfADirectoryAreLookedUp() throws Exception {
        try (DirectoryServer directory = new DirectoryServer()) {
            directory.add("dora", "tak-Blue");
            page("security");
            browser.fill(DIRECTORY, "Server addresses", "ldap://127.0.0.1:" + directory.port());
            browser.fill(DIRECTORY, "Bind DN", DirectoryServer.SERVICE);
            browser.fill(DIRECTORY, "Bind password", DirectoryServer.PASSWORD);
            browser.fill(DIRECTORY, "User search base", "dc=example,dc=org");
            browser.fill(DIRECTORY, "Group prefix", "tak-");
            browser.fill(DIRECTORY, "Anonymous group", "");
            browser.click("Save security settings");
            shows("Security settings saved.");
            assertEquals("__ANON__", live.server.config().anonymousGroup);
            browser.fill(DIRECTORY_TEST, "User name", "dora");
            browser.clickInPanel(DIRECTORY_TEST, "Test");
            shows("Groups: ");
            browser.fill(DIRECTORY_TEST, "User name", "nobody-here");
            browser.clickInPanel(DIRECTORY_TEST, "Test");
            browser.untilTrue("!!test.panel('Test the directory').querySelector('.error')");
            browser.click("Save security settings");
            shows("Security settings saved.");
            assertEquals(DirectoryServer.PASSWORD, live.server.config().ldapBindPassword, "a password left empty was not kept");
        }
        live.server.changeConfig(c -> c.ldapUrls = List.of());
    }

    @Test
    void whatSomeoneElseSavedMeanwhileStays() throws Exception {
        page("security");
        live.server.changeConfig(c -> c.name = "Renamed before");
        browser.fill(DIRECTORY, "Group prefix", "first-");
        browser.click("Save security settings");
        shows("Security settings saved.");
        assertEquals("Renamed before first-", live.server.config().name + " " + live.server.config().ldapGroupPrefix);
        live.server.changeConfig(c -> {
            c.name = "Renamed between";
            c.ldapGroupPrefix = "second-";
            c.oauth = Json.map("savedMeanwhile", "stays");
        });
        browser.fill(PROVIDER, "Name", "Example ID");
        browser.click("Save identity provider");
        shows("Identity provider settings saved.");
        assertEquals("Renamed between second-", live.server.config().name + " " + live.server.config().ldapGroupPrefix);
        assertEquals("Example ID stays", live.server.config().oauth.get("name") + " " + live.server.config().oauth.get("savedMeanwhile"));
        live.server.changeConfig(c -> {
            c.ldapGroupPrefix = "";
            c.oauth = new java.util.LinkedHashMap<>();
        });
    }

    @Test
    void anIdentityProviderShowsItsButtonOnTheSignInPage() throws Exception {
        page("security");
        browser.fill(PROVIDER, "Sign-in", true);
        browser.fill(PROVIDER, "Name", "Example ID");
        browser.fill(PROVIDER, "Issuer", "http://127.0.0.1:" + TestPorts.free());
        browser.fill(PROVIDER, "Client id", "jtak");
        browser.fill(PROVIDER, "Client secret", "first-secret");
        browser.click("Save identity provider");
        shows("Identity provider settings saved.");
        browser.fill(PROVIDER, "Client secret", "");
        browser.fill(PROVIDER, "Group prefix", "tak-");
        browser.click("Save identity provider");
        Browser.until(() -> "tak-".equals(live.server.config().oauth.get("groupPrefix")), "the group prefix was not saved");
        assertEquals("first-secret", live.server.config().oauth.get("clientSecret"), "a secret left empty was not kept");
        browser.call("Network.clearBrowserCookies");
        openSignIn();
        browser.shows("#app", "Log in with Example ID");
        live.server.changeConfig(c -> c.oauth = new java.util.LinkedHashMap<>());
    }

    @Test
    void aFreeCertificateIsAskedForWithTheSavedSettings() throws Exception {
        int nobody = TestPorts.free();
        live.server.changeConfig(c -> c.acme = Json.map("directory", "http://127.0.0.1:" + nobody + "/directory"));
        page("security");
        browser.click("Request now");
        browser.untilTrue("!!test.panel(\"Let's Encrypt\").querySelector('.error')");
        Browser.until(() -> browser.problems.removeIf(problem -> problem.contains("/api/letsencrypt")), "a certificate was requested without settings");
        browser.fill(CERTIFICATE, "Let's Encrypt", true);
        browser.fill(CERTIFICATE, "Email", "ops@example.org");
        browser.fill(CERTIFICATE, "Names", "tak.example.org, map.example.org");
        browser.fill(CERTIFICATE, "Challenge port", TestPorts.free());
        live.server.changeConfig(c -> c.acme = Json.map("directory", "http://127.0.0.1:" + nobody + "/directory", "savedMeanwhile", "stays"));
        browser.clickInPanel(CERTIFICATE, "Save");
        shows("Let's Encrypt settings saved.");
        assertEquals("http://127.0.0.1:" + nobody + "/directory", live.server.config().acme.get("directory"), "a setting this form does not show was lost");
        assertEquals(List.of("tak.example.org", "map.example.org"), live.server.config().acme.get("domains"));
        assertEquals("stays", live.server.config().acme.get("savedMeanwhile"));
        browser.click("Request now");
        browser.untilTrue("test.panel(\"Let's Encrypt\").querySelector('.ok, .error')?.innerText.length > 0");
        browser.problems.removeIf(problem -> problem.contains("/api/letsencrypt"));
        Browser.until(() -> !Json.str(live.server.letsEncrypt.status(), "error", "").isEmpty() && !Json.bool(live.server.letsEncrypt.status(), "running", true), "the request did not end");
        open("settings");
        open("security");
        browser.untilTrue("test.row('Last error').cells[1].innerText !== 'None'");
        live.server.changeConfig(c -> c.acme = Json.map());
        assertTrue(live.server.config().acme.isEmpty());
    }
}
