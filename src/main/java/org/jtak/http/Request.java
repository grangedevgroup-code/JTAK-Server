package org.jtak.http;

import org.jtak.util.MemoryBudget;
import org.jtak.util.ParsedSize;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** One parsed HTTP request. */
public final class Request {
    // A body is in memory as received, as handed out and as parsed.
    private static final int BODY_COPIES = 3;
    private static final int COPY_BUFFER_BYTES = 16 * 1024;

    public final String method;
    public final String target;
    public final String path;
    public final String rawQuery;
    public final Map<String, List<String>> query;
    final Map<String, String> headers;
    public final String remote;
    public final X509Certificate clientCert;
    public final int localPort;
    public final boolean secure;
    final InputStream body;
    final long contentLength;
    private final long maxBody;
    private final MemoryBudget.Room room;
    private boolean bodyRead;
    /** Path parameters filled in by the router. */
    public final Map<String, String> params = new HashMap<>();
    /** Values that handlers and filters attach to the request. */
    public final Map<String, Object> attrs = new HashMap<>();
    Runnable onSignedIn = () -> { };

    Request(String method, String target, Map<String, String> headers, String remote, X509Certificate clientCert,
            int localPort, boolean secure, InputStream body, long contentLength, long maxBody, MemoryBudget.Room room) {
        this.room = room;
        this.method = method;
        this.target = target;
        int q = target.indexOf('?');
        String p = q < 0 ? target : target.substring(0, q);
        this.path = decodePath(p);
        this.rawQuery = q < 0 ? "" : target.substring(q + 1);
        this.query = parseQuery(rawQuery);
        this.headers = headers;
        this.remote = remote;
        this.clientCert = clientCert;
        this.localPort = localPort;
        this.secure = secure;
        this.body = body;
        this.contentLength = contentLength;
        this.maxBody = maxBody;
    }

    /** True when a browser says a website other than this server made the request. */
    public boolean fromAnotherSite() {
        String site = header("sec-fetch-site");
        if (site != null) {
            return !site.equals("same-origin") && !site.equals("none");
        }
        String origin = header("origin");
        if (origin == null || origin.isEmpty()) {
            return false;
        }
        String host = header("host");
        return host == null || !origin.replaceFirst("^[a-zA-Z][a-zA-Z0-9+.-]*://", "").equalsIgnoreCase(host.strip());
    }

    /** Decodes percent escapes in a path or one of its folders, where a plus sign stays a plus sign. */
    public static String decodePath(String p) {
        try {
            return URLDecoder.decode(p.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new HttpException(400, "bad path encoding");
        }
    }

    public static Map<String, List<String>> parseQuery(String q) {
        Map<String, List<String>> m = new LinkedHashMap<>();
        for (String part : q.split("&")) {
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            try {
                String k = URLDecoder.decode(eq < 0 ? part : part.substring(0, eq), StandardCharsets.UTF_8);
                String v = eq < 0 ? "" : URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
                m.computeIfAbsent(k, x -> new ArrayList<>()).add(v);
            } catch (IllegalArgumentException e) {
                throw new HttpException(400, "bad query encoding");
            }
        }
        return m;
    }

    /** Every request header, with lowercase names. */
    public Map<String, String> headers() {
        return java.util.Collections.unmodifiableMap(headers);
    }

    public String header(String name) {
        return headers.get(name.toLowerCase(Locale.ROOT));
    }

    public String query(String name) {
        List<String> v = query.get(name);
        return v == null ? null : v.getFirst();
    }

    public String query(String name, String def) {
        String v = query(name);
        return v == null ? def : v;
    }

    /** Returns the first query value matching any of the names, ignoring case. */
    public String queryAny(String... names) {
        for (String n : names) {
            for (Map.Entry<String, List<String>> e : query.entrySet()) {
                if (e.getKey().equalsIgnoreCase(n)) {
                    return e.getValue().getFirst();
                }
            }
        }
        return null;
    }

    public String param(String name) {
        return params.get(name);
    }

    public String contentType() {
        String ct = header("content-type");
        return ct == null ? "" : ct;
    }

    /** Streams the body without buffering it. */
    public InputStream bodyStream() {
        if (bodyRead) {
            throw new IllegalStateException("body already read");
        }
        bodyRead = true;
        return body;
    }

    public byte[] body() throws IOException {
        return body(maxBody);
    }

    public byte[] body(long limit) throws IOException {
        if (contentLength > limit) {
            throw new HttpException(413, "request body too large");
        }
        InputStream in = bodyStream();
        MemoryBudget.Room memory = memory();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[COPY_BUFFER_BYTES];
        long total = 0;
        long expected = MemoryBudget.SMALL_BYTES;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > limit) {
                throw new HttpException(413, "request body too large");
            }
            if (total > expected) {
                expected = Math.min(contentLength > 0 ? contentLength : limit, total * 2);
                memory.resize(expected * BODY_COPIES);
            }
            o.write(buf, 0, n);
        }
        byte[] body = o.toByteArray();
        long parsed = ParsedSize.of(body);
        if (parsed > MemoryBudget.SMALL_BYTES) {
            memory.resize((total > MemoryBudget.SMALL_BYTES ? total * BODY_COPIES : 0) + parsed);
        }
        return body;
    }

    /** Copies the body into a file, so that a slow or large upload holds no memory. */
    public void saveBody(Path to, long limit) throws IOException {
        if (contentLength > limit) {
            throw new HttpException(413, "the upload is larger than the limit");
        }
        try (InputStream in = bodyStream(); OutputStream out = Files.newOutputStream(to)) {
            byte[] buffer = new byte[COPY_BUFFER_BYTES];
            long total = 0;
            for (int n; (n = in.read(buffer)) > 0; ) {
                total += n;
                if (total > limit) {
                    throw new HttpException(413, "the upload is larger than the limit");
                }
                out.write(buffer, 0, n);
            }
        }
    }

    /** Memory for something large that this request needs, which is given back once it is answered. */
    public MemoryBudget.Room memory() {
        return orBusy(room.part());
    }

    /** Answers that the server is busy when there is no memory left. */
    public static MemoryBudget.Room orBusy(MemoryBudget.Room room) {
        return new MemoryBudget.Room() {
            @Override
            public void resize(long bytes) throws IOException {
                try {
                    room.resize(bytes);
                } catch (MemoryBudget.ShortException e) {
                    throw new HttpException(503, e.getMessage());
                }
            }

            @Override
            public MemoryBudget.Room part() {
                return orBusy(room.part());
            }
        };
    }

    /** Tells the server that this request comes from somebody it knows. */
    public void signedIn() {
        onSignedIn.run();
    }

    public String bodyText() throws IOException {
        return new String(body(), StandardCharsets.UTF_8);
    }

    public long maxBody() {
        return maxBody;
    }

    /** Parses a urlencoded form body. */
    public Map<String, List<String>> form() throws IOException {
        return parseQuery(new String(body(1 << 20), StandardCharsets.UTF_8));
    }

    public Map<String, String> cookies() {
        Map<String, String> m = new HashMap<>();
        String h = header("cookie");
        if (h == null) {
            return m;
        }
        for (String part : h.split(";")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                m.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
            }
        }
        return m;
    }

    public boolean accepts(String type) {
        String a = header("accept");
        return a != null && a.toLowerCase(Locale.ROOT).contains(type);
    }
}
