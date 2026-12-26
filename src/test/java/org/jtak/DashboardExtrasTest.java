package org.jtak;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.jtak.core.ServerPlugins;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Connection codes, plugins, video feeds, map layers and image notes in the dashboard. */
class DashboardExtrasTest extends BrowserTest {
    private static final long PLUGIN_START_MILLIS = 60_000;
    private static final String FEED = "Add a video feed";
    private static final String LAYER = "Add a map layer";
    private static final String APK = "Add a plugin";

    @TempDir
    Path dir;

    private void page(String name) throws Exception {
        signIn(ADMIN);
        open(name);
    }

    private void picture() throws Exception {
        browser.untilTrue("document.querySelector('img.qr')?.naturalWidth > 0");
    }

    @Test
    void codesAndLinksForDevicesAreMade() throws Exception {
        page("connect");
        browser.fill("Connection packages", "For user", BLUE);
        browser.click("ATAK or TAKX code");
        picture();
        shows("The code signs the device in as blair");
        shows("token=(hidden)");
        shows("ATAK enrolls by code only with a server");
        browser.click("iTAK code");
        shows("iTAK then asks for the user name and password.");
        browser.click("Dashboard link");
        shows("Opens this dashboard on a phone or tablet.");
        picture();
        browser.fill("Download link", "Link works for", "240");
        browser.click("Link to package with certificate");
        browser.untilTrue("!!test.row('Link')");
        picture();
        String link = String.valueOf(browser.run("test.row('Link').cells[1].innerText"));
        browser.click("Link to enrollment package");
        browser.untilTrue("test.row('Link').cells[1].innerText !== " + Json.write(link));
        browser.fill("Connection packages", "Server address", "not an address!");
        browser.click("iTAK code");
        browser.untilTrue("!!test.panel('Scan to connect').querySelector('.error')");
        expected("400", "/api/connect/qr");
        browser.click("Link to enrollment package");
        browser.untilTrue("!!test.panel('Download link').querySelector('.error')");
        expected("400", "/api/package/link");
    }

    @Test
    void connectionPackagesAreDownloaded() throws Exception {
        browser.call("Browser.setDownloadBehavior", "behavior", "allow", "downloadPath", browser.downloads.toString());
        page("connect");
        for (String button : List.of("Package with certificate", "Enrollment package", "Unencrypted TCP package")) {
            long before = packages();
            browser.click(button);
            Browser.until(() -> packages() == before + 1, "the button " + button + " downloaded nothing");
        }
    }

    private long packages() throws IOException {
        try (var files = Files.list(browser.downloads)) {
            return files.filter(f -> f.toString().endsWith(".zip")).count();
        }
    }

    private ServerPlugins.Def plugin(String name, String manifest, String program) throws IOException {
        Path folder = Files.createDirectories(live.server.plugins.pluginDir(name));
        Files.writeString(folder.resolve("Program.java"), program);
        Files.writeString(folder.resolve("plugin.json"), manifest);
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return new ServerPlugins.Def(name, java, List.of("Program.java"), "", Map.of(), false, List.of("Blue"), true);
    }

    @Test
    void serverPluginsAreSetUpStoppedAndStarted() throws Exception {
        page("plugins");
        shows("No server plugins");
        String waits = "public class Program { public static void main(String[] a) throws Exception { System.out.println(\"hello \" + System.getenv(\"JTAK_PLUGIN_SETTINGS\")); Thread.sleep(Long.MAX_VALUE); } }";
        String ends = "public class Program { public static void main(String[] a) { System.exit(4); } }";
        String manifest = "{\"version\":\"1.2\",\"description\":\"Says hello\",\"http\":true,\"settings\":[{\"key\":\"rate\",\"label\":\"Rate\",\"type\":\"number\"},{\"key\":\"loud\",\"label\":\"Loud\",\"type\":\"bool\"},"
                + "{\"key\":\"mode\",\"label\":\"Mode\",\"type\":\"select\",\"options\":[\"slow\",\"fast\"]},{\"key\":\"pin\",\"label\":\"Pin\",\"type\":\"secret\"},{\"key\":\"city\",\"label\":\"City\",\"required\":true}]}";
        ServerPlugins.writeDefs(live.server.dataDir.resolve("plugins.json"), List.of(plugin("greeter", manifest, waits), plugin("quitter", "{}", ends)));
        live.server.plugins.reload();
        ServerTest.waitFor(() -> live.server.plugins.logs("greeter").toString(), "hello", PLUGIN_START_MILLIS);
        String greeter = "greeter 1.2";
        open("performance");
        open("plugins");
        shows("Says hello");
        browser.clickInPanel(greeter, "Show output");
        browser.untilTrue("test.panel('greeter 1.2').querySelector('.logbox').textContent.includes('hello')");
        browser.fill(greeter, "Rate", 7);
        browser.fill(greeter, "Loud", true);
        browser.fill(greeter, "Mode", "fast");
        browser.fill(greeter, "Pin", "1234");
        browser.clickInPanel(greeter, "Save settings");
        Browser.until(() -> browser.problems.removeIf(problem -> problem.contains("/api/server-plugins/greeter/settings")), "settings without a city were accepted");
        browser.untilTrue("!!document.querySelector('#main .error')");
        browser.fill(greeter, "City", "Olympia");
        browser.clickInPanel(greeter, "Save settings");
        shows("Settings saved. The plugin restarts with them.");
        browser.clickInPanel(greeter, "Restart");
        shows("greeter restarted.");
        browser.clickInPanel(greeter, "Turn off");
        shows("greeter turned off.");
        browser.untilTrue("test.panel('greeter 1.2').querySelector('.muted').innerText === 'Off'");
        browser.clickInPanel(greeter, "Turn on");
        shows("greeter turned on.");
        browser.untilTrue("!!test.panel('quitter')");
        ServerPlugins.writeDefs(live.server.dataDir.resolve("plugins.json"), List.of());
        live.server.plugins.reload();
        browser.clickInPanel("quitter", "Show output");
        Browser.until(() -> browser.problems.removeIf(problem -> problem.contains("/api/server-plugins/quitter/logs")), "a deleted plugin still had output");
    }

    @Test
    void atakPluginsAreAddedAndRemoved() throws Exception {
        page("atakplugins");
        shows("No ATAK plugins yet.");
        Path apk = dir.resolve("tool.apk");
        try (InputStream in = DashboardExtrasTest.class.getResourceAsStream("/test-plugin.apk")) {
            Files.copy(in, apk);
        }
        browser.choose("input[type=file]", apk);
        browser.fill(APK, "ATAK version", "5.4.0");
        browser.fill(APK, "Send on enrollment", true);
        browser.fill(APK, "Send on connect", true);
        browser.clickInPanel(APK, "Upload");
        shows("Plugin added.");
        shows("enrollment, connection");
        browser.choose("input[type=file]", Files.writeString(dir.resolve("broken.apk"), "not a program"));
        browser.clickInPanel(APK, "Upload");
        refused("400", "/api/plugins", "");
        assertFalse(String.valueOf(browser.run("document.querySelector('#main .error').innerText")).startsWith("{"), "the reason was shown as raw data");
        browser.click("Remove");
        shows("No ATAK plugins yet.");
    }

    @Test
    void videoFeedsAreAddedSentAndDeleted() throws Exception {
        page("videofeeds");
        browser.fill(FEED, "Address", "nonsense");
        browser.clickInPanel(FEED, "Add");
        refused("400", "/api/video", "");
        browser.fill(FEED, "Address", "rtsp://camera.example:554/yard");
        browser.fill(FEED, "Name", "Yard");
        browser.fill(FEED, "Latitude", "47.1");
        browser.fill(FEED, "Longitude", "-122.9");
        browser.clickInPanel(FEED, "Add");
        browser.clickInRow("Yard", "Send to devices");
        shows("Yard was sent to every device in its groups.");
        browser.clickInRow("Yard", "Delete");
        shows("No video feeds.");
    }

    @Test
    void mapLayersAreAddedChangedAndDeleted() throws Exception {
        page("maplayers");
        browser.fill(LAYER, "Name", "Hills");
        browser.fill(LAYER, "Address", "https://tile.example.com/{z}/{x}/{y}.png");
        browser.fill(LAYER, "Lowest zoom", 9);
        browser.fill(LAYER, "Highest zoom", 3);
        browser.clickInPanel(LAYER, "Add");
        browser.untilTrue("!!document.querySelector('#main .error') || !!test.row('Hills')");
        browser.problems.clear();
        if (!Boolean.TRUE.equals(browser.run("!!test.row('Hills')"))) {
            browser.fill(LAYER, "Highest zoom", 12);
            browser.clickInPanel(LAYER, "Add");
        }
        browser.untilTrue("!!test.row('Hills')");
        browser.act("test.row('Hills').querySelector('input[type=radio]')", "e.click();");
        live.until(ADMIN, "/Marti/api/maplayers/all", "\"defaultLayer\":true");
        browser.untilTrue("test.row('Hills').querySelector('input[type=radio]').checked");
        browser.act("test.row('Hills').querySelector('input[type=checkbox]')", "e.click();");
        live.until(ADMIN, "/Marti/api/maplayers/all", "\"enabled\":false");
        browser.untilTrue("test.row('Hills').querySelector('input[type=checkbox]').checked === false");
        browser.clickInRow("Hills", "Delete");
        shows("No map layers.");
    }

    private void drag(int fromX, int fromY, int toX, int toY) throws Exception {
        browser.call("Input.dispatchMouseEvent", "type", "mousePressed", "x", fromX, "y", fromY, "button", "left", "clickCount", 1);
        browser.call("Input.dispatchMouseEvent", "type", "mouseMoved", "x", toX, "y", toY, "button", "left", "buttons", 1);
        browser.call("Input.dispatchMouseEvent", "type", "mouseReleased", "x", toX, "y", toY, "button", "left", "clickCount", 1);
    }

    private int at(String edge, double share) throws Exception {
        return ((Number) browser.run("(() => { const c = document.querySelector('canvas.annotate'); c.scrollIntoView(); const r = c.getBoundingClientRect(); return Math.round(" + (edge.equals("x") ? "r.left + r.width" : "r.top + r.height") + " * " + share + "); })()")).intValue();
    }

    @Test
    void aPictureIsDrawnOnAndSavedAsACopy() throws Exception {
        page("annotate");
        shows("Upload an image on the data packages page to annotate it.");
        browser.click("Save a copy");
        shows("Choose an image first.");
        byte[] picture = Base64.getDecoder().decode(String.valueOf(browser.run("(() => { const c = document.createElement('canvas'); c.width = 400; c.height = 300; return c.toDataURL('image/png').split(',')[1]; })()")));
        open("files");
        browser.choose("#main input[type=file]", Files.write(dir.resolve("yard.png"), picture));
        browser.click("Upload");
        shows("yard.png");
        open("annotate");
        String hash = org.jtak.util.Digests.sha256Hex(picture);
        browser.run("test.enter(document.querySelector('#main select'), " + Json.write(hash) + ")");
        browser.untilTrue("document.querySelector('canvas.annotate').width === 400");
        String painted = "[...document.querySelector('canvas.annotate').getContext('2d').getImageData(0, 0, 400, 300).data].filter((v, i) => i % 4 === 3 && v > 0).length > 0";
        assertEquals(false, browser.run(painted));
        drag(at("x", 0.3), at("y", 0.3), at("x", 0.6), at("y", 0.6));
        browser.untilTrue(painted);
        browser.click("Undo");
        assertEquals(false, browser.run(painted));
        drag(at("x", 0.3), at("y", 0.3), at("x", 0.6), at("y", 0.6));
        browser.untilTrue(painted);
        browser.click("Clear");
        assertEquals(false, browser.run(painted));
        drag(at("x", 0.3), at("y", 0.3), at("x", 0.6), at("y", 0.6));
        browser.click("Save a copy");
        shows("Saved as yard-annotated.png in data packages.");
        live.get(ADMIN, "/api/files", "yard-annotated.png");
    }
}
