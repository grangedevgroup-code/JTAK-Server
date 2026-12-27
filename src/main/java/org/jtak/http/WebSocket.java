package org.jtak.http;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.jtak.util.Closing;
import org.jtak.util.Digests;
import org.jtak.util.Failures;
import org.jtak.util.Interruptible;
import org.jtak.util.MemoryBudget;

/** A server side WebSocket connection (RFC 6455) over an upgraded HTTP connection. */
public final class WebSocket implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(WebSocket.class.getName());
    private static final Duration PING_INTERVAL = Duration.ofSeconds(30);
    // A connection without any frame for this many ping intervals is dropped.
    private static final int SILENT_INTERVALS = 3;

    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    // Close codes from RFC 6455.
    public static final int CLOSE_NORMAL = 1000;
    public static final int CLOSE_GOING_AWAY = 1001;
    public static final int CLOSE_PROTOCOL_ERROR = 1002;
    public static final int CLOSE_UNSUPPORTED_DATA = 1003;
    public static final int CLOSE_POLICY_VIOLATION = 1008;
    public static final int CLOSE_TOO_BIG = 1009;
    public static final int CLOSE_TRY_AGAIN_LATER = 1013;
    // A frame's 7-bit length holds sizes up to 125, and 126 or 127 mean a 16-bit or 64-bit length follows.
    private static final int MAX_SHORT_LENGTH = 125;
    private static final int LENGTH_16_BIT = 126;
    private static final int LENGTH_64_BIT = 127;
    // Frame opcodes, where those from 8 up are control frames.
    private static final int CONTINUATION = 0x0;
    private static final int TEXT = 0x1;
    private static final int BINARY = 0x2;
    private static final int FIRST_CONTROL_OPCODE = 0x8;
    private static final int CLOSE = 0x8;
    private static final int PING = 0x9;
    private static final int PONG = 0xA;

    /** Runs a WebSocket session after the handshake; the session ends when the method returns. */
    public interface Session {
        void run(WebSocket ws) throws IOException;
    }

    /** The next text to send, or null when nothing came up for a while. */
    public interface Outgoing {
        String next() throws InterruptedException;
    }

    /** One whole message, text or binary. */
    public record Message(boolean text, byte[] data) {
        public String asText() {
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final int maxMessage;
    private final ReentrantLock sendLock = new ReentrantLock();
    private final ReentrantLock closing = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final MemoryBudget.Holding memory;
    private volatile long lastHeard = System.currentTimeMillis();
    /** Subprotocol the server picked, or empty. */
    public final String protocol;

    private WebSocket(Socket socket, InputStream in, OutputStream out, int maxMessage, String protocol) {
        this.socket = socket;
        this.in = new Heard(in);
        this.out = out;
        this.maxMessage = maxMessage;
        this.protocol = protocol;
        this.memory = MemoryBudget.SERVER.holding(() -> Closing.quietly(socket));
    }

    /** What the other side sends, where every part that arrives shows that it is still there. */
    private final class Heard extends FilterInputStream {
        Heard(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int next = super.read();
            lastHeard = System.currentTimeMillis();
            return next;
        }

        @Override
        public int read(byte[] into, int offset, int length) throws IOException {
            int count = super.read(into, offset, length);
            lastHeard = System.currentTimeMillis();
            return count;
        }
    }

    /** True when the request asks to upgrade to a WebSocket. */
    public static boolean isUpgrade(Request q) {
        String up = q.header("upgrade");
        String conn = q.header("connection");
        return up != null && up.equalsIgnoreCase("websocket") && conn != null
                && conn.toLowerCase(Locale.ROOT).contains("upgrade");
    }

    /** Answers the handshake and runs the session on the upgraded connection, or returns an error response. */
    public static Response accept(Request q, String[] protocols, int maxMessage, Session session) {
        return accept(q, protocols, maxMessage, PING_INTERVAL, session);
    }

    /** Answers the handshake as the method above does, and lets go of a peer that missed several pings sent this often. */
    public static Response accept(Request q, String[] protocols, int maxMessage, Duration pingInterval, Session session) {
        if (!q.method.equals("GET") || !isUpgrade(q)) {
            return Response.text(426, "this address only accepts WebSocket connections");
        }
        String key = q.header("sec-websocket-key");
        if (key == null || key.isBlank() || !"13".equals(q.header("sec-websocket-version"))) {
            return Response.text(400, "a WebSocket handshake needs Sec-WebSocket-Key and version 13")
                    .header("Sec-WebSocket-Version", "13");
        }
        if (q.fromAnotherSite() && !"null".equals(q.header("origin"))) {
            return Response.text(403, "cross-site WebSocket connections are not allowed");
        }
        String picked = "";
        String asked = q.header("sec-websocket-protocol");
        if (asked != null && protocols != null) {
            outer:
            for (String a : asked.split(",")) {
                for (String p : protocols) {
                    if (a.strip().equals(p)) {
                        picked = p;
                        break outer;
                    }
                }
            }
        }
        Response r = new Response(101).header("Upgrade", "websocket").header("Connection", "Upgrade")
                .header("Sec-WebSocket-Accept", acceptKey(key.strip()));
        if (!picked.isEmpty()) {
            r.header("Sec-WebSocket-Protocol", picked);
        }
        String chosen = picked;
        r.upgrade = (socket, in, out) -> {
            try (WebSocket ws = new WebSocket(socket, in, out, maxMessage, chosen)) {
                Thread pinger = Thread.ofVirtual().start(Interruptible.loop(() -> ws.keepAlive(pingInterval)));
                try {
                    session.run(ws);
                } finally {
                    pinger.interrupt();
                }
            }
        };
        return r;
    }

    /** Pings until the connection is over, and cuts it when the other side is silent, stops reading or does not answer a close. */
    private void keepAlive(Duration interval) throws InterruptedException {
        long silenceLimitMs = interval.toMillis() * SILENT_INTERVALS;
        while (!closed.get()) {
            Thread.sleep(interval);
            if (System.currentTimeMillis() - lastHeard > silenceLimitMs) {
                close(CLOSE_GOING_AWAY);
            } else if (!closed.get() && !Interruptible.inTime(interval, this::pingOrGiveUp)) {
                closed.set(true);
                Closing.quietly(socket);
                return;
            }
        }
        Thread.sleep(interval);
        Closing.quietly(socket);
    }

    private void pingOrGiveUp() {
        try {
            ping();
        } catch (IOException e) {
            LOG.log(Level.FINEST, "WebSocket ping not sent", e);
            closed.set(true);
        }
    }

    static String acceptKey(String key) {
        byte[] d = Digests.digest("SHA-1").digest((key + GUID).getBytes(StandardCharsets.US_ASCII));
        return Base64.getEncoder().encodeToString(d);
    }

    /** Reads the next whole message, answering pings, or returns null when the peer closed. */
    public Message read() throws IOException {
        ByteArrayOutputStream msg = null;
        boolean text = false;
        memory.holdOne(0);
        while (true) {
            int b0 = in.read();
            if (b0 < 0) {
                return null;
            }
            int b1 = readByte();
            boolean fin = (b0 & 0x80) != 0;
            int op = b0 & 0x0f;
            if ((b0 & 0x70) != 0) {
                throw protocolError("reserved bits set");
            }
            if ((b1 & 0x80) == 0) {
                throw protocolError("client frames must be masked");
            }
            long len = b1 & 0x7f;
            if (len == LENGTH_16_BIT) {
                len = (readByte() << 8) | readByte();
            } else if (len == LENGTH_64_BIT) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    len = (len << 8) | readByte();
                }
            }
            if (len < 0 || len > maxMessage || op >= FIRST_CONTROL_OPCODE && len > MAX_SHORT_LENGTH) {
                close(CLOSE_TOO_BIG);
                throw new IOException("WebSocket frame too large");
            }
            if (len > 0) {
                memory.holdOne(len + (msg == null ? 0 : msg.size()));
            }
            byte[] mask = in.readNBytes(4);
            byte[] data = in.readNBytes((int) len);
            if (mask.length < 4 || data.length < len) {
                throw new EOFException("WebSocket connection closed mid-frame");
            }
            for (int i = 0; i < data.length; i++) {
                data[i] ^= mask[i & 3];
            }
            if (op != CLOSE && closed.get()) {
                // Whoever was told to leave has nothing more to say.
                return null;
            }
            switch (op) {
                case CLOSE -> {
                    close(data.length >= 2 ? ((data[0] & 0xff) << 8 | data[1] & 0xff) : CLOSE_NORMAL);
                    return null;
                }
                case PING -> send(PONG, data);
                case PONG -> {
                }
                case TEXT, BINARY -> {
                    if (msg != null) {
                        throw protocolError("new message before the last one ended");
                    }
                    text = op == TEXT;
                    if (fin) {
                        memory.holdDocument(data);
                        return new Message(text, data);
                    }
                    msg = new ByteArrayOutputStream();
                    msg.write(data);
                }
                case CONTINUATION -> {
                    if (msg == null) {
                        throw protocolError("continuation without a message");
                    }
                    if (msg.size() + data.length > maxMessage) {
                        close(CLOSE_TOO_BIG);
                        throw new IOException("WebSocket message too large");
                    }
                    msg.write(data);
                    if (fin) {
                        byte[] whole = msg.toByteArray();
                        memory.holdDocument(whole);
                        return new Message(text, whole);
                    }
                }
                default -> throw protocolError("unknown opcode " + op);
            }
        }
    }

    /** Handles what the other side sends on a second thread while this one sends what comes next, until the connection ends. */
    public void converse(Consumer<Message> onMessage, Outgoing outgoing) throws IOException {
        Thread reader = Thread.ofVirtual().start(() -> handleAll(onMessage));
        try {
            Interruptible.finished(() -> sendAll(outgoing));
        } finally {
            reader.interrupt();
        }
    }

    private void sendAll(Outgoing outgoing) throws IOException, InterruptedException {
        while (!isClosed()) {
            String next = outgoing.next();
            if (next != null) {
                sendText(next);
            }
        }
    }

    private void handleAll(Consumer<Message> onMessage) {
        try {
            for (Message m = read(); m != null; m = read()) {
                onMessage.accept(m);
            }
        } catch (IOException e) {
            LOG.finest("a WebSocket ended without saying goodbye: " + Failures.reason(e));
        }
        close(CLOSE_NORMAL);
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b < 0) {
            throw new EOFException("WebSocket connection closed mid-frame");
        }
        return b;
    }

    private IOException protocolError(String why) {
        close(CLOSE_PROTOCOL_ERROR);
        return new IOException("WebSocket protocol error: " + why);
    }

    public void sendText(String s) throws IOException {
        send(TEXT, s.getBytes(StandardCharsets.UTF_8));
    }

    public void sendBinary(byte[] b) throws IOException {
        send(BINARY, b);
    }

    public void ping() throws IOException {
        send(PING, new byte[0]);
    }

    private void send(int op, byte[] data) throws IOException {
        sendLock.lock();
        try {
            write(op, data);
        } finally {
            sendLock.unlock();
        }
    }

    private void write(int op, byte[] data) throws IOException {
        if (closed.get() && op != CLOSE) {
            throw new IOException("the WebSocket is closed");
        }
        ByteArrayOutputStream h = new ByteArrayOutputStream(10);
        h.write(0x80 | op);
        if (data.length <= MAX_SHORT_LENGTH) {
            h.write(data.length);
        } else if (data.length <= 0xffff) {
            h.write(LENGTH_16_BIT);
            h.write(data.length >>> 8);
            h.write(data.length);
        } else {
            h.write(LENGTH_64_BIT);
            long n = data.length;
            for (int i = 7; i >= 0; i--) {
                h.write((int) (n >>> (8 * i)));
            }
        }
        out.write(h.toByteArray());
        out.write(data);
        out.flush();
    }

    public boolean isClosed() {
        return closed.get();
    }

    /** Sends a close frame with the given status code once, and cuts the connection when the other side no longer reads. */
    public void close(int code) {
        // Whoever closes second waits for the first, because the connection is cut as soon as they go on.
        closing.lock();
        try {
            if (closed.compareAndSet(false, true) && !Closing.farewell(() -> sendClose(code))) {
                Closing.quietly(socket);
            }
        } finally {
            closing.unlock();
        }
    }

    private void sendClose(int code) {
        try {
            send(CLOSE, new byte[] {(byte) (code >>> Byte.SIZE), (byte) code});
        } catch (IOException e) {
            LOG.log(Level.FINEST, "WebSocket close not sent, the peer is gone", e);
        }
    }

    @Override
    public void close() {
        memory.close();
        close(CLOSE_NORMAL);
    }
}
