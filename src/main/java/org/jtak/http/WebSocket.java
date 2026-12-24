package org.jtak.http;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/** A server side WebSocket connection (RFC 6455) over an upgraded HTTP connection. */
public final class WebSocket implements AutoCloseable {
    private static final int PING_INTERVAL_MS = 30_000;
    private static final int SILENCE_LIMIT_MS = 90_000;

    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    // Close codes for a server going away, a broken frame and a message that is too big.
    public static final int CLOSE_GOING_AWAY = 1001;
    public static final int CLOSE_PROTOCOL_ERROR = 1002;
    public static final int CLOSE_UNSUPPORTED_DATA = 1003;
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

    /** One whole message, text or binary. */
    public record Message(boolean text, byte[] data) {
        public String asText() {
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    private final InputStream in;
    private final OutputStream out;
    private final int maxMessage;
    private final ReentrantLock sendLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile long lastHeard = System.currentTimeMillis();
    /** Subprotocol the server picked, or empty. */
    public final String protocol;

    private WebSocket(InputStream in, OutputStream out, int maxMessage, String protocol) {
        this.in = in;
        this.out = out;
        this.maxMessage = maxMessage;
        this.protocol = protocol;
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
        if (!q.method.equals("GET") || !isUpgrade(q)) {
            return Response.text(426, "this address only accepts WebSocket connections");
        }
        String key = q.header("sec-websocket-key");
        if (key == null || key.isBlank() || !"13".equals(q.header("sec-websocket-version"))) {
            return Response.text(400, "a WebSocket handshake needs Sec-WebSocket-Key and version 13")
                    .header("Sec-WebSocket-Version", "13");
        }
        String origin = q.header("origin");
        String host = q.header("host");
        if (origin != null && !origin.isEmpty() && !origin.equals("null") && host != null
                && !originMatches(origin, host)) {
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
        r.upgrade = (sin, sout) -> {
            try (WebSocket ws = new WebSocket(sin, sout, maxMessage, chosen)) {
                Thread pinger = Thread.ofVirtual().start(() -> ws.keepAlive(sin));
                try {
                    session.run(ws);
                } finally {
                    pinger.interrupt();
                }
            }
        };
        return r;
    }

    /** Pings every 30 seconds and drops the connection after 90 seconds without any frame. */
    private void keepAlive(InputStream sin) {
        try {
            while (!closed.get()) {
                Thread.sleep(PING_INTERVAL_MS);
                // A send that holds the lock this long is stuck on a peer that stopped reading.
                if (!sendLock.tryLock(PING_INTERVAL_MS, TimeUnit.MILLISECONDS)) {
                    closed.set(true);
                    sin.close();
                    return;
                }
                try {
                    if (System.currentTimeMillis() - lastHeard > SILENCE_LIMIT_MS) {
                        close(CLOSE_GOING_AWAY);
                        sin.close();
                        return;
                    }
                    ping();
                } finally {
                    sendLock.unlock();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            closed.set(true);
        }
    }

    static boolean originMatches(String origin, String host) {
        String o = origin.toLowerCase(Locale.ROOT);
        int scheme = o.indexOf("://");
        if (scheme >= 0) {
            o = o.substring(scheme + 3);
        }
        int slash = o.indexOf('/');
        if (slash >= 0) {
            o = o.substring(0, slash);
        }
        return o.equals(host.toLowerCase(Locale.ROOT).strip());
    }

    static String acceptKey(String key) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest((key + GUID).getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Reads the next whole message, answering pings, or returns null when the peer closed. */
    public Message read() throws IOException {
        ByteArrayOutputStream msg = null;
        boolean text = false;
        while (true) {
            int b0 = in.read();
            if (b0 < 0) {
                return null;
            }
            lastHeard = System.currentTimeMillis();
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
            byte[] mask = in.readNBytes(4);
            byte[] data = in.readNBytes((int) len);
            if (mask.length < 4 || data.length < len) {
                throw new EOFException("WebSocket connection closed mid-frame");
            }
            for (int i = 0; i < data.length; i++) {
                data[i] ^= mask[i & 3];
            }
            switch (op) {
                case CLOSE -> {
                    close(data.length >= 2 ? ((data[0] & 0xff) << 8 | data[1] & 0xff) : 1000);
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
                        return new Message(text, msg.toByteArray());
                    }
                }
                default -> throw protocolError("unknown opcode " + op);
            }
        }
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

    /** Sends a close frame with the given status code once. */
    public void close(int code) {
        if (closed.compareAndSet(false, true)) {
            try {
                send(CLOSE, new byte[] {(byte) (code >>> Byte.SIZE), (byte) code});
            } catch (IOException e) {
                // The peer is already gone, so there is nobody to tell.
                return;
            }
        }
    }

    @Override
    public void close() {
        close(1000);
    }
}
