package org.jtak.http;

import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class RouterTest {
    private final Router router = new Router();

    private void add(String method, String pattern) {
        router.add(method, pattern, "user", q -> null);
    }

    private String matched(String method, String path) {
        Router.Match m = router.match(method, path);
        return m.route() == null ? null : m.route().method() + " " + m.route().pattern();
    }

    @Test
    void theMostExactPatternWins() {
        add("GET", "/files/{name*}");
        add("GET", "/files/{id}");
        add("GET", "/files/list/");
        assertEquals("GET /files/list", matched("GET", "/files/list"));
        assertEquals("GET /files/{id}", matched("GET", "/files/7/"));
        assertEquals("GET /files/{name*}", matched("HEAD", "/files/a/b"));
        assertEquals(Map.of("name", "a/b"), router.match("GET", "/files/a/b").params());
        assertEquals(Map.of("name", ""), router.match("GET", "/files").params());
    }

    @Test
    void emptyPartsMatchNoName() {
        add("GET", "/users/{name}/groups");
        assertNull(matched("GET", "/users//groups"));
        assertNull(matched("GET", "/users"));
        assertNull(matched("GET", "/users/ann/groups/more"));
    }

    @Test
    void anotherMethodIsNamed() {
        add("PUT", "/users/{name}");
        assertNull(matched("GET", "/users/ann"));
        assertEquals(Set.of("PUT"), router.match("GET", "/users/ann").allowed());
    }

    @Test
    void onlyPagesCanBeAskedForTheirHeaders() {
        add("PUT", "/users/{name}");
        assertNull(matched("HEAD", "/users/ann"));
        assertEquals(Set.of("PUT"), router.match("HEAD", "/users/ann").allowed());
    }

    @Test
    void anAddressWithoutASlashNamesTheSamePage() {
        add("GET", "users/{name}");
        assertEquals("GET users/{name}", matched("GET", "users/ann"));
        assertEquals("GET users/{name}", matched("GET", "/users/ann"));
        assertNull(matched("OPTIONS", "*"));
    }
}
