package org.jtak.http;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.cert.X509Certificate;
import java.time.Duration;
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

import org.jtak.net.ConnectionGuard;
import org.jtak.net.ConnectionThreads;
import org.jtak.util.Closing;
import org.jtak.util.MemoryBudget;

/** HTTP/1.1 server with keep-alive, chunked bodies and protocol upgrades, one virtual thread per connection. */
public final class HttpServer implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(HttpServer.class.getName());
    private static final int MAX_LINE_BYTES = 16 * 1024;
    private static final int MAX_HEADERS = 100;
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int COPY_BUFFER_BYTES = 8192;
    // Answers up to this size are sent even when the memory for requests is used up.
    private static final int SMALL_ANSWER_BYTES = 64 * 1024;
    private static final int HEADER_START_CHARS = 256;
    // After an early reply, the rest of the request is read and dropped for this long so the client sees the reply.
    private static final int DRAIN_TIMEOUT_MS = 2000;
    private static final Duration DRAIN_LIMIT = Duration.ofSeconds(10);
    private static final int IDLE_TIMEOUT_MS = 60_000;

    /** How a listener treats client certificates. */
    public enum ClientAuth { NONE, WANT, NEED }

    private final ServerSocket server;
    private final Function<Request, Response> handler;
    private final LongSupplier maxBody;
    private final boolean secure;
    private final ConnectionGuard guard;
    private volatile boolean running = true;

    private HttpServer(ServerSocket server, Function<Request, Response> handler, LongSupplier maxBody,
                       boolean secure, ConnectionGuard guard) {
        this.server = server;
        this.guard = guard;
        this.handler = handler;
        this.maxBody = maxBody;
        this.secure = secure;
    }

    public static HttpServer plain(String bind, int port, Function<Request, Response> handler, LongSupplier maxBody,
                                   ConnectionGuard guard) throws IOException {
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        org.jtak.net.Ports.bind(s, new InetSocketAddress(bind, port), org.jtak.net.Ports.BACKLOG, "HTTP");
        return new HttpServer(s, handler, maxBody, false, guard);
    }

    public static HttpServer tls(String bind, int port, SSLContext ctx, ClientAuth auth,
                                 Function<Request, Response> handler, LongSupplier maxBody,
                                 ConnectionGuard guard) throws IOException {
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
                () -> guard.accept(server, "HTTP port " + port(), ConnectionThreads.named("http-conn"), this::serve));
    }

    private void serve(Socket s) {
        try (MemoryBudget.Holding memory = MemoryBudget.SERVER.holdingOfStranger(() -> cutOff(s))) {
            s.setSoTimeout(IDLE_TIMEOUT_MS);
            s.setTcpNoDelay(true);
            X509Certificate cert = null;
            if (s instanceof SSLSocket ssl) {
                ssl.startHandshake();
                try {
                    cert = (X509Certificate) ssl.getSession().getPeerCertificates()[0];
                } catch (SSLPeerUnverifiedException e) {
                    cert = null;
                }
            }
            InputStream in = new BufferedInputStream(s.getInputStream(), ConnectionGuard.BUFFER_BYTES);
            OutputStream out = new BufferedOutputStream(guard.limited(s, s.getOutputStream()), ConnectionGuard.BUFFER_BYTES);
            String remote = s.getInetAddress().getHostAddress();
            while (running) {
                if (!handleOne(s, in, out, remote, cert, memory)) {
                    lingerClose(s, in, out, DRAIN_LIMIT);
                    return;
                }
                guard.expect(s);
            }
        } catch (SocketTimeoutException | EOFException e) {
            LOG.log(Level.FINEST, "HTTP connection closed", e);
        } catch (IOException e) {
            LOG.log(Level.FINE, "HTTP connection failed", e);
        } finally {
            Closing.quietly(s);
        }
    }

    private static void writeBody(Response r, HeadedStream out, boolean chunked, long length) throws IOException {
        if (chunked) {
            ChunkedOutputStream chunks = new ChunkedOutputStream(out);
            r.writer.write(chunks);
            chunks.finish();
        } else {
            Response.CountingStream sent = new Response.CountingStream(out);
            r.writer.write(sent);
            if (length >= 0 && sent.bytes != length) {
                throw new EOFException("the content changed while it was sent");
            }
        }
        out.begin();
        out.flush();
    }

    /** Sends the head of an answer with the first bytes of the body, so that an early refusal can still be answered. */
    private static final class HeadedStream extends FilterOutputStream {
        private byte[] head;

        HeadedStream(byte[] head, OutputStream out) {
            super(out);
            this.head = head;
        }

        boolean hasBegun() {
            return head == null;
        }

        void begin() throws IOException {
            if (head != null) {
                byte[] first = head;
                head = null;
                out.write(first);
            }
        }

        @Override
        public void write(int b) throws IOException {
            begin();
            out.write(b);
        }

        @Override
        public void write(byte[] b, int offset, int length) throws IOException {
            begin();
            out.write(b, offset, length);
        }

        @Override
        public void flush() throws IOException {
            begin();
            out.flush();
        }
    }

    private static void cutOff(Socket s) {
        LOG.warning("closing a web connection because it needs too long for a large request while memory is short: " + s.getRemoteSocketAddress());
        Closing.quietly(s);
    }

    /** Sends the buffered reply, then drains the request briefly so the client sees the reply and not a reset. */
    static void lingerClose(Socket s, InputStream in, OutputStream out, Duration limit) {
        if (s instanceof SSLSocket) {
            return;
        }
        try {
            out.flush();
            s.shutdownOutput();
            s.setSoTimeout(DRAIN_TIMEOUT_MS);
            passOver(in, 1 << 20, limit);
        } catch (IOException e) {
            LOG.log(Level.FINEST, "HTTP linger ended", e);
        }
    }

    private static void passOver(InputStream in, long most, Duration limit) throws IOException {
        byte[] buf = new byte[COPY_BUFFER_BYTES];
        long left = most;
        long end = System.nanoTime() + limit.toNanos();
        int n;
        while (left > 0 && end - System.nanoTime() > 0 && (n = in.read(buf)) > 0) {
            left -= n;
        }
    }

    /** Reads the rest of what was refused already, because closing sooner would take the reason from a client that still sends. */
    private static void passOverRest(Socket s, InputStream rest) {
        try {
            s.setSoTimeout(DRAIN_TIMEOUT_MS);
            passOver(rest, Long.MAX_VALUE, DRAIN_LIMIT);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.FINEST, "a refused client stopped sending", e);
        }
    }

    /** Reads one request and writes its response, returning whether the connection stays open. */
    private boolean handleOne(Socket s, InputStream in, OutputStream out, String remote, X509Certificate cert, MemoryBudget.Holding memory)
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
        guard.heardFrom(s);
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
                    maxBody.getAsLong(), memory);
            req.onSignedIn = () -> {
                guard.signedIn(s);
                memory.signedIn();
            };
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
        if (resp.body.length > SMALL_ANSWER_BYTES && !memory.tryResize(resp.body.length)) {
            resp = Response.text(503, "the server has no memory left for this answer; try again later or give the server more memory");
        }
        boolean mayChunk = !http10;
        keepAlive &= mayChunk || resp.writer == null;
        writeResponse(out, method, resp, keepAlive, mayChunk);
        memory.resize(0);
        if (resp.upgrade != null) {
            out.flush();
            s.setSoTimeout(0);
            try {
                resp.upgrade.run(s, in, out);
            } catch (IOException e) {
                LOG.log(Level.FINEST, "a WebSocket ended early", e);
                passOverRest(s, in);
            }
            return false;
        }
        if (!drained) {
            out.flush();
            passOverRest(s, body);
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

    private void writeResponse(OutputStream out, String method, Response r, boolean keepAlive, boolean mayChunk) throws IOException {
        StringBuilder h = new StringBuilder(HEADER_START_CHARS);
        h.append("HTTP/1.1 ").append(r.status).append(' ').append(reason(r.status)).append("\r\n");
        h.append("Date: ").append(DATE.format(ZonedDateTime.now(ZoneOffset.UTC))).append("\r\n");
        h.append("Server: JTAK\r\n");
        boolean isBodiless = r.status == 101 || r.status == 204 || r.status == 304;
        boolean noBody = isBodiless || method.equals("HEAD");
        long len = r.length();
        boolean chunked = len < 0 && !noBody && mayChunk;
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
            } else if (len >= 0 && !isBodiless) {
                h.append("Content-Length: ").append(len).append("\r\n");
            }
            h.append(keepAlive ? "Connection: keep-alive\r\n" : "Connection: close\r\n");
        }
        h.append("\r\n");
        byte[] head = h.toString().getBytes(StandardCharsets.ISO_8859_1);
        if (r.writer != null && !noBody) {
            HeadedStream headed = new HeadedStream(head, out);
            try {
                writeBody(r, headed, chunked, len);
            } catch (HttpException | UncheckedIOException e) {
                LOG.warning("could not finish an answer: " + e.getMessage());
                if (headed.hasBegun()) {
                    throw new IOException(e.getMessage(), e);
                }
                writeResponse(out, method, Response.text(e instanceof HttpException refused ? refused.status : 500, e.getMessage()), keepAlive, mayChunk);
            }
            return;
        }
        out.write(head);
        if (!noBody) {
            if (r.file != null) {
                try (InputStream fin = Files.newInputStream(r.file)) {
                    if (r.fileOffset > 0) {
                        fin.skipNBytes(r.fileOffset);
                    }
                    byte[] buf = new byte[COPY_BUFFER_BYTES];
                    long left = len;
                    while (left > 0) {
                        int n = fin.read(buf, 0, (int) Math.min(buf.length, left));
                        if (n < 0) {
                            throw new EOFException("the file became shorter while it was sent");
                        }
                        out.write(buf, 0, n);
                        left -= n;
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
