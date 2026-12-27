package org.jtak.http2;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jtak.net.ConnectionGuard;
import org.jtak.util.Closing;
import org.jtak.util.Interruptible;
import org.jtak.util.MemoryBudget;

/** One HTTP/2 connection from RFC 9113, as the server or the client, over an already secured socket. */
public final class Http2 implements AutoCloseable {
    // HTTP/2 defaults for the header table and flow-control window, and the allowed range for frame sizes.
    private static final int DEFAULT_HEADER_TABLE_BYTES = 4096;
    private static final int DEFAULT_WINDOW_BYTES = 65535;
    private static final int MIN_FRAME_SIZE_BYTES = 1 << 14;
    private static final int MAX_FRAME_SIZE_BYTES = (1 << 24) - 1;
    private static final int SETTINGS_INITIAL_WINDOW_SIZE = 0x4;
    private static final int SETTINGS_MAX_FRAME_SIZE = 0x5;
    private static final Logger LOG = Logger.getLogger(Http2.class.getName());
    static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    static final int DATA = 0;
    static final int HEADERS = 1;
    static final int PRIORITY = 2;
    static final int RST_STREAM = 3;
    static final int SETTINGS = 4;
    static final int PUSH_PROMISE = 5;
    static final int PING = 6;
    static final int GOAWAY = 7;
    static final int WINDOW_UPDATE = 8;
    static final int CONTINUATION = 9;

    static final int END_STREAM = 0x1;
    static final int ACK = 0x1;
    static final int END_HEADERS = 0x4;
    static final int PADDED = 0x8;
    static final int PRIORITY_FLAG = 0x20;

    public static final int NO_ERROR = 0;
    public static final int PROTOCOL_ERROR = 1;
    public static final int INTERNAL_ERROR = 2;
    public static final int FLOW_CONTROL_ERROR = 3;
    public static final int STREAM_CLOSED = 5;
    public static final int FRAME_SIZE_ERROR = 6;
    public static final int REFUSED_STREAM = 7;
    public static final int CANCEL = 8;
    public static final int COMPRESSION_ERROR = 9;

    private static final int OUR_MAX_FRAME_BYTES = 1 << 20;
    private static final int RECV_WINDOW_BYTES = 16 << 20;
    private static final int MAX_HEADER_LIST_BYTES = 1 << 20;
    private static final int MAX_STREAMS = 256;
    private static final int CONTINUATION_READ_BYTES = 16 << 10;
    // Headers are in memory as received and as put together.
    private static final int COPIES_OF_A_BLOCK = 3;
    private static final int FIELD_BYTES = 128;
    // The calls of an ordinary partner stay open for days, so their headers must not count as something it holds for too long.
    private static final long ORDINARY_HEADER_BYTES = 64 << 10;
    // A header of four bytes becomes a field with two texts.
    private static final int MOST_BYTES_FOR_ONE = 40;
    private static final long MOST_BYTES_FOR_HEADERS = 6L * MAX_HEADER_LIST_BYTES;

    /** Runs each request stream a client opens on a server connection. */
    public interface Handler {
        void handle(Stream s) throws Exception;
    }

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private final boolean server;
    private final Handler handler;
    private final Hpack.Decoder decoder = new Hpack.Decoder(DEFAULT_HEADER_TABLE_BYTES, MAX_HEADER_LIST_BYTES);
    private final Map<Integer, Stream> streams = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();
    private final Object windowLock = new Object();
    private final CompletableFuture<Void> closedFuture = new CompletableFuture<>();
    private int peerMaxFrame = 16384;
    private long peerInitialWindow = 65535;
    private long connSendWindow = 65535;
    private final AtomicLong connRecvUnacked = new AtomicLong();
    private final AtomicLong connConsumed = new AtomicLong();
    private final MemoryBudget.Holding memory;
    private final MemoryBudget.Room frameMemory;
    private final MemoryBudget.Room openMemory;
    private final AtomicLong openHeaderBytes = new AtomicLong();
    private int nextStreamId = 1;
    private int lastPeerStream;
    private volatile boolean closed;
    // Set after a GOAWAY, when open streams finish and no new ones start.
    private volatile boolean draining;
    private final AtomicInteger runningHandlers = new AtomicInteger();
    private volatile String closeReason = "the connection closed";

    private Http2(Socket socket, boolean server, Handler handler) throws IOException {
        this.socket = socket;
        this.server = server;
        this.handler = handler;
        Runnable cutOff = () -> Closing.quietly(socket);
        this.memory = server ? MemoryBudget.SERVER.holdingOfStranger(cutOff) : MemoryBudget.SERVER.holding(cutOff);
        this.frameMemory = memory.part();
        this.openMemory = memory.part();
        socket.setTcpNoDelay(true);
        this.in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), ConnectionGuard.BUFFER_BYTES));
        this.out = new BufferedOutputStream(socket.getOutputStream(), ConnectionGuard.BUFFER_BYTES);
    }

    /** Serves a client on this socket until the connection ends, running the handler for each stream. */
    public static void serve(Socket socket, Handler handler) throws IOException {
        Http2 c = new Http2(socket, true, handler);
        byte[] pre = c.in.readNBytes(PREFACE.length);
        if (!Arrays.equals(pre, PREFACE)) {
            Closing.quietly(socket);
            throw new IOException("the client did not start HTTP/2");
        }
        c.sendSettings();
        IOException[] failed = new IOException[1];
        Thread reader = c.platformReader(() -> {
            try {
                c.readLoop();
            } catch (IOException e) {
                failed[0] = e;
            }
        });
        if (!Interruptible.finished(reader::join)) {
            Closing.quietly(socket);
            throw new IOException("interrupted");
        }
        if (failed[0] != null) {
            throw failed[0];
        }
    }

    /** Starts the read loop on a platform thread because sharing the virtual thread poller loses wakeups on Windows. */
    private Thread platformReader(Runnable r) {
        return Thread.ofPlatform().daemon().name("http2-read").start(r);
    }

    /** Starts a client connection and reads from it on a background thread. */
    public static Http2 client(Socket socket) throws IOException {
        Http2 c = new Http2(socket, false, null);
        c.writeLock.lock();
        try {
            c.out.write(PREFACE);
        } finally {
            c.writeLock.unlock();
        }
        c.sendSettings();
        c.platformReader(() -> {
            try {
                c.readLoop();
            } catch (IOException e) {
                LOG.log(Level.FINE, "HTTP/2 client connection ended", e);
            }
        });
        return c;
    }

    public boolean isClosed() {
        return closed || draining;
    }

    /** Completes when the connection has closed. */
    public CompletableFuture<Void> closedFuture() {
        return closedFuture;
    }

    /** Opens a request stream with these headers. */
    public Stream open(List<Hpack.Field> headers, boolean endStream) throws IOException {
        Stream s;
        writeLock.lock();
        try {
            if (isClosed()) {
                throw new IOException(closeReason);
            }
            int id = nextStreamId;
            nextStreamId += 2;
            s = new Stream(id);
            add(s);
            writeHeaders(id, headers, endStream);
            if (endStream) {
                s.localEnded = true;
            }
        } finally {
            writeLock.unlock();
        }
        return s;
    }

    // Keeps the first reason, because closing this side makes the reader fail too.
    private void endedBecause(String reason) {
        if (!closed) {
            closeReason = reason;
        }
    }

    /** Lists a stream, and ends it at once when the connection closed in the meantime, so that nobody waits for it. */
    void add(Stream s) {
        // Settings that arrive in between would otherwise not count for this stream.
        synchronized (windowLock) {
            s.sendWindow = peerInitialWindow;
            streams.put(s.id, s);
        }
        if (closed) {
            s.fail(new IOException(closeReason));
        }
    }

    private void sendSettings() throws IOException {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        setting(p, 0x2, 0);
        setting(p, 0x3, MAX_STREAMS);
        setting(p, 0x4, RECV_WINDOW_BYTES);
        setting(p, 0x5, OUR_MAX_FRAME_BYTES);
        setting(p, 0x6, MAX_HEADER_LIST_BYTES);
        writeLock.lock();
        try {
            frame(SETTINGS, 0, 0, p.toByteArray());
            frame(WINDOW_UPDATE, 0, 0, int31(RECV_WINDOW_BYTES - DEFAULT_WINDOW_BYTES));
            out.flush();
        } finally {
            writeLock.unlock();
        }
    }

    private static void setting(ByteArrayOutputStream p, int id, int v) {
        p.write(id >>> 8);
        p.write(id);
        p.write(v >>> 24);
        p.write(v >>> 16);
        p.write(v >>> 8);
        p.write(v);
    }

    private static byte[] int31(long v) {
        return new byte[] {(byte) ((v >>> 24) & 0x7f), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    /** Writes one frame; the caller holds the write lock. */
    private void frame(int type, int flags, int stream, byte[] payload) throws IOException {
        frame(type, flags, stream, payload, 0, payload.length);
    }

    private void frame(int type, int flags, int stream, byte[] payload, int off, int len) throws IOException {
        out.write(len >>> 16);
        out.write(len >>> 8);
        out.write(len);
        out.write(type);
        out.write(flags);
        out.write((stream >>> 24) & 0x7f);
        out.write(stream >>> 16);
        out.write(stream >>> 8);
        out.write(stream);
        out.write(payload, off, len);
    }

    private void writeHeaders(int stream, List<Hpack.Field> headers, boolean end) throws IOException {
        byte[] block = Hpack.encode(headers);
        int max = peerMaxFrame;
        int first = Math.min(block.length, max);
        frame(HEADERS, (end ? END_STREAM : 0) | (first == block.length ? END_HEADERS : 0), stream, block, 0, first);
        for (int off = first; off < block.length; off += max) {
            int n = Math.min(max, block.length - off);
            frame(CONTINUATION, off + n == block.length ? END_HEADERS : 0, stream, block, off, n);
        }
        out.flush();
    }

    void readLoop() throws IOException {
        byte[] head = new byte[9];
        try {
            while (!closed) {
                in.readFully(head);
                int len = ((head[0] & 0xff) << 16) | ((head[1] & 0xff) << 8) | (head[2] & 0xff);
                int type = head[3] & 0xff;
                int flags = head[4] & 0xff;
                int sid =
                        ((head[5] & 0x7f) << 24)
                                | ((head[6] & 0xff) << 16)
                                | ((head[7] & 0xff) << 8)
                                | (head[8] & 0xff);
                if (len > OUR_MAX_FRAME_BYTES) {
                    goAway(FRAME_SIZE_ERROR, "frame too large");
                    return;
                }
                byte[] p = frameMemory.read(in, len);
                if (p.length < len) {
                    throw new EOFException();
                }
                handleFrame(type, flags, sid, p);
                frameMemory.holdOne(0);
            }
        } catch (EOFException e) {
            endedBecause("the peer closed the connection");
        } catch (ProtocolError e) {
            goAway(e.code, e.getMessage());
        } catch (IOException e) {
            endedBecause(org.jtak.util.Failures.reason(e));
            if (!closed) {
                throw e;
            }
        } finally {
            shutdown();
        }
    }

    /** A connection error that ends the connection with a GOAWAY. */
    private static final class ProtocolError extends IOException {
        final int code;

        ProtocolError(int code, String msg) {
            super(msg);
            this.code = code;
        }
    }

    private void handleFrame(int type, int flags, int sid, byte[] p) throws IOException {
        switch (type) {
            case DATA -> onData(flags, sid, p);
            case HEADERS -> onHeaders(flags, sid, p);
            case PRIORITY -> {
            }
            case RST_STREAM -> {
                if (p.length != 4) {
                    throw new ProtocolError(FRAME_SIZE_ERROR, "bad RST_STREAM");
                }
                Stream s = streams.remove(sid);
                if (s != null) {
                    s.fail(new IOException("the peer reset the stream (code " + readInt(p, 0) + ")"));
                    s.discardUnread();
                }
            }
            case SETTINGS -> onSettings(flags, sid, p);
            case PUSH_PROMISE -> throw new ProtocolError(PROTOCOL_ERROR, "push is not enabled");
            case PING -> {
                if (p.length != 8) {
                    throw new ProtocolError(FRAME_SIZE_ERROR, "bad PING");
                }
                if ((flags & ACK) == 0) {
                    writeLock.lock();
                    try {
                        frame(PING, ACK, 0, p);
                        out.flush();
                    } finally {
                        writeLock.unlock();
                    }
                }
            }
            case GOAWAY -> {
                closeReason = "the peer ended the connection" + (p.length >= 8 ? " (code " + readInt(p, 4) + ")" : "");
                draining = true;
                int last = p.length >= 4 ? readInt(p, 0) & 0x7fffffff : 0;
                dropUnanswered(last);
                closeWhenDrained();
            }
            case WINDOW_UPDATE -> onWindowUpdate(sid, p);
            case CONTINUATION -> throw new ProtocolError(PROTOCOL_ERROR, "CONTINUATION without HEADERS");
            default -> {
            }
        }
    }

    // Fails the streams this side opened that the peer said it will not answer.
    private void dropUnanswered(int lastAnswered) {
        if (server) {
            return;
        }
        for (Stream s : streams.values()) {
            if (s.id > lastAnswered) {
                streams.remove(s.id);
                s.fail(new IOException(closeReason));
            }
        }
    }

    private void closeWhenDrained() {
        if (draining && streams.isEmpty()) {
            shutdown();
        }
    }

    private void onSettings(int flags, int sid, byte[] p) throws IOException {
        if (sid != 0 || p.length % 6 != 0) {
            throw new ProtocolError(PROTOCOL_ERROR, "bad SETTINGS");
        }
        if ((flags & ACK) != 0) {
            return;
        }
        for (int i = 0; i < p.length; i += 6) {
            int id = ((p[i] & 0xff) << 8) | (p[i + 1] & 0xff);
            long v = readInt(p, i + 2) & 0xffffffffL;
            switch (id) {
                case SETTINGS_INITIAL_WINDOW_SIZE -> {
                    if (v > Integer.MAX_VALUE) {
                        throw new ProtocolError(FLOW_CONTROL_ERROR, "window too large");
                    }
                    synchronized (windowLock) {
                        long delta = v - peerInitialWindow;
                        peerInitialWindow = v;
                        for (Stream s : streams.values()) {
                            s.sendWindow += delta;
                        }
                        windowLock.notifyAll();
                    }
                }
                case SETTINGS_MAX_FRAME_SIZE -> {
                    if (v < MIN_FRAME_SIZE_BYTES || v > MAX_FRAME_SIZE_BYTES) {
                        throw new ProtocolError(PROTOCOL_ERROR, "bad frame size");
                    }
                    peerMaxFrame = (int) Math.min(v, OUR_MAX_FRAME_BYTES);
                }
                default -> {
                }
            }
        }
        writeLock.lock();
        try {
            frame(SETTINGS, ACK, 0, new byte[0]);
            out.flush();
        } finally {
            writeLock.unlock();
        }
    }

    private void onWindowUpdate(int sid, byte[] p) throws IOException {
        if (p.length != 4) {
            throw new ProtocolError(FRAME_SIZE_ERROR, "bad WINDOW_UPDATE");
        }
        long inc = readInt(p, 0) & 0x7fffffffL;
        synchronized (windowLock) {
            if (sid == 0) {
                connSendWindow += inc;
            } else {
                Stream s = streams.get(sid);
                if (s != null) {
                    s.sendWindow += inc;
                }
            }
            windowLock.notifyAll();
        }
    }

    private void onHeaders(int flags, int sid, byte[] p) throws IOException {
        if (sid == 0) {
            throw new ProtocolError(PROTOCOL_ERROR, "HEADERS on stream 0");
        }
        int off = 0;
        int len = p.length;
        if ((flags & PADDED) != 0) {
            if (p.length == 0) {
                throw new ProtocolError(PROTOCOL_ERROR, "bad HEADERS padding");
            }
            int pad = p[0] & 0xff;
            off = 1;
            len -= 1 + pad;
        }
        if ((flags & PRIORITY_FLAG) != 0) {
            off += 5;
            len -= 5;
        }
        if (len < 0) {
            throw new ProtocolError(PROTOCOL_ERROR, "bad HEADERS padding");
        }
        ByteArrayOutputStream block = new ByteArrayOutputStream();
        MemoryBudget.Room headerMemory = memory.part();
        block.write(p, off, len);
        int f = flags;
        while ((f & END_HEADERS) == 0) {
            byte[] head = new byte[9];
            in.readFully(head);
            int clen = ((head[0] & 0xff) << 16) | ((head[1] & 0xff) << 8) | (head[2] & 0xff);
            int ctype = head[3] & 0xff;
            int cid = ((head[5] & 0x7f) << 24) | ((head[6] & 0xff) << 16) | ((head[7] & 0xff) << 8) | (head[8] & 0xff);
            if (ctype != CONTINUATION || cid != sid || clen > OUR_MAX_FRAME_BYTES) {
                throw new ProtocolError(PROTOCOL_ERROR, "expected CONTINUATION");
            }
            for (int left = clen; left > 0; ) {
                headerMemory.resize((long) COPIES_OF_A_BLOCK * (block.size() + CONTINUATION_READ_BYTES));
                byte[] part = in.readNBytes(Math.min(left, CONTINUATION_READ_BYTES));
                if (part.length == 0) {
                    throw new EOFException();
                }
                block.writeBytes(part);
                left -= part.length;
            }
            if (block.size() > MAX_HEADER_LIST_BYTES * 2) {
                throw new ProtocolError(PROTOCOL_ERROR, "header block too large");
            }
            f = head[4] & 0xff;
        }
        headerMemory.resize(Math.min((long) block.size() * MOST_BYTES_FOR_ONE, MOST_BYTES_FOR_HEADERS));
        List<Hpack.Field> fields;
        try {
            fields = decoder.decode(block.toByteArray());
        } catch (Hpack.HpackException e) {
            throw new ProtocolError(COMPRESSION_ERROR, e.getMessage());
        }
        boolean end = (flags & END_STREAM) != 0;
        headerMemory.resize(0);
        Stream s = receiving(sid);
        if (s == null) {
            if (!server || sid % 2 == 0 || sid <= lastPeerStream) {
                if (!server) {
                    return;
                }
                throw new ProtocolError(PROTOCOL_ERROR, "bad stream id " + sid);
            }
            lastPeerStream = sid;
            if (Math.max(streams.size(), runningHandlers.get()) >= MAX_STREAMS) {
                writeLock.lock();
                try {
                    frame(RST_STREAM, 0, sid, int31(REFUSED_STREAM));
                    out.flush();
                } finally {
                    writeLock.unlock();
                }
                return;
            }
            Stream ns = new Stream(sid);
            ns.requestHeaders = fields;
            openHeaderBytes.addAndGet(ns.headerBytes());
            holdOpen();
            add(ns);
            if (end) {
                ns.endRemote();
            }
            runningHandlers.incrementAndGet();
            Thread.ofVirtual().name("http2-stream-" + sid).start(() -> runHandler(ns));
            return;
        }
        if (!s.headersSeen) {
            s.headersSeen = true;
            s.responseHeaders.complete(fields);
        } else {
            s.trailers.complete(fields);
        }
        if (end) {
            s.endRemote();
        }
    }

    /** The open stream with this number, or null when there is none or the peer already ended its side. */
    private Stream receiving(int sid) {
        Stream s = streams.get(sid);
        return s == null || s.hasRemoteEnded() ? null : s;
    }

    private void runHandler(Stream s) {
        try {
            handler.handle(s);
            if (!s.localEnded) {
                s.reset(NO_ERROR);
            }
        } catch (Exception | Error e) {
            LOG.log(Level.FINE, "HTTP/2 stream " + s.id + " failed", e);
            s.reset(INTERNAL_ERROR);
        } finally {
            streams.remove(s.id);
            runningHandlers.decrementAndGet();
            s.ended.complete(null);
            s.discardUnread();
            openHeaderBytes.addAndGet(-s.headerBytes());
            holdLess();
            closeWhenDrained();
        }
    }

    private void onData(int flags, int sid, byte[] p) throws IOException {
        int off = 0;
        int len = p.length;
        if ((flags & PADDED) != 0) {
            if (p.length == 0) {
                throw new ProtocolError(PROTOCOL_ERROR, "bad DATA padding");
            }
            off = 1;
            len -= 1 + (p[0] & 0xff);
            if (len < 0) {
                throw new ProtocolError(PROTOCOL_ERROR, "bad DATA padding");
            }
        }
        if (connRecvUnacked.addAndGet(p.length) > RECV_WINDOW_BYTES) {
            throw new ProtocolError(FLOW_CONTROL_ERROR, "the peer sent past the connection window");
        }
        holdOpen();
        Stream s = receiving(sid);
        if (s == null) {
            connectionConsumed(p.length);
            return;
        }
        if (p.length > len) {
            connectionConsumed(p.length - len);
        }
        s.push(Arrays.copyOfRange(p, off, off + len), p.length);
        if ((flags & END_STREAM) != 0) {
            s.endRemote();
        }
    }

    /** Returns connection flow control credit once a quarter of the window has been read or discarded. */
    private void connectionConsumed(long n) throws IOException {
        if (closed) {
            return;
        }
        int enough = RECV_WINDOW_BYTES / 4;
        long total = n + connConsumed.getAndUpdate(before -> before + n < enough ? before + n : 0);
        if (total < enough) {
            holdOpen();
            return;
        }
        connRecvUnacked.addAndGet(-total);
        holdOpen();
        writeLock.lock();
        try {
            frame(WINDOW_UPDATE, 0, 0, int31(total));
            out.flush();
        } finally {
            writeLock.unlock();
        }
    }

    // Several threads may change what is open at the same time.
    private void holdOpen() throws IOException {
        long held;
        do {
            held = openBytes();
            openMemory.resize(held);
        } while (held != openBytes());
    }

    private void holdLess() {
        try {
            holdOpen();
        } catch (IOException e) {
            LOG.log(Level.FINEST, "the connection ended before its last request", e);
        }
    }

    // What has not been read yet and the headers of open requests, of which small amounts do not count.
    private long openBytes() {
        long unread = Math.max(0, connRecvUnacked.get() - connConsumed.get()) / MemoryBudget.SMALL_BYTES * MemoryBudget.SMALL_BYTES;
        long headers = openHeaderBytes.get();
        return unread + (headers > ORDINARY_HEADER_BYTES ? headers : 0);
    }

    private void goAway(int code, String msg) {
        // A write that the other side never reads holds the lock until the connection is cut.
        if (!Interruptible.inTime(Closing.GOODBYE_LIMIT, () -> sendGoAway(code))) {
            LOG.fine("the peer stopped reading, so its HTTP/2 connection is cut");
        }
        closeReason = msg;
        shutdown();
    }

    private void sendGoAway(int code) {
        writeLock.lock();
        try {
            byte[] p = new byte[8];
            System.arraycopy(int31(lastPeerStream), 0, p, 0, 4);
            System.arraycopy(int31(code), 0, p, 4, 4);
            frame(GOAWAY, 0, 0, p);
            out.flush();
        } catch (IOException e) {
            LOG.log(Level.FINEST, "GOAWAY not sent", e);
        } finally {
            writeLock.unlock();
        }
    }

    private void shutdown() {
        closed = true;
        IOException e = new IOException(closeReason);
        for (Stream s : streams.values()) {
            s.fail(e);
        }
        streams.clear();
        synchronized (windowLock) {
            windowLock.notifyAll();
        }
        Closing.quietly(socket);
        memory.close();
        closedFuture.complete(null);
    }

    @Override
    public void close() {
        if (!closed) {
            goAway(NO_ERROR, "closed");
        }
    }

    private static int readInt(byte[] p, int i) {
        return ((p[i] & 0xff) << 24) | ((p[i + 1] & 0xff) << 16) | ((p[i + 2] & 0xff) << 8) | (p[i + 3] & 0xff);
    }

    /** One request and response exchange on the connection. */
    public final class Stream {
        public final int id;
        volatile List<Hpack.Field> requestHeaders = List.of();
        final CompletableFuture<List<Hpack.Field>> responseHeaders = new CompletableFuture<>();
        final CompletableFuture<List<Hpack.Field>> trailers = new CompletableFuture<>();
        private final CompletableFuture<Void> ended = new CompletableFuture<>();
        boolean headersSeen;
        volatile boolean localEnded;
        long sendWindow;
        private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
        private boolean remoteEnded;
        private IOException failure;
        // Set once unread body bytes were thrown away, so a cut body never looks complete.
        private boolean hasDiscarded;
        private int unacked;
        private int unread;
        private final InputStream input = new StreamInput();

        Stream(int id) {
            this.id = id;
        }

        /** The request headers a client sent, on the server side. */
        public List<Hpack.Field> requestHeaders() {
            return requestHeaders;
        }

        /** Waits for the response headers, on the client side. */
        public List<Hpack.Field> responseHeaders() throws IOException {
            return Interruptible.answer(responseHeaders);
        }

        /** The trailers that ended the stream, or an empty list when there were none. */
        public List<Hpack.Field> trailers() {
            return trailers.getNow(List.of());
        }

        /** Lets the connection of this stream use all of the memory for requests, because its client has signed in. */
        public void signedIn() {
            memory.signedIn();
        }

        public InputStream input() {
            return input;
        }

        /** Completes when the stream is reset, its connection ends, or its handler returns. */
        public CompletableFuture<Void> ended() {
            return ended;
        }

        public boolean isClosed() {
            synchronized (this) {
                return failure != null;
            }
        }

        public void sendHeaders(List<Hpack.Field> headers, boolean end) throws IOException {
            writeLock.lock();
            try {
                check();
                writeHeaders(id, headers, end);
                if (end) {
                    localEnded = true;
                }
            } finally {
                writeLock.unlock();
            }
        }

        /** Sends body bytes, waiting while the peer's flow control windows are full. */
        public void sendData(byte[] b, int off, int len, boolean end) throws IOException {
            if (len == 0) {
                writeLock.lock();
                try {
                    check();
                    frame(DATA, end ? END_STREAM : 0, id, b, off, 0);
                    out.flush();
                    localEnded |= end;
                } finally {
                    writeLock.unlock();
                }
                return;
            }
            while (len > 0) {
                int n;
                synchronized (windowLock) {
                    while (true) {
                        check();
                        long allowed = Math.min(Math.min(connSendWindow, sendWindow), peerMaxFrame);
                        if (allowed > 0) {
                            n = (int) Math.min(allowed, len);
                            connSendWindow -= n;
                            sendWindow -= n;
                            break;
                        }
                        Interruptible.call(() -> {
                            windowLock.wait(1000);
                            return null;
                        });
                    }
                }
                boolean last = end && n == len;
                writeLock.lock();
                try {
                    check();
                    frame(DATA, last ? END_STREAM : 0, id, b, off, n);
                    out.flush();
                    localEnded |= last;
                } finally {
                    writeLock.unlock();
                }
                off += n;
                len -= n;
            }
        }

        public void reset(int code) {
            if (closed || streams.get(id) != this) {
                fail(new IOException("stream reset"));
                return;
            }
            writeLock.lock();
            try {
                frame(RST_STREAM, 0, id, int31(code));
                out.flush();
            } catch (IOException e) {
                LOG.log(Level.FINEST, "RST_STREAM not sent", e);
            } finally {
                writeLock.unlock();
            }
            localEnded = true;
            streams.remove(id);
            fail(new IOException("stream reset"));
            discardUnread();
            closeWhenDrained();
        }

        private void check() throws IOException {
            synchronized (this) {
                if (failure != null) {
                    throw failure;
                }
            }
            if (closed) {
                throw new IOException(closeReason);
            }
        }

        synchronized void push(byte[] data, int flowBytes) {
            if (failure != null) {
                Thread.ofVirtual().start(() -> {
                    try {
                        connectionConsumed(data.length);
                    } catch (IOException e) {
                        LOG.log(Level.FINEST, "window update not sent", e);
                    }
                });
                return;
            }
            chunks.addLast(data);
            unread += data.length;
            unacked += flowBytes - data.length;
            notifyAll();
        }

        synchronized boolean hasRemoteEnded() {
            return remoteEnded;
        }

        void endRemote() {
            synchronized (this) {
                remoteEnded = true;
                notifyAll();
            }
            responseHeaders.complete(List.of());
            trailers.complete(List.of());
            if (localEnded && !server) {
                streams.remove(id);
                ended.complete(null);
                closeWhenDrained();
            }
        }

        private long headerBytes() {
            return requestHeaders.stream().mapToLong(field -> FIELD_BYTES + field.name().length() + field.value().length()).sum();
        }

        // Returns the connection's flow control credit for body bytes nobody will read.
        private void discardUnread() {
            int left;
            synchronized (this) {
                left = unread;
                hasDiscarded |= left > 0;
                unread = 0;
                chunks.clear();
                if (failure == null) {
                    failure = new IOException("the stream ended");
                }
            }
            try {
                connectionConsumed(left);
            } catch (IOException e) {
                LOG.log(Level.FINEST, "window update not sent", e);
            }
        }

        void fail(IOException e) {
            synchronized (this) {
                if (failure == null) {
                    failure = e;
                }
                notifyAll();
            }
            responseHeaders.completeExceptionally(e);
            trailers.complete(List.of());
            ended.complete(null);
        }

        /** Returns flow control credit for bytes the reader has taken. */
        private void consumed(int n) throws IOException {
            int counted;
            synchronized (this) {
                counted = Math.min(n, unread);
                unread -= counted;
            }
            connectionConsumed(counted);
            int ack;
            synchronized (this) {
                unacked += n;
                if (closed || unacked < RECV_WINDOW_BYTES / 4 || remoteEnded) {
                    return;
                }
                ack = unacked;
                unacked = 0;
            }
            writeLock.lock();
            try {
                frame(WINDOW_UPDATE, 0, id, int31(ack));
                out.flush();
            } finally {
                writeLock.unlock();
            }
        }

        private final class StreamInput extends InputStream {
            private byte[] cur;
            private int pos;

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) {
                    return 0;
                }
                synchronized (Stream.this) {
                    while (cur == null || pos >= cur.length) {
                        cur = chunks.pollFirst();
                        pos = 0;
                        if (cur != null) {
                            continue;
                        }
                        if (remoteEnded && !hasDiscarded) {
                            return -1;
                        }
                        if (failure != null) {
                            throw failure;
                        }
                        Interruptible.call(() -> {
                            Stream.this.wait();
                            return null;
                        });
                    }
                }
                int n = Math.min(len, cur.length - pos);
                System.arraycopy(cur, pos, b, off, n);
                pos += n;
                consumed(n);
                return n;
            }
        }
    }

    /** Finds a header value by name, or null. */
    public static String header(List<Hpack.Field> fields, String name) {
        for (Hpack.Field f : fields) {
            if (f.name().equals(name)) {
                return f.value();
            }
        }
        return null;
    }

    /** Builds a header list from name and value pairs. */
    public static List<Hpack.Field> fields(String... kv) {
        List<Hpack.Field> out = new ArrayList<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            out.add(new Hpack.Field(kv[i], kv[i + 1]));
        }
        return out;
    }
}
