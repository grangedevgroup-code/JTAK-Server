package org.jtak.api;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.util.Json;

/** Builds the OpenAPI description of the HTTP API from the router's route table, so it always matches the routes. */
final class OpenApi {
    private static final Map<String, String> ACCESS = Map.of(
            Api.PUBLIC, "No sign-in needed.",
            Api.USER, "Needs a device certificate, a token or a sign-in.",
            Api.SIGNED_IN, "Needs a named account, by certificate, token or sign-in.",
            Api.FULL_SIGN_IN, "Needs a named account signed in with every step it uses, the second one included.",
            Api.ADMIN, "Needs an administrator account.");

    private final Router router;
    private final String version;

    OpenApi(Router router, String version) {
        this.router = router;
        this.version = version;
    }

    void register(Router r) {
        r.add("GET", "/api/openapi.json", Api.SIGNED_IN, q -> Response.json(document()));
        r.add("GET", "/v3/api-docs", Api.SIGNED_IN, q -> Response.json(document()));
    }

    /** The OpenAPI 3.1 document listing every route with its path parameters and access level. */
    Map<String, Object> document() {
        Map<String, Object> paths = new TreeMap<>();
        for (Router.Route route : router.routes()) {
            if (route.method().equals("*")) {
                continue;
            }
            String path = route.pattern().replace("*}", "}");
            @SuppressWarnings("unchecked")
            Map<String, Object> item = (Map<String, Object>) paths.computeIfAbsent(path, k -> new TreeMap<>());
            item.put(route.method().toLowerCase(Locale.ROOT), operation(route, path));
        }
        Map<String, Object> security = Json.map(
                "basic", Json.map("type", "http", "scheme", "basic"),
                "bearer", Json.map("type", "http", "scheme", "bearer"));
        return Json.map(
                "openapi", "3.1.0",
                "info", Json.map("title", "JTAK Server API", "version", version),
                "paths", paths,
                "components", Json.map("securitySchemes", security));
    }

    private static Map<String, Object> operation(Router.Route route, String path) {
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("tags", List.of(tag(path)));
        op.put("description", ACCESS.getOrDefault(route.access(), "Access: " + route.access()));
        op.put("x-access", route.access());
        List<Object> params = new ArrayList<>();
        for (String segment : route.segments()) {
            if (segment.startsWith("{") && segment.endsWith("}")) {
                String name = segment.substring(1, segment.length() - 1).replace("*", "");
                params.add(Json.map("name", name, "in", "path", "required", true, "schema", Json.map("type", "string")));
            }
        }
        if (!params.isEmpty()) {
            op.put("parameters", params);
        }
        if (!route.access().equals(Api.PUBLIC)) {
            op.put("security", List.of(Json.map("basic", List.of()), Json.map("bearer", List.of())));
        }
        op.put("responses", Json.map("200", Json.map("description", "Success")));
        return op;
    }

    // Groups a path by the word after "api", such as missions for /Marti/api/missions/{name}.
    static String tag(String path) {
        String[] parts = path.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if (parts[i].equals("api") && !parts[i + 1].startsWith("{")) {
                return parts[i + 1];
            }
        }
        return parts.length > 1 ? parts[1] : "root";
    }
}
