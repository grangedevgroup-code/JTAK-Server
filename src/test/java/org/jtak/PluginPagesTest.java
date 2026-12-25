package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jtak.core.ServerPlugins;
import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Plugin management, official plugins inside plugin hosts, message interceptors and the APK repository. */
class PluginPagesTest {
    private static final String ADMIN = LiveServer.ADMIN;
    private static final String BLUE = LiveServer.BLUE;
    private static final String NOBODY = LiveServer.NOBODY;
    private static final int START_MILLIS = 60_000;
    private static final long WAIT_MILLIS = 10_000;
    private static final long PROBE_MILLIS = 500;

    private static ServerPlugins.Def host(LiveServer live, String name, String manifest) throws Exception {
        Path dir = live.server.dataDir.resolve("plugins").resolve(name);
        Files.createDirectories(dir);
        try (InputStream in = PluginPagesTest.class.getResourceAsStream("/org/jtak/plugin/Host.java")) {
            Files.write(dir.resolve("Host.java"), in.readAllBytes());
        }
        Files.writeString(dir.resolve("plugin.json"), manifest);
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return new ServerPlugins.Def(name, java, List.of("Host.java", name), "", Map.of(), false, List.of("Blue"), true);
    }

    @Test
    void pluginsAreManagedAndReached() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            List<ServerPlugins.Def> defs = new ArrayList<>(List.of(
                    host(live, "alpha", "{\"http\":true,\"takPluginHost\":true,\"public\":true}"),
                    host(live, "beta", "{\"http\":true,\"takPluginHost\":true}"),
                    host(live, "plain", "{}"),
                    host(live, "locked", "{\"http\":true,\"adminOnly\":true}")));
            defs.add(new ServerPlugins.Def("broken", "/no/such/program", List.of(), "", Map.of(), false, List.of(), true));
            Path broken = live.server.dataDir.resolve("plugins").resolve("broken");
            Files.createDirectories(broken);
            Files.writeString(broken.resolve("plugin.json"), "{\"http\":true}");
            ServerPlugins.writeDefs(live.server.dataDir.resolve("plugins.json"), defs);
            live.server.plugins.reload();
            for (String name : new String[] {"alpha", "beta", "locked"}) {
                String seen = ServerTest.waitFor(() -> live.server.plugins.logs(name).toString(), name + " ready", START_MILLIS);
                assertTrue(seen.contains(name + " ready"), seen);
            }

            live.expect(200, BLUE, "PUT", "/Marti/api/plugins/org.example.beta/submit", "report",
                    "beta got PUT /official/org.example.beta/submit report");
            live.expect(200, BLUE, "PUT", "/Marti/api/plugins/alpha%20official/submit/result", "done",
                    "alpha got PUT /official/org.example.alpha/submit/result done");
            live.expect(200, BLUE, "GET", "/Marti/api/plugins/alpha/submit?x=1", null, "alpha got GET /submit?x=1");
            live.expect(404, BLUE, "GET", "/Marti/api/plugins/nobody/submit", null, "no such plugin");
            live.get(BLUE, "/Marti/api/plugins/info/all", "alpha official", "beta official", "\"name\":\"plain\"");
            live.expect(200, ADMIN, "POST", "/Marti/api/plugins/info/enabled?status=true&name=beta%20official", "", "true");
            live.expect(404, ADMIN, "POST", "/Marti/api/plugins/info/enabled?status=true&name=nobody", "", "false");
            live.expect(200, ADMIN, "POST", "/Marti/api/plugins/info/enabled?status=true", "", "true");
            live.expect(200, ADMIN, "POST", "/Marti/api/plugins/info/enabled?status=true&name=PLAIN", "", "true");
            live.expect(200, ADMIN, "POST", "/Marti/api/plugins/info/archive", "", "false");

            live.expect(404, ADMIN, "GET", "/api/server-plugins/nobody/logs", null, "no server plugin");
            live.expect(404, ADMIN, "POST", "/api/server-plugins/nobody/restart", "", "no server plugin");
            live.expect(404, ADMIN, "POST", "/api/server-plugins/alpha/dance", "", "unknown action");
            live.expect(404, ADMIN, "PUT", "/api/server-plugins/nobody/settings", "{}", "no server plugin");
            live.expect(404, BLUE, "GET", "/plugins/plain/", null, "no web interface");
            live.expect(503, BLUE, "GET", "/plugins/broken/", null, "not running");
            live.expect(400, BLUE, "GET", "/plugins/alpha/%252e%252e/x", null, "as a folder");
            live.expect(200, NOBODY, "GET", "/plugins/alpha/public/logo", null, "alpha got GET /public/logo");
            live.expect(401, NOBODY, "GET", "/plugins/alpha/private", null);
            live.expect(403, BLUE, "GET", "/plugins/locked/", null);
            live.expect(200, ADMIN, "GET", "/plugins/locked/", null, "locked got");
            live.expect(200, BLUE, "POST", "/plugins/alpha/form", "a=1", "alpha got POST /form a=1");
            live.expect(200, BLUE, "DELETE", "/plugins/alpha/item", null, "alpha got DELETE /item");
            live.expect(502, BLUE, "GET", "/plugins/alpha/drop", null, "did not answer");
            assertEquals("/plugins/alpha/", live.send(BLUE, "GET", "/plugins/alpha", null).headers().firstValue("location").orElse(""));

            live.expect(200, ADMIN, "POST", "/api/server-plugins/alpha/restart", "", "true");
            String again = ServerTest.waitFor(() -> new String(live.send(BLUE, "GET", "/plugins/alpha/back", null).body(), StandardCharsets.UTF_8),
                    "alpha got GET /back", START_MILLIS);
            assertTrue(again.contains("alpha got GET /back"), again);
        }
    }

    private static WebSocket intercept(LiveServer live, String query, ServerTest.WsClient answers) throws Exception {
        return HttpClient.newHttpClient().newWebSocketBuilder().header("Authorization", ServerTest.basic(ADMIN, LiveServer.PASSWORD))
                .buildAsync(URI.create("ws://127.0.0.1:" + live.config.httpPort + "/api/plugins/intercept?" + query), answers)
                .get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
    }

    /** Sends events until the interceptor is asked about one, since it is attached just after its connection opens. */
    private static void waitUntilAsked(ServerTest.TakClient sender, ServerTest.WsClient asked, String type) throws Exception {
        String seen = ServerTest.waitFor(() -> {
            sender.send(LiveServer.event("PROBE", type, 1, 1));
            return String.valueOf(asked.got.poll(PROBE_MILLIS, TimeUnit.MILLISECONDS));
        }, "PROBE", WAIT_MILLIS);
        assertTrue(seen.contains("PROBE"), "the interceptor was never asked");
    }

    /** The question about an event, past any probe that was still waiting. */
    private static Map<String, Object> question(ServerTest.WsClient asked, String uid) throws Exception {
        Object next = asked.got.poll(WAIT_MILLIS, TimeUnit.MILLISECONDS);
        while (next != null && next.toString().contains("PROBE")) {
            next = asked.got.poll(WAIT_MILLIS, TimeUnit.MILLISECONDS);
        }
        assertTrue(String.valueOf(next).contains(uid), "the interceptor was asked about " + next + " and not " + uid);
        return Json.parseObject(next.toString());
    }

    @Test
    void aBrokenInterceptorDoesNotStopMessages() throws Exception {
        try (LiveServer live = new LiveServer(c -> { });
             ServerTest.TakClient blair = live.device(BLUE, "P-BLAIR", "BLAIR");
             ServerTest.TakClient chief = live.device(ADMIN, "P-CHIEF", "CHIEF")) {
            ServerTest.WsClient asked = new ServerTest.WsClient();
            WebSocket ws = intercept(live, "types=b-m-p*,,a-n&timeoutMs=1000", asked);
            ws.sendBinary(ByteBuffer.wrap(new byte[] {1}), true).get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            ws.sendText("not json", true).get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            ws.sendText("{\"id\":999}", true).get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            waitUntilAsked(blair, asked, "a-n-A");
            blair.send(LiveServer.event("UNASKED", "a-h-G", 1, 1));
            assertEquals("UNASKED", chief.next("a-h-G", WAIT_MILLIS).uid);
            blair.send(LiveServer.event("SLOW", "a-n-G", 1, 1));
            assertEquals("SLOW", chief.next("a-n-G", WAIT_MILLIS).uid, "an interceptor that never answers held a message back");
            question(asked, "SLOW");
            blair.send(LiveServer.event("SPOILED", "b-m-p-s-m", 1, 1));
            Map<String, Object> question = question(asked, "SPOILED");
            assertEquals(List.of("Blue"), question.get("groups"));
            ws.sendText(LiveServer.json("id", question.get("id"), "action", "replace", "xml", "<event"), true).get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            CotEvent kept = chief.next("b-m-p-s-m", WAIT_MILLIS);
            assertEquals("SPOILED", kept.uid, "an unreadable replacement lost the message");
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            blair.send(LiveServer.event("AFTER", "a-n-G", 1, 1));
            assertEquals("AFTER", chief.next("a-n-G", WAIT_MILLIS).uid);
        }
    }

    @Test
    void theRepositoryServesApks() throws Exception {
        byte[] real;
        try (InputStream in = PluginPagesTest.class.getResourceAsStream("/test-plugin.apk")) {
            real = in.readAllBytes();
        }
        byte[] unnamed = "no package inside".getBytes(StandardCharsets.UTF_8);
        try (LiveServer live = new LiveServer(c -> { })) {
            live.expect(404, BLUE, "GET", "/api/packages/repositories.inf", null);
            assertEquals(400, live.send(ADMIN, "POST", "/api/plugins", unnamed).statusCode());
            assertEquals(400, live.send(ADMIN, "POST", "/api/plugins?atakVersion=a%2Fb", real).statusCode());
            int limit = live.server.config().maxUploadMB;
            live.server.config().maxUploadMB = 0;
            assertEquals(413, live.send(ADMIN, "POST", "/api/plugins", real).statusCode());
            live.server.config().maxUploadMB = limit;
            for (String query : new String[] {"?atakVersion=5.5.0&connection=true&enrollment=true", "?atakVersion=5.6.0&file=second"}) {
                assertEquals(200, live.send(ADMIN, "POST", "/api/plugins" + query, real).statusCode(), query);
            }
            live.get(BLUE, "/api/packages/repositories.inf", "5.5.0\n5.6.0\n");
            Map<String, String> index = live.unzip(BLUE, "/api/packages/product.infz");
            assertTrue(index.keySet().stream().anyMatch(n -> n.startsWith("icons/")), "no icon in " + index.keySet());
            assertTrue(index.get("product.inf").contains("second.apk"), index.get("product.inf"));
            assertFalse(live.unzip(BLUE, "/api/packages/5.5.0/product.infz").get("product.inf").contains("second.apk"));
            live.get(BLUE, "/api/packages/5.6.0/product.inf", "second.apk");
            live.expect(404, BLUE, "GET", "/api/packages/5.5.0/second.apk", null, "no package with that name");
            assertEquals(real.length, live.send(BLUE, "GET", "/api/packages/5.6.0/second.apk", null).body().length);

            String connection = "/Marti/api/device/profile/connection?clientUid=P-1&syncSecago=";
            assertTrue(live.unzip(BLUE, connection + "3600").keySet().stream().anyMatch(n -> n.contains("apks/")), "the profile has no APK");
            Thread.sleep(1100);
            assertEquals(204, live.send(BLUE, "GET", connection + "1", null).statusCode(), "an old APK came again");

            List<Map<String, Object>> all = Json.objects(Json.map("all", Json.parse(live.get(ADMIN, "/api/plugins"))), "all");
            String id = Json.str(all.getFirst(), "id", "");
            String atak = Json.str(all.getFirst(), "atakVersion", "");
            String name = Json.str(all.getFirst(), "package", "");
            assertEquals(200, live.send(ADMIN, "POST", "/api/plugins?package=" + name + "&atakVersion=" + atak, unnamed).statusCode());
            assertEquals(2, Json.objects(Json.map("all", Json.parse(live.get(ADMIN, "/api/plugins"))), "all").size(), "the older copy stayed");
            live.expect(404, ADMIN, "DELETE", "/api/plugins/none", null, "no such plugin");
            live.expect(200, ADMIN, "DELETE", "/api/plugins/" + id, null, "ok");
            try (var files = Files.list(live.server.dataDir.resolve("atak-plugins"))) {
                assertEquals(2, files.count(), "the replaced and deleted files were kept");
            }
        }
    }
}
