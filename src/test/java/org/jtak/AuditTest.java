package org.jtak;

import org.jtak.pki.CertAuthority;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuditTest {
    private static final String WRONG_PASSWORD = "Guessed-QZ-Secret-91";

    private static HttpResponse<String> get(int port, String path, String user, String password) throws Exception {
        String login = Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Basic " + login).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static List<Map<String, Object>> entries(Path dir) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir.resolve("audit"))) {
            for (Path f : files.sorted().toList()) {
                org.jtak.util.PrivateFilesTest.assertPrivate(f);
                for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    assertTrue(!line.contains(WRONG_PASSWORD), "the audit log holds a password: " + line);
                    out.add(Json.parseObject(line));
                }
            }
        }
        return out;
    }

    private static Map<String, Object> find(List<Map<String, Object>> all, String event, String key, String value) {
        for (Map<String, Object> e : all) {
            if (event.equals(e.get("event")) && value.equals(String.valueOf(e.get(key)))) {
                return e;
            }
        }
        throw new AssertionError("no " + event + " event with " + key + " " + value + " in " + all);
    }

    @Test
    void securityEventsAreRecordedWithWhoAndWhereButNoSecrets(@TempDir Path dir) throws Exception {
        System.setProperty("jtak.localAgent", "false");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = 0;
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = ServerTest.freePort();
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.video.put("enabled", false);
        c.save(dir.resolve("config.json"));
        try (Server s = new Server(dir, "test")) {
            s.directory.putUser("qzaudited", "Audited-2026-ok", false, List.of("Blue"), List.of("Blue"));
            s.start();
            for (int i = 0; i < 5; i++) {
                assertEquals(401, get(c.httpPort, "/api/users", "qzaudited", WRONG_PASSWORD).statusCode());
            }
            Thread.sleep(1100);
            s.directory.putUser("qzother", "Other-2026-okay", false, List.of("Blue"), List.of("Blue"));
            assertEquals(403, get(c.httpPort, "/api/users", "qzother", "Other-2026-okay").statusCode());

            CertAuthority.Issued is = s.ca.issueClient("qzother", Duration.ofDays(1));
            s.directory.recordCert(is.cert(), "qzother", "", "test");
            s.directory.revoke(is.cert().getSerialNumber().toString(16));

            Config changed = Config.load(dir.resolve("config.json"));
            changed.historyDays = 3;
            s.updateConfig(changed);
        }
        List<Map<String, Object>> all = entries(dir);
        Map<String, Object> failed = find(all, "signin.failed", "user", "qzaudited");
        assertEquals("127.0.0.1", failed.get("from"));
        assertTrue(all.stream().filter(e -> "signin.failed".equals(e.get("event"))).count() >= 5);
        find(all, "signin.locked", "user", "qzaudited");
        Map<String, Object> denied = find(all, "access.denied", "path", "/api/users");
        assertEquals("qzother", denied.get("actor"));
        assertEquals("127.0.0.1", denied.get("from"));
        assertEquals("server", find(all, "user.created", "user", "qzother").get("actor"));
        find(all, "cert.issued", "user", "qzother");
        find(all, "cert.revoked", "user", "qzother");
        Map<String, Object> settings = find(all, "settings.changed", "actor", "server");
        assertTrue(String.valueOf(settings.get("sections")).contains("retention"), "the changed section was not named: "
                + settings);
    }
}
