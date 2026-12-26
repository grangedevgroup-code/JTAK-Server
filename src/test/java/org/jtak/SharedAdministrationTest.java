package org.jtak;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jtak.core.ServerPlugins;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Two administrators at work, where a form that was opened earlier must not undo what the other one saved since. */
class SharedAdministrationTest extends BrowserTest {
    private static final String GENERAL = "General";
    private static final String DIRECTORY = "Directory (LDAP or Active Directory)";
    private static final String ACCOUNT = "Add or update an account";
    private static final String FEDERATION = "Settings";
    private static final String MESSAGING = "Messaging";

    private void page(String name) throws Exception {
        signIn(ADMIN);
        open(name);
    }

    @Test
    void theSameFormKeepsTheSettingsTheOtherOneChanged() throws Exception {
        page("settings");
        live.server.changeConfig(c -> {
            c.name = "Renamed meanwhile";
            c.historyDays = 21;
        });
        browser.fill(GENERAL, "Keep files (days)", 43);
        saved("Save settings");
        shows("Settings saved.");
        Config now = live.server.config();
        assertEquals("Renamed meanwhile 21 43", now.name + " " + now.historyDays + " " + now.fileDays);
    }

    @Test
    void theWholeFileKeepsTheSettingsTheOtherOneChanged() throws Exception {
        live.server.changeConfig(c -> c.calls = Json.map("relayAddress", "192.0.2.4", "relayPorts", "50000-50010"));
        page("settings");
        live.server.changeConfig(c -> c.queueLength = 777);
        browser.run("{ const box = document.querySelector('#main textarea'); const c = JSON.parse(box.value);"
                + " c.limits.maxClients = 99; delete c.calls.relayPorts; test.enter(box, JSON.stringify(c)); }");
        saved("Save all settings");
        shows("Settings saved.");
        Config now = live.server.config();
        assertEquals("777 99", now.queueLength + " " + now.maxClients);
        assertEquals("{\"relayAddress\":\"192.0.2.4\"}", Json.write(now.calls), "a setting that was taken out of the file is still there");
    }

    @Test
    void aSettingCanGoBackToWhatThePageShowedFirst() throws Exception {
        page("security");
        browser.fill(DIRECTORY, "Group prefix", "first-");
        browser.click("Save security settings");
        shows("Security settings saved.");
        assertEquals("first-", live.server.config().ldapGroupPrefix);
        browser.fill(DIRECTORY, "Group prefix", "");
        browser.click("Save security settings");
        Browser.until(() -> live.server.config().ldapGroupPrefix.isEmpty(), "the first value of the page was not saved again");
    }

    @Test
    void aTypedPasswordIsSentWithEverySave() throws Exception {
        String provider = "Identity provider (OpenID Connect)";
        page("security");
        browser.fill(provider, "Issuer", "https://first.example.org");
        browser.fill(provider, "Client secret", "kept-in-the-box");
        browser.click("Save identity provider");
        shows("Identity provider settings saved.");
        browser.fill(provider, "Issuer", "https://second.example.org");
        browser.click("Save identity provider");
        Browser.until(() -> "https://second.example.org".equals(live.server.config().oauth.get("issuer")), "the second address was not saved, the page says " + browser.run("document.querySelector('#main').innerText"));
        assertEquals("kept-in-the-box", live.server.config().oauth.get("clientSecret"));
        live.server.changeConfig(c -> c.oauth = new LinkedHashMap<>());
    }

    @Test
    void anAccountDoesNotGetBackTheRightsTheOtherOneTookAway() throws Exception {
        live.server.directory.putUser("former", LiveServer.PASSWORD, true, List.of("Blue"), List.of("Blue"));
        page("users");
        browser.clickInRow("former", "Edit");
        live.server.directory.putUser("former", "", false, List.of("Blue"), List.of("Blue"));
        browser.fill(ACCOUNT, "Groups (out)", "Blue, Red");
        browser.click("Save account");
        browser.untilTrue("test.row('former').innerText.includes('Red')");
        assertFalse(live.server.directory.user("former").admin(), "the account is an administrator again");
        assertEquals(List.of("Blue", "Red"), live.server.directory.user("former").outGroups());
    }

    @Test
    void federationKeepsTheSettingsTheOtherOneChanged() throws Exception {
        page("federation");
        live.expect(200, ADMIN, "PUT", "/Marti/api/federationconfig", "{\"groups\":[\"Partners\"],\"federationTokenAuthentication\":[{\"port\":9123}]}");
        browser.fill(FEDERATION, "Most hops", 7);
        browser.clickInPanel(FEDERATION, "Save");
        live.until(ADMIN, "/Marti/api/federationconfig", "\"maxHops\":7");
        live.get(ADMIN, "/Marti/api/federationconfig", "\"groups\":[\"Partners\"]", "\"port\":9123");
    }

    @Test
    void aDeviceProfileKeepsTheSettingsTheOtherOneChanged() throws Exception {
        live.expect(200, ADMIN, "POST", "/Marti/api/device/profile/Shared", "");
        page("profiles/Shared");
        live.expect(200, ADMIN, "PUT", "/Marti/api/device/profile/Shared", "{\"applyOnEnrollment\":true}");
        browser.fill("", "Send on connect", true);
        browser.click("Save");
        shows("Profile saved.");
        live.get(ADMIN, "/Marti/api/device/profile/Shared", "\"applyOnConnect\":true", "\"applyOnEnrollment\":true");
    }

    @Test
    void messagingKeepsTheSettingsTheOtherOneChanged() throws Exception {
        live.server.changeConfig(c -> c.sendLatestSa = true);
        page("feeds");
        live.server.changeConfig(c -> {
            c.sendLatestSa = false;
            c.storeForwardChat = true;
        });
        browser.fill(MESSAGING, "Keep message history", !live.server.config().saveHistory);
        boolean savedHistory = live.server.config().saveHistory;
        browser.clickInPanel(MESSAGING, "Save");
        shows("Messaging settings saved.");
        Config now = live.server.config();
        assertEquals(!savedHistory + " false true", now.saveHistory + " " + now.sendLatestSa + " " + now.storeForwardChat);
    }

    @Test
    void bannersKeepWhatTheOtherOneChanged() throws Exception {
        page("vbm");
        live.expect(200, ADMIN, "POST", "/vbm/api/config", "{\"classifications\":[\"LOW\"]}");
        browser.click("Turn on VBM mode");
        browser.click("Save");
        shows("Saved.");
        live.get(ADMIN, "/vbm/api/config", "\"vbmEnabled\":true", "[\"LOW\"]");
        browser.click("Turn on VBM mode");
        browser.click("Save");
        live.until(ADMIN, "/vbm/api/config", "\"vbmEnabled\":false");
    }

    @Test
    void aPluginKeepsTheSettingsTheOtherOneChanged() throws Exception {
        Path manifest = Files.createDirectories(live.server.plugins.pluginDir("meter")).resolve("plugin.json");
        Files.writeString(manifest, "{\"version\":\"1\",\"settings\":[{\"key\":\"city\",\"label\":\"City\"},{\"key\":\"rate\",\"label\":\"Rate\",\"type\":\"number\"}]}");
        Path definitions = live.server.dataDir.resolve("plugins.json");
        ServerPlugins.writeDefs(definitions, List.of(new ServerPlugins.Def("meter", "not-started", List.of(), "", Map.of(), false, List.of("Blue"), false)));
        live.server.plugins.reload();
        String settings = "/api/server-plugins/meter/settings";
        live.expect(200, ADMIN, "PUT", settings, "{\"city\":\"Olympia\",\"rate\":\"5\"}");
        page("plugins");
        live.expect(200, ADMIN, "PUT", settings, "{\"city\":\"Tacoma\"}");
        browser.fill("meter 1", "Rate", 9);
        browser.clickInPanel("meter 1", "Save settings");
        shows("Settings saved. The plugin restarts with them.");
        live.get(ADMIN, "/api/server-plugins", "\"city\":\"Tacoma\"", "\"rate\":\"9\"");
        ServerPlugins.writeDefs(definitions, List.of());
        live.server.plugins.reload();
    }

    @Test
    void aMapLayerStaysOffWhenTheOtherOneTurnedItOff() throws Exception {
        live.expect(200, ADMIN, "POST", "/Marti/api/maplayers", "{\"uid\":\"hills\",\"name\":\"Hills\",\"url\":\"https://tile.example.com/{z}/{x}/{y}.png\"}");
        page("maplayers");
        live.expect(200, ADMIN, "PUT", "/Marti/api/maplayers", "{\"uid\":\"hills\",\"name\":\"High hills\",\"url\":\"https://tile.example.com/{z}/{x}/{y}.png\",\"enabled\":false}");
        browser.run("test.row('Hills').querySelector('input[type=radio]').click()");
        live.until(ADMIN, "/Marti/api/maplayers/all", "\"defaultLayer\":true");
        live.get(ADMIN, "/Marti/api/maplayers/all", "\"enabled\":false", "High hills");
    }
}
