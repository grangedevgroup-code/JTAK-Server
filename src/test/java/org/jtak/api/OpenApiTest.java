package org.jtak.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.junit.jupiter.api.Test;

class OpenApiTest {
    private static Router sample() {
        Router r = new Router();
        r.add("GET", "/Marti/api/version", Api.PUBLIC, q -> Response.ok("v"));
        r.add("GET", "/Marti/api/missions/{name}", Api.USER, q -> Response.ok("m"));
        r.add("PUT", "/Marti/api/missions/{name}", Api.ADMIN, q -> Response.ok("m"));
        r.add("GET", "/files/{path*}", Api.SIGNED_IN, q -> Response.ok("f"));
        r.add("*", "/legacy", Api.PUBLIC, q -> Response.ok("l"));
        return r;
    }

    @Test
    @SuppressWarnings("unchecked")
    void everyDocumentedPathAndMethodResolvesToARoute() {
        Router r = sample();
        Map<String, Object> paths = (Map<String, Object>) new OpenApi(r, "1").document().get("paths");
        int operations = 0;
        for (Map.Entry<String, Object> path : paths.entrySet()) {
            String concrete = path.getKey().replaceAll("\\{[^}]+}", "x");
            for (String method : ((Map<String, Object>) path.getValue()).keySet()) {
                Router.Match m = r.match(method.toUpperCase(java.util.Locale.ROOT), concrete);
                assertNotNull(m.route(), method + " " + path.getKey() + " is documented but not handled");
                operations++;
            }
        }
        assertEquals(4, operations);
        assertFalse(paths.containsKey("/legacy"), "catch-all method routes are left out");
    }

    @Test
    @SuppressWarnings("unchecked")
    void operationsCarryPathParametersAndAccess() {
        Map<String, Object> paths = (Map<String, Object>) new OpenApi(sample(), "1").document().get("paths");
        Map<String, Object> put = (Map<String, Object>) ((Map<String, Object>) paths.get("/Marti/api/missions/{name}")).get("put");
        assertEquals("admin", put.get("x-access"));
        assertEquals(List.of("missions"), put.get("tags"));
        assertEquals("name", ((Map<String, Object>) ((List<Object>) put.get("parameters")).get(0)).get("name"));
        Map<String, Object> files = (Map<String, Object>) ((Map<String, Object>) paths.get("/files/{path}")).get("get");
        assertNotNull(files, "a rest-of-path parameter is documented as a plain parameter");
        Map<String, Object> version = (Map<String, Object>) ((Map<String, Object>) paths.get("/Marti/api/version")).get("get");
        assertTrue(!version.containsKey("security"), "public routes need no credentials");
    }

    @Test
    void aPathIsGroupedByTheWordAfterApi() {
        assertEquals("missions", OpenApi.tag("/Marti/api/missions/{name}"));
        assertEquals("files", OpenApi.tag("/files/{name}"));
        assertEquals("own", OpenApi.tag("/own/api/{name}"), "a parameter became the name of a group");
        assertEquals("root", OpenApi.tag("/"));
    }
}
