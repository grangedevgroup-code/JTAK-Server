package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jtak.core.ServerPlugins;
import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Plugin management, official plugins inside plugin hosts, message interceptors and the APK repository. */
class PluginPagesTest {
    private static final String ADMIN = LiveServer.ADMIN;
    private static final String BLUE = LiveServer.BLUE;
    private static final String NOBODY = LiveServer.NOBODY;
    private static final int START_MILLIS = 60_000;
    private static final long WAIT_MILLIS = 10_000;
    private static final long PROBE_MILLIS = 500;

    static ServerPlugins.Def host(LiveServer live, String name, String manifest) throws Exception {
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
            Files.writeString(broken.resolve("plugin.json"), "{\"http\":true,\"takPluginHost\":true}");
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

    /** What a plugin is told about its caller comes from the server, never from the caller. */
    @Test
    void aPluginLearnsWhoCallsAndCannotBeFooled() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            ServerPlugins.writeDefs(live.server.dataDir.resolve("plugins.json"), List.of(host(live, "alpha", "{\"http\":true,\"public\":true}")));
            live.server.plugins.reload();
            ServerTest.waitFor(() -> live.server.plugins.logs("alpha").toString(), "alpha ready", START_MILLIS);
            live.addUser("zofia", false, "Zesp\u00f3\u0142", "Blue,Chiefs", "100%");
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + "/plugins/alpha/headers?x=1"))
                    .header("Authorization", ServerTest.basic("zofia", LiveServer.PASSWORD)).header("Cookie", "own=1").header("X-CSRF-Token", "own").header("X-Own", "kept");
            for (String claimed : List.of("X-JTAK-User", "X-JTAK-Admin", "X-JTAK-Groups", "X-GolangTAKServer-User", "X-Forwarded-For", "X-Forwarded-Host", "X-Real-IP", "Forwarded")) {
                request.header(claimed, "claimed");
            }
            HttpResponse<String> answer = HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
            String seen = answer.body().toLowerCase(java.util.Locale.ROOT);
            assertEquals(200, answer.statusCode(), seen);
            assertTrue(seen.contains("x-jtak-user=[zofia]") && seen.contains("x-golangtakserver-user=[zofia]") && seen.contains("x-jtak-admin=[false]"), seen);
            String groups = seen.replaceAll(".*x-jtak-groups=\\[([^]]*)].*", "$1");
            assertEquals(Set.of("100%25", "blue%2cchiefs", "zesp%c3%b3%c5%82"), Set.of(groups.split(",")));
            assertTrue(seen.contains("x-forwarded-for=[127.0.0.1]") && seen.contains("x-forwarded-proto=[http]") && seen.contains("x-own=[kept]"), seen);
            assertTrue(!seen.contains("claimed") && !seen.contains("own=1") && !seen.contains("basic ") && !seen.contains("csrf"), seen);
            assertEquals("DENY", answer.headers().firstValue("x-frame-options").orElse(""));
            assertTrue(answer.headers().firstValue("set-cookie").isEmpty(), "a plugin set a cookie for the dashboard");
            try (Socket s = new Socket("127.0.0.1", live.config.httpPort)) {
                s.getOutputStream().write(("GET /plugins/alpha/headers HTTP/1.1\r\nHost: x\r\nConnection: close\r\nX(Odd): dropped\r\nX-Own: kept\r\nAuthorization: "
                        + ServerTest.basic("zofia", LiveServer.PASSWORD) + "\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                String odd = new String(s.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).toLowerCase(java.util.Locale.ROOT);
                assertTrue(odd.contains("x-own=[kept]") && !odd.contains("dropped"), odd);
            }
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

    @Test
    void aPluginHostThatDoesNotAnswerIsPassedOver() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            ServerPlugins.Def mute = host(live, "mute", "{\"http\":true,\"takPluginHost\":true}");
            Files.writeString(live.server.dataDir.resolve("plugins/mute/Host.java"), """
                    public class Host {
                        public static void main(String[] args) throws Exception {
                            System.out.println("mute ready");
                            Thread.sleep(600_000);
                        }
                    }
                    """);
            ServerPlugins.Def running = host(live, "off", "{\"http\":true,\"takPluginHost\":true}");
            ServerPlugins.Def off = new ServerPlugins.Def("off", running.command(), running.args(), "", Map.of(), false, List.of("Blue"), false);
            ServerPlugins.writeDefs(live.server.dataDir.resolve("plugins.json"), List.of(mute, off));
            live.server.plugins.reload();
            assertTrue(ServerTest.waitFor(() -> live.server.plugins.logs("mute").toString(), "mute ready", START_MILLIS).contains("mute ready"));
            live.get(BLUE, "/Marti/api/plugins/info/all", "\"name\":\"mute\"");
            live.expect(404, ADMIN, "POST", "/Marti/api/plugins/info/enabled?status=true&name=hosted", "", "false");
        }
    }

    @Test
    void anInterceptorWithoutTypesIsAskedAboutEverything() throws Exception {
        try (LiveServer live = new LiveServer(c -> { }); ServerTest.TakClient blair = live.device(BLUE, "P-BLAIR", "BLAIR")) {
            ServerTest.WsClient asked = new ServerTest.WsClient();
            intercept(live, "timeoutMs=100", asked);
            waitUntilAsked(blair, asked, "a-n-A");
            for (String type : List.of("b-m-p-s-m", "u-d-f", "a-h-G")) {
                blair.send(LiveServer.event("ANY-" + type, type, 1, 1));
                assertEquals("P-BLAIR", question(asked, "ANY-" + type).get("source"));
            }
        }
    }

    @Test
    void anInterceptorIsToldTheGroupsAMessageGoesTo() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            live.server.directory.putUser("oneway", LiveServer.PASSWORD, false, List.of("Blue"), List.of("Red"));
            try (ServerTest.TakClient sender = live.device("oneway", "P-ONEWAY", "ONEWAY")) {
                ServerTest.WsClient asked = new ServerTest.WsClient();
                intercept(live, "timeoutMs=100", asked);
                waitUntilAsked(sender, asked, "a-n-A");
                sender.send(LiveServer.event("TOLD", "a-h-G", 1, 1));
                assertEquals(List.of("Blue"), question(asked, "TOLD").get("groups"));
            }
        }
    }

    @Test
    void repositoryRecordsWithoutAFileOrATimeAreHandled() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            live.server.store("atak-plugins.jsonl").put("odd", Json.map("id", "odd", "name", "Odd", "package", "org.odd", "connection", true, "enrollment", true));
            live.server.store("atak-plugins.jsonl").put("kept", Json.map("id", "kept", "name", "Kept here", "package", "org.kept", "enrollment", false));
            for (String page : List.of("/Marti/api/device/profile/connection?syncSecago=60&clientUid=X", "/Marti/api/tls/profile/enrollment?clientUid=X")) {
                assertTrue(live.send(ADMIN, "GET", page, null).statusCode() < 300, page);
            }
            live.expect(200, ADMIN, "DELETE", "/api/plugins/odd", null, "\"ok\":true");
        }
    }

    @Test
    void anOrdinaryProgramIsListedAsOne() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            for (int size : new int[] {3, 30, 30}) {
                byte[] apk = org.jtak.util.ApkTest.program(new byte[size]);
                Map<String, Object> made = Json.parseObject(new String(live.send(ADMIN, "POST", "/api/plugins", apk).body(), StandardCharsets.UTF_8));
                assertEquals(List.of("app", "org.example.program", "Route tool"), List.of(made.get("type"), made.get("package"), made.get("name")));
                assertEquals(size > 8, live.unzip(BLUE, "/api/packages/product.infz").containsKey("icons/" + made.get("hash") + ".png"));
            }
            live.get(BLUE, "/api/packages/5.9.0/product.inf", "org.example.program");
            live.get(BLUE, "/api/packages/org.example.program.apk", "AndroidManifest.xml");
            live.expect(404, BLUE, "GET", "/api/packages/repositories.inf", null);
            try (var files = Files.newDirectoryStream(live.server.dataDir.resolve("atak-plugins"), "*.apk")) {
                for (Path file : files) {
                    Files.delete(file);
                }
            }
            live.expect(404, BLUE, "GET", "/api/packages/org.example.program.apk", null, "no package with that name");
            live.server.store("atak-plugins.jsonl").put("odd", Json.map("id", "odd", "name", "Odd", "package", "org.odd", "hash", "../../ca/key"));
            live.get(BLUE, "/api/packages/product.inf", "org.odd", ",,");
            assertEquals(Set.of("product.inf"), live.unzip(BLUE, "/api/packages/product.infz").keySet().stream().filter(n -> !n.contains("icons/")).collect(java.util.stream.Collectors.toSet()));
        }
    }

    @Test
    void everyWayToReachAPluginPage() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            ServerPlugins.writeDefs(live.server.dataDir.resolve("plugins.json"), List.of(host(live, "sad", "{\"http\":true,\"public\":true,\"takPluginHost\":true}")));
            live.server.plugins.reload();
            ServerTest.waitFor(() -> live.server.plugins.logs("sad").toString(), "sad ready", START_MILLIS);
            live.get(BLUE, "/Marti/api/plugins/info/all", "\"name\":\"sad\"", "!sad official");
            live.expect(200, NOBODY, "GET", "/plugins/sad/public", null, "sad got GET /public");
            live.expect(200, BLUE, "GET", "/plugins/sad/page?", null, "sad got GET /page ");
            live.expect(401, NOBODY, "GET", "/plugins/sad/publicity", null);
            assertEquals(200, live.send(BLUE, "HEAD", "/plugins/sad/page", null).statusCode());
            java.net.http.HttpClient secure = HttpClient.newBuilder().sslContext(org.jtak.net.Tls.withoutCertificate(List.of(live.server.ca.cert()))).build();
            HttpRequest page = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + live.config.httpsPort + "/plugins/sad/headers"))
                    .header("Authorization", ServerTest.basic(BLUE, LiveServer.PASSWORD)).build();
            String seen = secure.send(page, HttpResponse.BodyHandlers.ofString()).body().toLowerCase(java.util.Locale.ROOT);
            assertTrue(seen.contains("x-forwarded-proto=[https]") && !seen.contains("h2c"), seen);
        }
    }

    @Test
    void onlyAPluginWithItsTokenMayInterceptMessages() throws Exception {
        try (LiveServer live = new LiveServer(c -> { }); ServerTest.TakClient blair = live.device(BLUE, "P-BLAIR", "BLAIR")) {
            ServerPlugins.writeDefs(live.server.dataDir.resolve("plugins.json"), List.of(host(live, "guard", "{}")));
            live.server.plugins.reload();
            ServerTest.waitFor(() -> live.server.plugins.logs("guard").toString(), "guard ready", START_MILLIS);
            String page = "/api/plugins/intercept";
            for (String who : List.of("plugin-guard", "plugin-other", "guard")) {
                live.addUser(who, false, "Blue");
                live.expect(403, who, "GET", page, null, "only server plugins and administrators");
            }
            String token = live.token("plugin-guard");
            ServerTest.WsClient asked = new ServerTest.WsClient();
            WebSocket ws = HttpClient.newHttpClient().newWebSocketBuilder().header("Authorization", "Bearer " + token)
                    .buildAsync(URI.create("ws://127.0.0.1:" + live.config.httpPort + page + "?types=a-f-G"), asked).get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            waitUntilAsked(blair, asked, "a-f-G");
            blair.send(LiveServer.event("LONGER", "a-f-G-U", 1, 1));
            Map<String, Object> question = question(asked, "LONGER");
            ws.sendText(LiveServer.json("id", question.get("id"), "action", "keep"), true).get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            blair.send(LiveServer.event("LIKE-IT", "a-f-Gx", 1, 1));
            blair.send(LiveServer.event("EXACT", "a-f-G", 1, 1));
            question(asked, "EXACT");
        }
    }

    @Test
    void interceptorsComeAndGoOnTheirOwn() throws Exception {
        try (LiveServer live = new LiveServer(c -> { });
             ServerTest.TakClient blair = live.device(BLUE, "P-BLAIR", "BLAIR");
             ServerTest.TakClient chief = live.device(ADMIN, "P-CHIEF", "CHIEF")) {
            ServerTest.WsClient first = new ServerTest.WsClient();
            ServerTest.WsClient second = new ServerTest.WsClient();
            WebSocket leaving = intercept(live, "timeoutMs=100", first);
            intercept(live, "timeoutMs=100", second);
            waitUntilAsked(blair, first, "a-n-A");
            waitUntilAsked(blair, second, "a-n-A");
            leaving.sendClose(WebSocket.NORMAL_CLOSURE, "").get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            blair.send(LiveServer.event("ALONE", "a-h-G", 1, 1));
            assertEquals("P-BLAIR", question(second, "ALONE").get("source"), "the interceptor that stayed was no longer asked");
            assertEquals("ALONE", chief.next("a-h-G", WAIT_MILLIS).uid);
        }
    }

    /** A program that was told to leave and does not hang up must not hold messages back. */
    @Test
    void anInterceptorThatWasClosedIsNotAsked() throws Exception {
        try (LiveServer live = new LiveServer(c -> { });
             ServerTest.TakClient blair = live.device(BLUE, "P-BLAIR", "BLAIR");
             ServerTest.TakClient chief = live.device(ADMIN, "P-CHIEF", "CHIEF");
             java.net.Socket stuck = new java.net.Socket("127.0.0.1", live.config.httpPort)) {
            live.addUser("second", true, "Blue");
            stuck.getOutputStream().write(("GET /api/plugins/intercept?timeoutMs=5000&types=a-h HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: a2V5\r\n"
                    + "Sec-WebSocket-Version: 13\r\nAuthorization: " + ServerTest.basic("second", LiveServer.PASSWORD) + "\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            stuck.setSoTimeout((int) WAIT_MILLIS);
            assertEquals('H', stuck.getInputStream().read());
            ServerTest.WsClient other = new ServerTest.WsClient();
            intercept(live, "timeoutMs=100&types=a-n", other);
            waitUntilAsked(blair, other, "a-n-A");
            live.server.directory.putUser("second", "", false, List.of("Blue"), List.of("Blue"));
            assertTrue(ServerTest.waitFor(() -> {
                long begin = System.nanoTime();
                blair.send(LiveServer.event("PAST-" + begin, "a-h-G", 1, 1));
                chief.next("a-h-G", WAIT_MILLIS);
                return java.time.Duration.ofNanos(System.nanoTime() - begin).toSeconds() < 3 ? "quick" : "slow";
            }, "quick", 3 * WAIT_MILLIS).contains("quick"), "a closed interceptor still held messages back");
        }
    }
}
