package org.jtak.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AwsCredentialsTest {
    private static final String ROLES = "/latest/meta-data/iam/security-credentials/";
    private static final String KEYS = "{\"AccessKeyId\":\"ROLE\",\"SecretAccessKey\":\"role-secret\",\"Token\":\"t\",\"Expiration\":\"%s\"}";

    @TempDir
    Path dir;
    private final Map<String, String> environment = new HashMap<>();
    private final Map<String, String> pages = new ConcurrentHashMap<>();
    private final Map<String, String> asked = new ConcurrentHashMap<>();
    private HttpServer metadata;
    private String address;

    @BeforeEach
    void start() throws IOException {
        metadata = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        metadata.createContext("/", x -> {
            String path = x.getRequestURI().getRawPath();
            asked.put(path, x.getRequestMethod() + " " + x.getRequestHeaders().getFirst("X-aws-ec2-metadata-token") + " " + x.getRequestHeaders().getFirst("Authorization"));
            byte[] body = pages.getOrDefault(path, "").getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(pages.containsKey(path) ? 200 : 404, body.length == 0 ? -1 : body.length);
            x.getResponseBody().write(body);
            x.close();
        });
        metadata.start();
        address = "http://127.0.0.1:" + metadata.getAddress().getPort();
        // Keeps the test away from the real credentials file of whoever runs it.
        environment.put("AWS_SHARED_CREDENTIALS_FILE", dir.resolve("none").toString());
    }

    @AfterEach
    void stop() {
        metadata.stop(0);
    }

    private Aws.Provider provider() {
        return new Aws.Provider(null, environment, address);
    }

    private static String keys(Instant expires) {
        return KEYS.formatted(expires);
    }

    @Test
    void savedKeysComeFirstThenTheEnvironmentThenTheFile() throws Exception {
        Path file = Files.writeString(dir.resolve("credentials"),
                "[default]\naws_access_key_id = FILE\naws_secret_access_key = s\n[work]\naws_access_key_id = WORK\naws_secret_access_key = s\naws_session_token = w\n");
        environment.put("AWS_SHARED_CREDENTIALS_FILE", file.toString());
        assertEquals("FILE", provider().get().accessKeyId());
        environment.put("AWS_DEFAULT_PROFILE", "work");
        assertEquals("WORK", provider().get().accessKeyId());
        environment.put("AWS_ACCESS_KEY", " ENV ");
        assertEquals("WORK", provider().get().accessKeyId(), "a key without its secret was used");
        environment.put("AWS_SECRET_KEY", "s");
        environment.put("AWS_SESSION_TOKEN", "session");
        assertEquals(new Aws.Credentials("ENV", "s", "session", null), provider().get());
        Aws.Credentials saved = new Aws.Credentials("SAVED", "s", "", null);
        assertSame(saved, new Aws.Provider(saved, environment, address).get());
    }

    @Test
    void instanceKeysAreReusedUntilTheyExpire() throws Exception {
        pages.put("/latest/api/token", "metadata-token\n");
        pages.put(ROLES, "tak role\nother");
        pages.put(ROLES + "tak+role", keys(Instant.now().plusSeconds(3600)));
        pages.put("/latest/meta-data/placement/region", "us-west-2\n");
        Aws.Provider p = provider();
        Aws.Credentials first = p.get();
        assertEquals("ROLE", first.accessKeyId());
        assertEquals("GET metadata-token null", asked.get(ROLES + "tak+role"));
        assertEquals("PUT null null", asked.get("/latest/api/token"));
        pages.put(ROLES + "tak+role", keys(Instant.now().minusSeconds(1)));
        assertSame(first, p.get(), "keys that still work were fetched again");
        assertThrows(IOException.class, provider()::get, "expired keys were used");
        assertEquals("us-west-2", p.region());
        environment.put("AWS_DEFAULT_REGION", "eu-north-1");
        assertEquals("eu-north-1", p.region());
    }

    @Test
    void aServerOutsideAwsSaysWhatIsMissing() {
        String why = assertThrows(IOException.class, provider()::get).getMessage();
        assertTrue(why.contains("AWS_ACCESS_KEY_ID") && why.contains("HTTP 404"), why);
        assertEquals("", provider().region());
        pages.put("/latest/api/token", "t");
        pages.put(ROLES, "");
        assertThrows(IOException.class, provider()::get);
        environment.put("AWS_EC2_METADATA_DISABLED", "true");
        asked.clear();
        why = assertThrows(IOException.class, provider()::get).getMessage();
        assertFalse(why.contains("HTTP"), why);
        assertEquals("", provider().region());
        assertTrue(asked.isEmpty(), "the instance was asked although that is turned off");
    }

    @Test
    void containerKeysComeOnlyFromAllowedAddresses() throws Exception {
        pages.put("/task", keys(Instant.now().plusSeconds(3600)));
        environment.put("AWS_EC2_METADATA_DISABLED", "true");
        environment.put("AWS_CONTAINER_CREDENTIALS_FULL_URI", address + "/task");
        assertEquals("ROLE", provider().get().accessKeyId());
        assertEquals("GET null null", asked.get("/task"));
        environment.put("AWS_CONTAINER_AUTHORIZATION_TOKEN", "container-token");
        assertEquals("ROLE", provider().get().accessKeyId());
        assertEquals("GET null container-token", asked.get("/task"));
        environment.put("AWS_CONTAINER_CREDENTIALS_FULL_URI", "http://192.0.2.1/task");
        String why = assertThrows(IOException.class, provider()::get).getMessage();
        assertTrue(why.contains("must use https"), why);
        for (String allowed : List.of("https://example.com/x", "http://localhost/x", "http://127.0.0.1/x", "http://[::1]/x", "http://169.254.170.2/x", "http://169.254.170.23/x",
                "http://[fd00:ec2::23]/x")) {
            assertTrue(Aws.Provider.containerHostAllowed(allowed), allowed);
        }
        for (String refused : List.of("http://example.com/x", "http://169.254.169.254/x", "ftp://127.0.0.1/x", "/x", "not a url", "http://999.1.1.1/x", "http://[fd00:ec2::24]/x")) {
            assertFalse(Aws.Provider.containerHostAllowed(refused), refused);
        }
    }

    @Test
    void keysWithoutAnExpiryStayValid() {
        Aws.Credentials c = Aws.Provider.role("{\"AccessKeyId\":\"A\",\"SecretAccessKey\":\"S\"}");
        assertNull(c.expires());
        assertTrue(c.valid());
        assertFalse(Aws.Provider.role("{}").valid());
    }
}
