package org.jtak.http2;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.GZIPInputStream;
import org.jtak.util.Failures;
import org.jtak.util.HeaderText;
import org.jtak.util.Interruptible;
import org.jtak.util.MemoryBudget;

/** gRPC calls over HTTP/2 streams, with messages passed as already encoded protobuf bytes. */
public final class Grpc {
    public static final int OK = 0;
    public static final int CANCELED = 1;
    public static final int UNKNOWN = 2;
    public static final int INVALID_ARGUMENT = 3;
    public static final int DEADLINE_EXCEEDED = 4;
    public static final int NOT_FOUND = 5;
    public static final int PERMISSION_DENIED = 7;
    public static final int RESOURCE_EXHAUSTED = 8;
    public static final int UNIMPLEMENTED = 12;
    public static final int INTERNAL = 13;
    public static final int UNAVAILABLE = 14;
    public static final int UNAUTHENTICATED = 16;

    private Grpc() {
    }

    /** A call that ended with a status other than OK. */
    public static final class Status extends IOException {
        public final int code;

        public Status(int code, String message) {
            super(message.isEmpty() ? "gRPC status " + code : message);
            this.code = code;
        }
    }

    static byte[] read(InputStream in, int max, String encoding, MemoryBudget.Room memory) throws IOException {
        try {
            memory.holdOne(0);
            return readMessage(in, max, encoding, memory);
        } catch (MemoryBudget.ShortException e) {
            throw new Status(RESOURCE_EXHAUSTED, e.getMessage());
        }
    }

    private static byte[] readMessage(InputStream in, int max, String encoding, MemoryBudget.Room memory) throws IOException {
        byte[] head = in.readNBytes(5);
        if (head.length == 0) {
            return null;
        }
        if (head.length < 5) {
            throw new EOFException("truncated gRPC message");
        }
        long n = ((head[1] & 0xffL) << 24) | ((head[2] & 0xff) << 16) | ((head[3] & 0xff) << 8) | (head[4] & 0xff);
        if (n > max) {
            throw new Status(RESOURCE_EXHAUSTED, "message of " + n + " bytes is over the limit");
        }
        byte[] body = memory.read(in, (int) n);
        if (body.length < n) {
            throw new EOFException("truncated gRPC message");
        }
        if (head[0] == 0) {
            return body;
        }
        if (!"gzip".equalsIgnoreCase(encoding)) {
            throw new Status(UNIMPLEMENTED, "compressed message with unsupported encoding " + encoding);
        }
        try (InputStream z = new GZIPInputStream(new ByteArrayInputStream(body))) {
            byte[] out = memory.read(z, max + 1);
            if (out.length > max) {
                throw new Status(RESOURCE_EXHAUSTED, "message is over the limit");
            }
            return out;
        }
    }

    static byte[] frame(byte[] msg) {
        byte[] out = new byte[msg.length + 5];
        out[1] = (byte) (msg.length >>> 24);
        out[2] = (byte) (msg.length >>> 16);
        out[3] = (byte) (msg.length >>> 8);
        out[4] = (byte) msg.length;
        System.arraycopy(msg, 0, out, 5, msg.length);
        return out;
    }

    private static Status statusOf(List<Hpack.Field> h) {
        String v = Http2.header(h, "grpc-status");
        if (v == null) {
            return null;
        }
        int code;
        try {
            code = Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            code = UNKNOWN;
        }
        String m = Http2.header(h, "grpc-message");
        try {
            m = m == null ? "" : URLDecoder.decode(m.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            // Keeps the message as sent when it is not valid percent encoding.
        }
        return new Status(code, m);
    }

    /** The server side of one call. */
    public static final class ServerCall implements AutoCloseable {
        private final Http2.Stream stream;
        private final MemoryBudget.Holding memory;
        private final int max;
        private final String encoding;
        private boolean started;
        private boolean finished;

        public ServerCall(Http2.Stream stream, int max) {
            this.stream = stream;
            this.max = max;
            this.encoding = Http2.header(stream.requestHeaders(), "grpc-encoding");
            this.memory = MemoryBudget.SERVER.holdingOfStranger(() -> stream.reset(Http2.CANCEL));
        }

        /** Lets the call and its connection use all of the memory for requests, because the client has signed in. */
        public void signedIn() {
            memory.signedIn();
            stream.signedIn();
        }

        /** Gives back the memory of the last message. */
        @Override
        public void close() {
            memory.close();
        }

        public String path() {
            return Http2.header(stream.requestHeaders(), ":path");
        }

        public String header(String name) {
            return Http2.header(stream.requestHeaders(), name);
        }

        /** The next message from the client, or null once it has finished sending. */
        public byte[] recv() throws IOException {
            return read(stream.input(), max, encoding, memory);
        }

        /** Treats the client as having finished sending, so that whoever waits for its next message goes on. */
        public void stopReceiving() {
            stream.endRemote();
        }

        public synchronized void send(byte[] msg) throws IOException {
            start();
            byte[] f = frame(msg);
            stream.sendData(f, 0, f.length, false);
        }

        private void start() throws IOException {
            if (!started) {
                started = true;
                stream.sendHeaders(Http2.fields(":status", "200", "content-type", "application/grpc+proto"), false);
            }
        }

        /** Ends the call with this status. */
        public synchronized void finish(int code, String message) {
            if (finished) {
                return;
            }
            finished = true;
            close();
            List<Hpack.Field> t = new ArrayList<>();
            if (!started) {
                t.addAll(Http2.fields(":status", "200", "content-type", "application/grpc+proto"));
                started = true;
            }
            t.add(new Hpack.Field("grpc-status", Integer.toString(code)));
            if (message != null && !message.isEmpty()) {
                t.add(new Hpack.Field("grpc-message", HeaderText.encode(message, "")));
            }
            try {
                stream.sendHeaders(t, true);
            } catch (IOException e) {
                stream.reset(Http2.CANCEL);
            }
        }

        public void finish(IOException e) {
            if (e instanceof Status s) {
                finish(s.code, s.getMessage());
            } else {
                finish(UNKNOWN, Failures.reason(e));
            }
        }

        /** Completes when the client cancels the call or the connection ends. */
        public CompletableFuture<Void> canceled() {
            return stream.ended();
        }
    }

    /** The client side of one call. */
    public static final class ClientCall implements AutoCloseable {
        private final Http2.Stream stream;
        private final int max;
        private final MemoryBudget.Holding memory;
        private String encoding;
        private boolean checked;

        private ClientCall(Http2.Stream stream, int max) {
            this.stream = stream;
            this.max = max;
            this.memory = MemoryBudget.SERVER.holding(() -> stream.reset(Http2.CANCEL));
        }

        /** Starts a call to a method path such as /package.Service/Method. */
        public static ClientCall open(
                Http2 conn, String authority, String path, List<Hpack.Field> extra, int max)
                throws IOException {
            List<Hpack.Field> h = Http2.fields(":method", "POST", ":scheme", "https", ":path", path, ":authority", authority,
                    "content-type", "application/grpc+proto", "te", "trailers", "grpc-accept-encoding", "gzip",
                    "user-agent", "grpc-java-jtak/1.0");
            h.addAll(extra);
            return new ClientCall(conn.open(h, false), max);
        }

        public void send(byte[] msg) throws IOException {
            byte[] f = frame(msg);
            stream.sendData(f, 0, f.length, false);
        }

        public void closeSend() throws IOException {
            stream.sendData(new byte[0], 0, 0, true);
        }

        /** The next message from the server, or null when the call ended with OK. */
        public byte[] recv() throws IOException {
            if (!checked) {
                List<Hpack.Field> h = stream.responseHeaders();
                checked = true;
                String st = Http2.header(h, ":status");
                if (st != null && !st.equals("200")) {
                    throw new Status(UNKNOWN, "the server answered with HTTP " + st);
                }
                Status s = statusOf(h);
                if (s != null && s.code != OK) {
                    throw s;
                }
                encoding = Http2.header(h, "grpc-encoding");
            }
            byte[] m = read(stream.input(), max, encoding, memory);
            if (m != null) {
                return m;
            }
            Status s = statusOf(stream.trailers());
            if (s == null) {
                s = statusOf(stream.responseHeaders());
            }
            if (s == null) {
                throw new Status(UNKNOWN, "the call ended without a status");
            }
            if (s.code != OK) {
                throw s;
            }
            return null;
        }

        @Override
        public void close() {
            stream.reset(Http2.CANCEL);
            memory.close();
        }
    }

    /** Makes one request and returns the single response, canceling it after the timeout. */
    public static byte[] unary(
            Http2 conn,
            String authority,
            String path,
            List<Hpack.Field> extra,
            byte[] req,
            int max,
            long seconds)
            throws IOException {
        return call(conn, authority, path, extra, req, max, seconds, true);
    }

    // Makes one request and returns its first response without waiting for the call to end, then cancels the call.
    public static byte[] firstResponse(
            Http2 conn,
            String authority,
            String path,
            List<Hpack.Field> extra,
            byte[] req,
            int max,
            long seconds)
            throws IOException {
        return call(conn, authority, path, extra, req, max, seconds, false);
    }

    private static byte[] call(
            Http2 conn,
            String authority,
            String path,
            List<Hpack.Field> extra,
            byte[] req,
            int max,
            long seconds,
            boolean untilEnd)
            throws IOException {
        ClientCall c = ClientCall.open(conn, authority, path, extra, max);
        CompletableFuture<byte[]> f = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                c.send(req);
                c.closeSend();
                byte[] m = c.recv();
                if (m == null) {
                    throw new Status(INTERNAL, "the call ended without a response");
                }
                if (untilEnd) {
                    while (c.recv() != null) {
                        continue;
                    }
                } else {
                    c.close();
                }
                f.complete(m);
            } catch (IOException | RuntimeException e) {
                f.completeExceptionally(e);
            }
        });
        try {
            return Interruptible.answer(f, seconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            c.close();
            throw new Status(DEADLINE_EXCEEDED, path + " timed out");
        } catch (IOException e) {
            c.close();
            throw e;
        }
    }
}
