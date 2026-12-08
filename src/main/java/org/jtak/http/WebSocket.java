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
import java.util.concurrent.atomic.AtomicBoolean;

/** A server side WebSocket connection (RFC 6455) over an upgraded HTTP connection. */
public final class WebSocket implements AutoCloseable {
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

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
                Thread.sleep(30_000);
                if (System.currentTimeMillis() - lastHeard > 90_000) {
                    close(1001);
                    sin.close();
                    return;
                }
                ping();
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
            if (len == 126) {
                len = (readByte() << 8) | readByte();
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    len = (len << 8) | readByte();
                }
            }
            if (len < 0 || len > maxMessage || op >= 8 && len > 125) {
                close(1009);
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
                case 0x8 -> {
                    close(data.length >= 2 ? ((data[0] & 0xff) << 8 | data[1] & 0xff) : 1000);
                    return null;
                }
                case 0x9 -> send(0xA, data);
                case 0xA -> {
                }
                case 0x1, 0x2 -> {
                    if (msg != null) {
                        throw protocolError("new message before the last one ended");
                    }
                    text = op == 0x1;
                    if (fin) {
                        return new Message(text, data);
                    }
                    msg = new ByteArrayOutputStream();
                    msg.write(data);
                }
                case 0x0 -> {
                    if (msg == null) {
                        throw protocolError("continuation without a message");
                    }
                    if (msg.size() + data.length > maxMessage) {
                        close(1009);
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
        close(1002);
        return new IOException("WebSocket protocol error: " + why);
    }

    public void sendText(String s) throws IOException {
        send(0x1, s.getBytes(StandardCharsets.UTF_8));
    }

    public void sendBinary(byte[] b) throws IOException {
        send(0x2, b);
    }

    public void ping() throws IOException {
        send(0x9, new byte[0]);
    }

    private synchronized void send(int op, byte[] data) throws IOException {
        if (closed.get() && op != 0x8) {
            throw new IOException("the WebSocket is closed");
        }
        ByteArrayOutputStream h = new ByteArrayOutputStream(10);
        h.write(0x80 | op);
        if (data.length < 126) {
            h.write(data.length);
        } else if (data.length <= 0xffff) {
            h.write(126);
            h.write(data.length >>> 8);
            h.write(data.length);
        } else {
            h.write(127);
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
                send(0x8, new byte[] {(byte) (code >>> 8), (byte) code});
            } catch (IOException e) {
                return;
            }
        }
    }

    @Override
    public void close() {
        close(1000);
    }
}
