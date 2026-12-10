package org.jtak.pluginhost;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** Calls the JTAK server's REST API with the plugin's own token. */
public final class Jtak {
    final String base;
    final String token;
    final HttpClient http;

    public Jtak(String base, String token) {
        this.base = base.replaceAll("/+$", "");
        this.token = token;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    public static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(60)).header("Authorization", "Bearer " + token);
    }

    /** Sends a request and returns the response, whatever its status. */
    public HttpResponse<byte[]> call(String method, String path, String contentType, byte[] body) throws IOException {
        HttpRequest.Builder b = request(path);
        if (contentType != null) {
            b.header("Content-Type", contentType);
        }
        b.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body));
        try {
            return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    /** Sends a request and returns the body, throwing on any status outside 200 to 299. */
    public byte[] ok(String method, String path, String contentType, byte[] body) throws IOException {
        HttpResponse<byte[]> r = call(method, path, contentType, body);
        if (r.statusCode() / 100 != 2) {
            throw new IOException(method + " " + path + " failed with " + r.statusCode() + ": "
                    + new String(r.body(), StandardCharsets.UTF_8));
        }
        return r.body();
    }

    public String text(String method, String path) throws IOException {
        return new String(ok(method, path, null, null), StandardCharsets.UTF_8);
    }

    /** The WebSocket address for a path on the server. */
    public URI ws(String path) {
        return URI.create(base.replaceFirst("^http", "ws") + path);
    }
}
