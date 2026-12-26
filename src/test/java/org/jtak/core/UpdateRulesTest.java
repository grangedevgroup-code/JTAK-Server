package org.jtak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.jtak.Config;
import org.jtak.agent.AgentFiles;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** When the server may update itself, and what it says when it may not. */
class UpdateRulesTest {
    private static final Instant NOON = Instant.parse("2026-12-25T12:30:00Z");
    @TempDir
    Path dir;
    private final Config config = new Config();

    private Updates updates(String version) throws IOException {
        AgentFiles agent = new AgentFiles(dir);
        Files.createDirectories(agent.results());
        Files.writeString(agent.results().resolve("agent.json"), Json.write(Json.map("alive", Instant.now().toString())));
        Updates u = new Updates(() -> config, agent, version);
        u.containerMarks = List.of(dir.resolve("container"));
        u.clock = Clock.fixed(NOON, ZoneOffset.UTC);
        return u;
    }

    @Test
    void aContainerIsUpdatedFromOutside() throws Exception {
        Updates u = updates("0.9.0");
        assertEquals("", u.blocked());
        Files.writeString(dir.resolve("container"), "");
        assertTrue(u.blocked().startsWith("running in a container"));
    }

    @Test
    void missingReleasesAreNamedByTheirPage() {
        String ours = "https://api.github.com/repos/grangedevgroup-code/JTAK-Server/releases?per_page=20";
        assertEquals("no published releases were found at github.com/grangedevgroup-code/JTAK-Server/releases",
                assertThrows(IOException.class, () -> Updates.checkFound(ours, 404)).getMessage());
    }

    @Test
    void anAutomaticUpdateWaitsForItsHour() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            Map<String, Object> release = Json.map("tag_name", "v0.9.1", "assets", List.of(Json.map("name", "jtak-server-0.9.1.jar", "browser_download_url", base + "/jar"),
                    Json.map("name", "SHA256SUMS", "browser_download_url", base + "/sums")));
            byte[] list = Json.write(List.of(release)).getBytes(StandardCharsets.UTF_8);
            server.createContext("/releases", x -> {
                x.sendResponseHeaders(200, list.length);
                x.getResponseBody().write(list);
                x.close();
            });
            server.start();
            config.updates = Json.map("url", base + "/none", "hour", 12);
            Updates u = updates("0.9.0");
            assertEquals(false, u.status().get("available"));
            u.job();
            assertTrue(Json.str(u.status(), "error", "").contains("no published releases"));
            config.updates = Json.map("url", base + "/releases", "hour", 11);
            u.job();
            assertEquals("", u.status().get("error"));
            config.updates = Json.map("url", base + "/releases", "hour", 12);
            assertTrue(assertThrows(IOException.class, u::job).getMessage().contains(base + "/sums"), "the update was not tried in its hour");
            Updates current = updates("0.9.1");
            current.job();
            assertEquals(List.of(false, ""), List.of(current.status().get("available"), current.status().get("error")));
        } finally {
            server.stop(0);
        }
    }
}
