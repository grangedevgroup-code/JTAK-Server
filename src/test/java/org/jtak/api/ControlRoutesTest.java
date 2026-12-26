package org.jtak.api;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.jtak.Server;
import org.jtak.UpdatesTest;
import org.jtak.agent.AgentFiles;
import org.jtak.auth.Identity;
import org.jtak.http.HttpServer;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.net.ConnectionGuard;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Restart, update and VPN requests from the dashboard when server control is gone, broken or gets a signed program. */
class ControlRoutesTest {
    private static final long MAX_BODY_BYTES = 1 << 20;
    private static final Identity CHIEF = new Identity("chief", true, Set.of(), Set.of(), "password");
    private static final String ACTIONS = "/api/control/actions";
    private static final String UPDATE = "/api/control/update";
    @TempDir
    Path dir;
    private Server server;
    private HttpServer pages;
    private AgentFiles agent;
    private KeyPair releaseKey;

    @BeforeEach
    void start() throws Exception {
        server = new Server(dir.resolve("data"), "1.0.0");
        releaseKey = UpdatesTest.newKey();
        Router router = new Router();
        new ControlRoutes(new Api(server), releaseKey.getPublic()).register(router);
        pages = HttpServer.plain("127.0.0.1", 0, q -> answer(router, q), () -> MAX_BODY_BYTES, ConnectionGuard.uncapped());
        pages.start();
        agent = server.agentFiles;
        agent.prepare(false);
    }

    @AfterEach
    void stop() throws Exception {
        pages.close();
        server.close();
    }

    private static Response answer(Router router, Request q) {
        Router.Match match = router.match(q.method, q.path);
        q.attrs.put("identity", CHIEF);
        try {
            return match.route().handler().handle(q);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void agentReports(String version) throws Exception {
        Files.writeString(agent.results().resolve("agent.json"), Json.write(Json.map("alive", Instant.now().toString(), "version", version)));
    }

    private void expect(int status, String method, String path, byte[] body, String part, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + pages.port() + path)).method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        if (headers.length > 0) {
            b.headers(headers);
        }
        HttpResponse<String> r = HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, r.statusCode(), r.body());
        assertTrue(r.body().contains(part), r.body());
    }

    @Test
    void withoutServerControlEachPageSaysSo() throws Exception {
        expect(200, "GET", "/api/control", new byte[0], "\"agent\":null,\"version\":\"1.0.0\",\"agentOutdated\":false");
        expect(503, "POST", UPDATE, UpdatesTest.jar("9.9.9"), "server control is not running");
        expect(503, "POST", ACTIONS, "{\"action\":\"restart\"}".getBytes(), "server control is not running");
        expect(400, "POST", ACTIONS, "[]".getBytes(), "expected an action");
        expect(400, "POST", ACTIONS, "{\"action\":\"update\"}".getBytes(), "upload the new program to " + UPDATE);
    }

    @Test
    void onlyASignedProgramIsPassedOn() throws Exception {
        agentReports("0.9.0");
        expect(200, "GET", "/api/control", new byte[0], "\"agentOutdated\":true");
        byte[] program = UpdatesTest.jar("9.9.9");
        String header = "X-JTAK-Signature";
        expect(400, "POST", UPDATE, "not a program".getBytes(), "not a JTAK Server program");
        expect(400, "POST", UPDATE, program, "not signed");
        expect(400, "POST", UPDATE, program, "not signed", header, UpdatesTest.sign(UpdatesTest.newKey(), "9.9.9", program));
        expect(400, "POST", UPDATE, program, "not signed", header, UpdatesTest.sign(releaseKey, "9.9.8", program));
        assertEquals(List.of(), names(agent.staged()), "a refused program was kept");
        expect(202, "POST", UPDATE, program, "\"action\":\"update\"", header, UpdatesTest.sign(releaseKey, "9.9.9", program));
        assertEquals(List.of(UpdatesTest.sha(program) + ".jar"), names(agent.staged()));
        assertEquals(1, names(agent.requests()).size());
        String asked = Files.readString(agent.requests().resolve(names(agent.requests()).getFirst()));
        assertTrue(asked.contains("\"by\":\"chief\"") && asked.contains(UpdatesTest.sha(program)), asked);
    }

    @Test
    void foldersThatCannotBeWrittenAreReported() throws Exception {
        agentReports("1.0.0");
        expect(200, "GET", "/api/control", new byte[0], "\"agentOutdated\":false");
        Files.delete(agent.staged());
        expect(400, "POST", UPDATE, UpdatesTest.jar("9.9.9"), "staged");
        Files.delete(agent.requests());
        expect(503, "POST", ACTIONS, "{\"action\":\"restart\"}".getBytes(), "could not reach server control");
    }

    private static List<String> names(Path folder) throws Exception {
        try (var all = Files.list(folder)) {
            return all.map(p -> p.getFileName().toString()).toList();
        }
    }
}
