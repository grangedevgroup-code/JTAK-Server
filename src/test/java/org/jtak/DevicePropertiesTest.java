package org.jtak;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.jtak.store.Collection;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Values that apps keep with a device stay inside the group that stored them and cannot fill the server. */
class DevicePropertiesTest {
    private static final String PAGE = "/Marti/api/properties/";
    private static final int LARGEST_PROPERTY = 8192;
    private static final int ONE_USERS_SHARE = 1000;
    private static final int WRITERS = 16;
    private static LiveServer live;
    private static String blair;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
        blair = live.token(BLUE);
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static void put(int status, String who, String uid, String key, Object value) throws Exception {
        live.expect(status, who, "PUT", PAGE + uid, json("key", key, "value", value));
    }

    @Test
    void anotherGroupSeesAndChangesNothing() throws Exception {
        put(200, blair, "GROUP-1", "color", "red");
        live.get(blair, PAGE + "uids", "GROUP-1");
        live.get(ADMIN, PAGE + "GROUP-1/all", "\"color\":[\"red\"]");
        live.get(RED, PAGE + "uids", "!GROUP-1");
        live.get(RED, PAGE + "GROUP-1/all", "!red");
        live.expect(404, RED, "GET", PAGE + "GROUP-1/color", null, "no such property");
        put(403, RED, "GROUP-1", "color", "green");
        live.expect(200, RED, "DELETE", PAGE + "GROUP-1/color", null);
        live.expect(200, RED, "DELETE", PAGE + "GROUP-1/all", null);
        live.get(blair, PAGE + "GROUP-1/color", "[\"red\"]");
        live.expect(200, blair, "DELETE", PAGE + "GROUP-1/color", null);
        live.expect(404, blair, "GET", PAGE + "GROUP-1/color", null, "no such property");
    }

    @Test
    void onlyTheDevicesOwnUserOrAnAdministratorChangesIt() throws Exception {
        ServerTest.TakClient bea = live.device(BLUE, "OWN-1", "BEA");
        try {
            put(200, blair, "OWN-1", "color", "red");
            put(403, RED, "OWN-1", "shape", "round");
            live.expect(403, RED, "DELETE", PAGE + "OWN-1/all", null, "only the user of this device");
            live.expect(403, RED, "DELETE", PAGE + "OWN-1/color", null, "only the user of this device");
            put(200, ADMIN, "OWN-1", "color", "blue");
            live.get(blair, PAGE + "OWN-1/color", "[\"red\",\"blue\"]");
        } finally {
            bea.close();
        }
    }

    @Test
    void wrongPropertiesAreRefused() throws Exception {
        put(400, blair, "WRONG-1", "", "red");
        put(400, blair, "WRONG-1", "k".repeat(257), "red");
        put(400, blair, "WRONG-1", "notes", "x".repeat(LARGEST_PROPERTY));
        live.expect(400, blair, "PUT", PAGE + "WRONG-1", "[]");
        live.expect(413, blair, "PUT", PAGE + "WRONG-1", json("key", "notes", "value", "x".repeat(LARGEST_PROPERTY * 8)));
        live.get(blair, PAGE + "WRONG-1/all", "!notes");
        live.expect(200, blair, "PUT", PAGE + "WRONG-1", json("key", "empty"));
        live.get(blair, PAGE + "WRONG-1/empty", "\"data\":[]");
    }

    @Test
    void theNewestValuesAreKeptLast() throws Exception {
        for (Object value : List.of("red", List.of("green", "blue"), "red")) {
            put(200, blair, "ORDER-1", "color", value);
        }
        live.get(blair, PAGE + "ORDER-1/color", "[\"green\",\"blue\",\"red\"]");
        for (int i = 0; i < 5; i++) {
            put(200, blair, "ORDER-1", "notes", i + "x".repeat(LARGEST_PROPERTY / 3));
        }
        live.get(blair, PAGE + "ORDER-1/notes", "\"4xxx", "\"3xxx", "!\"0xxx", "!\"1xxx", "!\"2xxx");
    }

    @Test
    void valuesSentAtTheSameMomentAreAllKept() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Void>> sent = IntStream.range(0, WRITERS).mapToObj(i -> pool.<Void>submit(() -> {
                go.await();
                put(200, blair, "RACE-1", "seen", "value-" + i);
                return null;
            })).toList();
            go.countDown();
            for (Future<Void> f : sent) {
                f.get();
            }
        }
        Object values = Json.parseObject(live.get(blair, PAGE + "RACE-1/seen")).get("data");
        assertEquals(WRITERS, ((List<?>) values).size(), "a value was lost: " + values);
    }

    @Test
    void oneUserCannotFillTheServer() throws Exception {
        Collection stored = live.server.store("properties.jsonl");
        IntStream.range(0, ONE_USERS_SHARE).forEach(i -> stored.put("FULL-" + i + "\0k",
                Json.map("uid", "FULL-" + i, "key", "k", "values", List.of(i), "user", RED, "groups", List.of("Red"))));
        String refused = live.expect(409, RED, "PUT", PAGE + "FULL-NEW", json("key", "k", "value", 1));
        assertTrue(refused.contains("delete some first"), refused);
        put(200, RED, "FULL-1", "k", "still changes");
        put(200, blair, "FULL-NEW", "k", 1);
        live.expect(200, RED, "DELETE", PAGE + "FULL-2/all", null);
        put(200, RED, "FULL-NEXT", "k", 1);
    }

    @Test
    void propertiesFromBeforeGroupsWereKeptStayReadable() throws Exception {
        live.server.store("properties.jsonl").put("OLD-1\0color", Json.map("uid", "OLD-1", "key", "color", "values", List.of("red")));
        live.get(RED, PAGE + "OLD-1/color", "[\"red\"]");
        put(200, blair, "OLD-1", "color", "blue");
        live.get(RED, PAGE + "OLD-1/color", "[\"red\",\"blue\"]");
    }

    /** On a network where nobody signs in, everyone without an account shares one place. */
    @Test
    void someoneWithoutAnAccountKeepsValuesToo() throws Exception {
        live.expect(200, "", "PUT", PAGE + "NOBODYS-1", json("key", "color", "value", "green"));
        live.expect(200, "", "GET", PAGE + "NOBODYS-1/color", null, "green");
        live.expect(200, BLUE, "GET", PAGE + "NOBODYS-1/all", null, "!green");
    }
}
