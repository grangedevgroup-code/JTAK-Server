package org.jtak.http;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/** HTTP/1.1 server with keep-alive, chunked bodies and protocol upgrades, one virtual thread per connection. */
public final class HttpServer implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(HttpServer.class.getName());
    private static final int MAX_LINE_BYTES = 16 * 1024;
    private static final int MAX_HEADERS = 100;
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int COPY_BUFFER_BYTES = 8192;
    private static final int HEADER_START_CHARS = 256;
    // After an early reply, the rest of the request is read and dropped for this long so the client sees the reply.
    private static final int DRAIN_TIMEOUT_MS = 2000;
    private static final int IDLE_TIMEOUT_MS = 60_000;
    private static final ThreadLocal<Socket> CURRENT = new ThreadLocal<>();

    /** How a listener treats client certificates. */
    public enum ClientAuth { NONE, WANT, NEED }

    private final ServerSocket server;
    private final Function<Request, Response> handler;
    private final LongSupplier maxBody;
    private final boolean secure;
    private final org.jtak.net.ConnectionGuard guard;
    private volatile boolean running = true;

    private HttpServer(ServerSocket server, Function<Request, Response> handler, LongSupplier maxBody,
                       boolean secure, org.jtak.net.ConnectionGuard guard) {
        this.server = server;
        this.guard = guard;
        this.handler = handler;
        this.maxBody = maxBody;
        this.secure = secure;
    }

    public static HttpServer plain(String bind, int port, Function<Request, Response> handler, LongSupplier maxBody,
                                   org.jtak.net.ConnectionGuard guard) throws IOException {
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        org.jtak.net.Ports.bind(s, new InetSocketAddress(bind, port), org.jtak.net.Ports.BACKLOG, "HTTP");
        return new HttpServer(s, handler, maxBody, false, guard);
    }

    public static HttpServer tls(String bind, int port, SSLContext ctx, ClientAuth auth,
                                 Function<Request, Response> handler, LongSupplier maxBody,
                                 org.jtak.net.ConnectionGuard guard) throws IOException {
        SSLServerSocket s = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket();
        s.setReuseAddress(true);
        s.setEnabledProtocols(org.jtak.net.Tls.PROTOCOLS);
        if (auth == ClientAuth.NEED) {
            s.setNeedClientAuth(true);
        } else if (auth == ClientAuth.WANT) {
            s.setWantClientAuth(true);
        }
        org.jtak.net.Ports.bind(s, new InetSocketAddress(bind, port), org.jtak.net.Ports.BACKLOG, "HTTPS");
        return new HttpServer(s, handler, maxBody, true, guard);
    }

    public int port() {
        return server.getLocalPort();
    }

    public void start() {
        Thread.ofVirtual().name("http-accept-" + port()).start(
                () -> guard.accept(server, "HTTP port " + port(), Thread.ofVirtual().name("http-conn"), this::serve));
    }

    private void serve(Socket s) {
        CURRENT.set(s);
        try (s) {
            s.setSoTimeout(IDLE_TIMEOUT_MS);
            s.setTcpNoDelay(true);
            X509Certificate cert = null;
            if (s instanceof SSLSocket ssl) {
                ssl.startHandshake();
                try {
                    Certificate[] chain = ssl.getSession().getPeerCertificates();
                    if (chain.length > 0 && chain[0] instanceof X509Certificate x) {
                        cert = x;
                    }
                } catch (SSLPeerUnverifiedException e) {
                    cert = null;
                }
            }
            InputStream in = new BufferedInputStream(s.getInputStream(), 16 * 1024);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 32 * 1024);
            String remote = s.getInetAddress().getHostAddress();
            while (running) {
                if (!handleOne(s, in, out, remote, cert)) {
                    lingerClose(s, in, out);
                    return;
                }
                guard.expect(s);
            }
        } catch (SocketTimeoutException | EOFException e) {
            LOG.log(Level.FINEST, "HTTP connection closed", e);
        } catch (IOException e) {
            LOG.log(Level.FINE, "HTTP connection failed", e);
        }
    }

    /** Sends the buffered reply, then drains the request briefly so the client sees the reply and not a reset. */
    private static void lingerClose(Socket s, InputStream in, OutputStream out) {
        if (s instanceof SSLSocket) {
            return;
        }
        try {
            out.flush();
            s.shutdownOutput();
            s.setSoTimeout(DRAIN_TIMEOUT_MS);
            byte[] buf = new byte[COPY_BUFFER_BYTES];
            long left = 1 << 20;
            int n;
            while (left > 0 && (n = in.read(buf)) > 0) {
                left -= n;
            }
        } catch (IOException e) {
            LOG.log(Level.FINEST, "HTTP linger ended", e);
        }
    }

    /** Reads one request and writes its response, returning whether the connection stays open. */
    private boolean handleOne(Socket s, InputStream in, OutputStream out, String remote, X509Certificate cert)
            throws IOException {
        int localPort = s.getLocalPort();
        String line = readLine(in, true);
        if (line == null) {
            return false;
        }
        while (line.isEmpty()) {
            line = readLine(in, true);
            if (line == null) {
                return false;
            }
        }
        String[] parts = line.split(" ");
        if (parts.length != 3 || !parts[2].startsWith("HTTP/1.")) {
            writeSimple(out, 400, "bad request line");
            return false;
        }
        String method = parts[0];
        String target = parts[1];
        boolean http10 = parts[2].equals("HTTP/1.0");
        Map<String, String> headers = new HashMap<>();
        int total = 0;
        while (true) {
            String h = readLine(in, false);
            if (h == null) {
                return false;
            }
            if (h.isEmpty()) {
                break;
            }
            total += h.length();
            if (headers.size() >= MAX_HEADERS || total > MAX_HEADER_BYTES) {
                writeSimple(out, 431, "headers too large");
                return false;
            }
            int c = h.indexOf(':');
            if (c <= 0 || hasSpace(h.substring(0, c))) {
                writeSimple(out, 400, "bad header");
                return false;
            }
            String k = h.substring(0, c).toLowerCase(Locale.ROOT);
            String v = h.substring(c + 1).trim();
            headers.merge(k, v, (a, b) -> k.equals("cookie") ? a + "; " + b : a + ", " + b);
        }
        guard.ready(s);
        if (!target.startsWith("/")) {
            writeSimple(out, 400, "bad request target");
            return false;
        }
        String te = headers.get("transfer-encoding");
        String cl = headers.get("content-length");
        InputStream body;
        long length;
        if (te != null) {
            if (!te.equalsIgnoreCase("chunked") || cl != null) {
                writeSimple(out, 400, "unsupported transfer encoding");
                return false;
            }
            body = new ChunkedInputStream(in);
            length = -1;
        } else if (cl != null) {
            length = contentLength(cl);
            if (length < 0) {
                writeSimple(out, 400, "bad content length");
                return false;
            }
            body = new FixedInputStream(in, length);
        } else {
            length = 0;
            body = InputStream.nullInputStream();
        }
        if ("100-continue".equalsIgnoreCase(headers.get("expect"))) {
            if (length > maxBody.getAsLong()) {
                writeSimple(out, 413, "request body too large");
                return false;
            }
            out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }
        String conn = headers.getOrDefault("connection", "").toLowerCase(Locale.ROOT);
        boolean keepAlive = http10 ? conn.contains("keep-alive") : !conn.contains("close");
        Response resp;
        Request req;
        try {
            req = new Request(method, target, headers, remote, cert, localPort, secure, body, length,
                    maxBody.getAsLong());
            resp = handler.apply(req);
        } catch (HttpException e) {
            resp = Response.text(e.status, e.getMessage());
            req = null;
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "handler failed for " + method + " " + target, e);
            resp = Response.text(500, "internal server error");
            req = null;
        }
        if (resp == null) {
            resp = Response.text(404, "not found");
        }
        boolean drained = drain(body);
        if (!drained) {
            keepAlive = false;
        }
        writeResponse(out, method, resp, keepAlive);
        if (resp.upgrade != null && resp.status == 101) {
            out.flush();
            Socket sock = CURRENT.get();
            if (sock != null) {
                sock.setSoTimeout(0);
            }
            resp.upgrade.run(in, out);
            return false;
        }
        return keepAlive && req != null;
    }

    private static boolean hasSpace(String headerName) {
        return headerName.chars().anyMatch(ch -> ch <= ' ');
    }

    /** The number of bytes a Content-Length header gives, or -1 when it is not a plain number. */
    private static long contentLength(String header) {
        if (header.isEmpty() || !header.chars().allMatch(ch -> ch >= '0' && ch <= '9')) {
            return -1;
        }
        try {
            return Long.parseLong(header);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean drain(InputStream body) {
        try {
            byte[] buf = new byte[COPY_BUFFER_BYTES];
            long total = 0;
            int n;
            while ((n = body.read(buf)) > 0) {
                total += n;
                if (total > 1 << 20) {
                    return false;
                }
            }
            return true;
        } catch (IOException | RuntimeException e) {
            // The connection is closed when the rest of the request cannot be read.
            return false;
        }
    }

    private static final DateTimeFormatter DATE = DateTimeFormatter.RFC_1123_DATE_TIME;

    private void writeResponse(OutputStream out, String method, Response r, boolean keepAlive) throws IOException {
        StringBuilder h = new StringBuilder(HEADER_START_CHARS);
        h.append("HTTP/1.1 ").append(r.status).append(' ').append(reason(r.status)).append("\r\n");
        h.append("Date: ").append(DATE.format(ZonedDateTime.now(ZoneOffset.UTC))).append("\r\n");
        h.append("Server: JTAK\r\n");
        boolean noBody = method.equals("HEAD") || r.status == 204 || r.status == 304 || r.status == 101
                || r.status < 200;
        long len = r.length();
        boolean chunked = len < 0 && !noBody;
        for (Map.Entry<String, String> e : r.headers.entrySet()) {
            String v = e.getValue().replace("\r", "").replace("\n", "");
            h.append(e.getKey()).append(": ").append(v).append("\r\n");
        }
        for (String c : r.cookies) {
            h.append("Set-Cookie: ").append(c.replace("\r", "").replace("\n", "")).append("\r\n");
        }
        if (!r.headers.containsKey("X-Content-Type-Options")) {
            h.append("X-Content-Type-Options: nosniff\r\n");
        }
        if (r.status != 101) {
            if (chunked) {
                h.append("Transfer-Encoding: chunked\r\n");
            } else if (len >= 0 && !(r.status == 204 || r.status == 304 || r.status < 200)) {
                h.append("Content-Length: ").append(len).append("\r\n");
            }
            h.append(keepAlive ? "Connection: keep-alive\r\n" : "Connection: close\r\n");
        }
        h.append("\r\n");
        out.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!noBody) {
            if (r.writer != null) {
                ChunkedOutputStream co = new ChunkedOutputStream(out);
                r.writer.write(co);
                co.finish();
            } else if (r.file != null) {
                try (InputStream fin = Files.newInputStream(r.file)) {
                    if (r.fileOffset > 0) {
                        fin.skipNBytes(r.fileOffset);
                    }
                    if (r.fileLength >= 0) {
                        long left = r.fileLength;
                        byte[] buf = new byte[64 * 1024];
                        while (left > 0) {
                            int n = fin.read(buf, 0, (int) Math.min(buf.length, left));
                            if (n < 0) {
                                break;
                            }
                            out.write(buf, 0, n);
                            left -= n;
                        }
                    } else {
                        fin.transferTo(out);
                    }
                }
            } else {
                out.write(r.body);
            }
        }
        out.flush();
    }

    private static void writeSimple(OutputStream out, int status, String msg) throws IOException {
        byte[] b = msg.getBytes(StandardCharsets.UTF_8);
        String h = "HTTP/1.1 " + status + " " + reason(status) + "\r\nContent-Type: text/plain\r\nContent-Length: "
                + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    static String readLine(InputStream in, boolean allowEof) throws IOException {
        StringBuilder b = new StringBuilder(64);
        while (true) {
            int c = in.read();
            if (c < 0) {
                if (b.isEmpty() && allowEof) {
                    return null;
                }
                throw new EOFException("connection closed mid-line");
            }
            if (c == '\n') {
                int n = b.length();
                if (n > 0 && b.charAt(n - 1) == '\r') {
                    b.setLength(n - 1);
                }
                return b.toString();
            }
            if (b.length() >= MAX_LINE_BYTES) {
                throw new IOException("line too long");
            }
            b.append((char) c);
        }
    }

    public static String reason(int status) {
        return switch (status) {
            case 100 -> "Continue";
            case 101 -> "Switching Protocols";
            case 200 -> "OK";
            case 201 -> "Created";
            case 202 -> "Accepted";
            case 204 -> "No Content";
            case 206 -> "Partial Content";
            case 301 -> "Moved Permanently";
            case 302 -> "Found";
            case 304 -> "Not Modified";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 409 -> "Conflict";
            case 410 -> "Gone";
            case 413 -> "Payload Too Large";
            case 415 -> "Unsupported Media Type";
            case 429 -> "Too Many Requests";
            case 431 -> "Request Header Fields Too Large";
            case 500 -> "Internal Server Error";
            case 501 -> "Not Implemented";
            case 503 -> "Service Unavailable";
            default -> "Status";
        };
    }

    @Override
    public void close() throws IOException {
        running = false;
        guard.stop(server);
    }

    /** Reads exactly the declared content length. */
    static final class FixedInputStream extends InputStream {
        private final InputStream in;
        private long left;

        FixedInputStream(InputStream in, long len) {
            this.in = in;
            this.left = len;
        }

        @Override
        public int read() throws IOException {
            if (left <= 0) {
                return -1;
            }
            int c = in.read();
            if (c < 0) {
                throw new EOFException("body ended early");
            }
            left--;
            return c;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) {
                return -1;
            }
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) {
                throw new EOFException("body ended early");
            }
            left -= n;
            return n;
        }
    }

    /** Decodes a chunked request body. */
    static final class ChunkedInputStream extends InputStream {
        private final InputStream in;
        private long left;
        private boolean done;

        ChunkedInputStream(InputStream in) {
            this.in = in;
        }

        private boolean next() throws IOException {
            if (done) {
                return false;
            }
            if (left == 0) {
                String line = readLine(in, false);
                int semi = line.indexOf(';');
                String hex = (semi < 0 ? line : line.substring(0, semi)).trim();
                try {
                    left = Long.parseLong(hex, 16);
                } catch (NumberFormatException e) {
                    throw new IOException("bad chunk size");
                }
                if (left < 0) {
                    throw new IOException("bad chunk size");
                }
                if (left == 0) {
                    String t;
                    int trailers = 0;
                    do {
                        t = readLine(in, false);
                        if (++trailers > MAX_HEADERS) {
                            throw new IOException("too many trailers");
                        }
                    } while (!t.isEmpty());
                    done = true;
                    return false;
                }
            }
            return true;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n <= 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (!next()) {
                return -1;
            }
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) {
                throw new EOFException("chunk ended early");
            }
            left -= n;
            if (left == 0) {
                String crlf = readLine(in, false);
                if (!crlf.isEmpty()) {
                    throw new IOException("bad chunk terminator");
                }
            }
            return n;
        }
    }

    /** Encodes a streamed response body as chunks. */
    static final class ChunkedOutputStream extends OutputStream {
        private final OutputStream out;

        ChunkedOutputStream(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return;
            }
            out.write((Integer.toHexString(len) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(b, off, len);
            out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        void finish() throws IOException {
            out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        }

        @Override
        public void close() {
        }
    }
}
