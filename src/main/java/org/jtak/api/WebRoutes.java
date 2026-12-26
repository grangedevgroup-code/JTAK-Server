package org.jtak.api;

import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

import static org.jtak.api.Api.PUBLIC;

/** Serves the web dashboard files bundled in the jar. */
final class WebRoutes {
    private static final Map<String, String> TYPES = Map.of(
            "html", "text/html; charset=utf-8",
            "css", "text/css; charset=utf-8",
            "js", "text/javascript; charset=utf-8",
            "svg", "image/svg+xml",
            "png", "image/png",
            "ico", "image/x-icon",
            "json", "application/json");
    private static final String CSP = "default-src 'self'; img-src 'self' data:; media-src 'self' blob:; style-src 'self'; "
            + "script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";

    WebRoutes() {
    }

    void register(Router r) {
        r.add("GET", "/", PUBLIC, q -> asset("index.html"));
        r.add("GET", "/favicon.ico", PUBLIC, q -> asset("favicon.ico"));
        r.add("GET", "/web/{path*}", PUBLIC, q -> asset(q.param("path")));
    }

    static Response asset(String path) throws IOException {
        if (path.isEmpty() || path.contains("..") || path.contains("\\") || path.startsWith("/")) {
            return Response.text(404, "not found");
        }
        byte[] content = content(path);
        if (content == null) {
            return Response.text(404, "not found");
        }
        String ext = path.substring(path.lastIndexOf('.') + 1);
        return Response.bytes(200, TYPES.getOrDefault(ext, "application/octet-stream"), content)
                .header("Content-Security-Policy", CSP)
                .header("X-Frame-Options", "DENY")
                .header("Referrer-Policy", "no-referrer")
                .header("Cache-Control", "no-cache");
    }

    // A dashboard file, or null when there is none with that name.
    private static byte[] content(String path) throws IOException {
        try (InputStream in = WebRoutes.class.getResourceAsStream("/web/" + path)) {
            return in == null ? null : in.readAllBytes();
        }
    }
}
