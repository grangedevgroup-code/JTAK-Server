package org.jtak;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.jtak.http.HttpException;
import org.jtak.http.HttpServer;
import org.jtak.http.Multipart;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.WebSocket;
import org.jtak.http2.Hpack;
import org.jtak.http2.Http2;
import org.jtak.media.Amf;
import org.jtak.media.Registry;
import org.jtak.media.RtmpServer;
import org.jtak.media.RtspServer;
import org.jtak.mqtt.Broker;
import org.jtak.net.ConnectionGuard;
import org.jtak.proto.Wire;
import org.jtak.voice.Mumble;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Whole connections whose messages are damaged end quickly and never with an error the server did not expect. */
class BrokenConversationTest {
    private static final int TRIES = 1500;
    private static final long SEED = 20261226;
    private static final Duration SLOWEST = Duration.ofSeconds(5);
    private static final int LIMIT = 1 << 16;
    private static final byte[] NOTHING = {};
    private static final int RTMP_CHUNK_BYTES = 128;
    private static final int RTMP_HANDSHAKE_BYTES = 1536;
    private static final Logger ALL = Logger.getLogger("org.jtak");

    private final Queue<Throwable> unexpected = new ConcurrentLinkedQueue<>();
    private final Handler watcher = new Handler() {
        @Override
        public void publish(LogRecord entry) {
            if (entry.getThrown() instanceof RuntimeException || entry.getThrown() instanceof Error) {
                unexpected.add(entry.getThrown());
            }
        }

        @Override
        public void flush() {
            // Nothing is kept back.
        }

        @Override
        public void close() {
            // Nothing is open.
        }
    };
    private Level before;
    private HttpServer http;

    /** One message, whose type also holds the flags or stream that its protocol puts beside it. */
    private record Message(int type, byte[] body) {
    }

    private interface Framing {
        byte[] frame(int type, byte[] body);
    }

    private interface Listener {
        void serve(Socket socket) throws Throwable;
    }

    private record Talk(String name, byte[] opening, List<Message> messages, Framing framing, Listener listener) {
    }

    /** A connection whose other side has already sent everything and reads every answer. */
    private static final class Finished extends Socket {
        private final InputStream in;

        Finished(byte[] sent) {
            in = new ByteArrayInputStream(sent);
        }

        @Override
        public InputStream getInputStream() {
            return in;
        }

        @Override
        public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
        }

        @Override
        public InetAddress getInetAddress() {
            return InetAddress.getLoopbackAddress();
        }

        @Override
        public SocketAddress getRemoteSocketAddress() {
            return new InetSocketAddress(getInetAddress(), 1);
        }

        @Override
        public void shutdownOutput() {
            // The answers go nowhere.
        }
    }

    @BeforeEach
    void watch() {
        before = ALL.getLevel();
        ALL.setLevel(Level.ALL);
        ALL.addHandler(watcher);
    }

    @AfterEach
    void stopWatching() throws IOException {
        http.close();
        ALL.removeHandler(watcher);
        ALL.setLevel(before);
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] joined(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    private static Listener hidden(Object server, String method) throws ReflectiveOperationException {
        Method m = server.getClass().getDeclaredMethod(method, Socket.class);
        m.setAccessible(true);
        return socket -> {
            try {
                m.invoke(server, socket);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        };
    }

    // Serves a connection with the private class that a video server makes for each one.
    private static Listener connection(Object server, String method) throws ReflectiveOperationException {
        Class<?> type = Class.forName(server.getClass().getName() + "$Conn");
        Constructor<?> maker = type.getDeclaredConstructor(server.getClass(), Socket.class);
        maker.setAccessible(true);
        Method serve = type.getDeclaredMethod(method);
        serve.setAccessible(true);
        return socket -> {
            try {
                serve.invoke(maker.newInstance(server, socket));
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        };
    }

    private static Response answer(Request q) {
        try {
            if (WebSocket.isUpgrade(q)) {
                return WebSocket.accept(q, new String[] {"chat"}, LIMIT, ws -> {
                    WebSocket.Message m = ws.read();
                    while (m != null) {
                        ws.sendText(m.asText());
                        m = ws.read();
                    }
                });
            }
            String type = String.valueOf(q.contentType());
            if (type.startsWith("multipart/")) {
                Multipart parts = new Multipart(q.bodyStream(), Multipart.boundary(type));
                Multipart.Part part = parts.next();
                while (part != null) {
                    part.transferTo(OutputStream.nullOutputStream());
                    part = parts.next();
                }
                return Response.text(200, "read");
            }
            q.cookies();
            return Response.text(200, q.form() + q.query("a", ""));
        } catch (Multipart.FormatException e) {
            return Response.text(400, e.getMessage());
        } catch (IOException e) {
            throw new HttpException(400, "cut off");
        }
    }

    private static byte[] masked(int type, byte[] body) {
        byte[] head = body.length < 126 ? new byte[] {(byte) type, (byte) (0x80 | body.length)}
                : new byte[] {(byte) type, (byte) (0x80 | 126), (byte) (body.length >> 8), (byte) body.length};
        return joined(head, new byte[4], body);
    }

    private static byte[] http2(int type, byte[] body) {
        return joined(new byte[] {(byte) (body.length >> 16), (byte) (body.length >> 8), (byte) body.length, (byte) type, (byte) (type >> 8)},
                ByteBuffer.allocate(4).putInt(type >> 16).array(), body);
    }

    private static byte[] rtmp(int type, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {3, 0, 0, 0, (byte) (body.length >> 16), (byte) (body.length >> 8), (byte) body.length, (byte) type, 1, 0, 0, 0});
        for (int at = 0; at < body.length; at += RTMP_CHUNK_BYTES) {
            if (at > 0) {
                out.write(0xc3);
            }
            out.write(body, at, Math.min(RTMP_CHUNK_BYTES, body.length - at));
        }
        return out.toByteArray();
    }

    private static byte[] mqtt(int type, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(type);
        int left = body.length;
        do {
            out.write(left % 128 | (left > 127 ? 0x80 : 0));
            left /= 128;
        } while (left > 0);
        out.writeBytes(body);
        return out.toByteArray();
    }

    private static byte[] voice(int type, byte[] body) {
        return ByteBuffer.allocate(6 + body.length).putShort((short) type).putInt(body.length).put(body).array();
    }

    private static List<Message> texts(String... texts) {
        return Stream.of(texts).map(t -> new Message(0, ascii(t))).toList();
    }

    private static Wire.Writer fields() {
        return new Wire.Writer();
    }

    private static List<Talk> web(HttpServer server) throws Exception {
        List<Talk> out = new ArrayList<>();
        Listener http = hidden(server, "serve");
        out.add(new Talk("web requests", NOTHING, texts("GET /a?a=c%20d HTTP/1.1\r\nHost: x\r\nCookie: a=b; c=d\r\n\r\n",
                "POST /form HTTP/1.1\r\nHost: x\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: 7\r\n\r\na=1&b=2",
                "PUT /up HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nContent-Type: multipart/form-data; boundary=b\r\n\r\n",
                "2f\r\n--b\r\nContent-Disposition: form-data; name=\"f\"\r\n\r\n\r\n8\r\nx\r\n--b--\r\n0\r\n\r\n"), (type, body) -> body, http));
        List<Message> chat = List.of(new Message(0x81, ascii("hello")), new Message(0x01, ascii("one ")), new Message(0x80, ascii("message")), new Message(0x82, new byte[200]),
                new Message(0x89, ascii("ping")), new Message(0x8a, NOTHING), new Message(0x88, new byte[] {3, (byte) 0xe8, 'b', 'y', 'e'}));
        out.add(new Talk("web sockets", ascii("GET /ws HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Protocol: chat\r\n\r\n"), chat, BrokenConversationTest::masked, http));
        byte[] fields = Hpack.encode(List.of(new Hpack.Field(":method", "POST"), new Hpack.Field(":path", "/x"), new Hpack.Field(":scheme", "http"), new Hpack.Field(":authority", "x")));
        List<Message> frames = List.of(new Message(4, new byte[] {0, 3, 0, 0, 0, 100, 0, 4, 0, 1, 0, 0}), new Message(8, new byte[] {0, 0, 1, 0}), new Message(1 << 16 | 4 << 8 | 1, fields),
                new Message(1 << 16, ascii("some data")), new Message(1 << 16 | 8, new byte[] {0, 0, 1, 0}), new Message(1 << 16 | 1 << 8, ascii("the end")),
                new Message(3 << 16 | 1, java.util.Arrays.copyOf(fields, 3)), new Message(3 << 16 | 4 << 8 | 9, java.util.Arrays.copyOfRange(fields, 3, fields.length)),
                new Message(3 << 16 | 2, new byte[] {0, 0, 0, 0, 1}), new Message(3 << 16 | 3, new byte[] {0, 0, 0, 8}), new Message(6, new byte[8]), new Message(1 << 8 | 4, NOTHING),
                new Message(7, new byte[8]));
        out.add(new Talk("HTTP/2 connections", ascii("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"), frames, BrokenConversationTest::http2, socket -> Http2.serve(socket, stream -> {
            byte[] body = stream.input().readAllBytes();
            stream.sendHeaders(List.of(new Hpack.Field(":status", "200")), false);
            stream.sendData(body, 0, body.length, true);
        })));
        return out;
    }

    private static List<Talk> media() throws Exception {
        List<Talk> out = new ArrayList<>();
        byte[] settings = HexFormat.of().parseHex("17000000000164001fffe100046764001f01000268ee");
        List<Message> camera = List.of(new Message(1, new byte[] {0, 0, 0, (byte) 128}), new Message(20, Amf.encode("connect", 1.0, Map.of("app", "live", "tcUrl", "rtmp://h/live"))),
                new Message(20, Amf.encode("createStream", 3.0, null)), new Message(20, Amf.encode("publish", 4.0, null, "cam", "live")), new Message(9, settings),
                new Message(8, new byte[] {(byte) 0xaf, 0, 0x12, 0x10}), new Message(9, joined(new byte[] {0x17, 1, 0, 0, 0, 0, 0, 0, 5}, new byte[] {0x65, 1, 2, 3, 4})),
                new Message(8, new byte[] {(byte) 0xaf, 1, 1, 2, 3}), new Message(18, Amf.encode("@setDataFrame", "onMetaData", Map.of("width", 640.0))), new Message(3, new byte[4]),
                new Message(20, Amf.encode("FCUnpublish", 5.0, null, "cam")), new Message(20, Amf.encode("deleteStream", 6.0, null, 1.0)));
        byte[] opening = new byte[1 + 2 * RTMP_HANDSHAKE_BYTES];
        opening[0] = 3;
        Listener rtmp = connection(new RtmpServer(new Registry()), "run");
        out.add(new Talk("RTMP cameras", opening, camera, BrokenConversationTest::rtmp, socket -> {
            try {
                rtmp.serve(socket);
            } catch (IllegalArgumentException e) {
                // The server ends the connection of a camera whose settings it cannot read.
                throw new IOException(e);
            }
        }));
        String sdp = "v=0\r\ns=cam\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=control:trackID=0\r\n";
        List<Message> requests = texts("OPTIONS rtsp://h/live/cam RTSP/1.0\r\nCSeq: 1\r\n\r\n",
                "ANNOUNCE rtsp://h/live/cam RTSP/1.0\r\nCSeq: 2\r\nContent-Type: application/sdp\r\nContent-Length: " + sdp.length() + "\r\n\r\n" + sdp,
                "SETUP rtsp://h/live/cam/trackID=0 RTSP/1.0\r\nCSeq: 3\r\nTransport: RTP/AVP/TCP;unicast;interleaved=0-1;mode=record\r\n\r\n",
                "RECORD rtsp://h/live/cam RTSP/1.0\r\nCSeq: 4\r\n\r\n", "$\u0000\u0000\u0010\u0000`\u0000\u0001\u0000\u0000\u0000\u0001\u0000\u0000\u0000\u0005e\u0001\u0002\u0003",
                "DESCRIBE rtsp://h/live/cam RTSP/1.0\r\nCSeq: 5\r\n\r\n", "PLAY rtsp://h/live/cam RTSP/1.0\r\nCSeq: 6\r\n\r\n", "TEARDOWN rtsp://h/live/cam RTSP/1.0\r\nCSeq: 7\r\n\r\n");
        out.add(new Talk("RTSP cameras", NOTHING, requests, (type, body) -> body, connection(new RtspServer(new Registry()), "serve")));
        return out;
    }

    private static List<Talk> messages(Broker broker, Mumble voice) throws Exception {
        List<Talk> out = new ArrayList<>();
        byte[] connect = joined(new byte[] {0, 4}, ascii("MQTT"), new byte[] {4, (byte) 0xc2, 0, 60, 0, 1, 'c', 0, 1, 'u', 0, 1, 'p'});
        List<Message> packets = List.of(new Message(0x10, connect), new Message(0x82, new byte[] {0, 1, 0, 3, 'a', '/', '#', 1}), new Message(0x30, joined(new byte[] {0, 3}, ascii("a/bhi"))),
                new Message(0x32, joined(new byte[] {0, 3}, ascii("a/b"), new byte[] {0, 2, 'h'})), new Message(0x34, joined(new byte[] {0, 3}, ascii("a/b"), new byte[] {0, 3, 'h'})),
                new Message(0x62, new byte[] {0, 3}), new Message(0xa2, new byte[] {0, 4, 0, 3, 'a', '/', '#'}), new Message(0xc0, NOTHING), new Message(0xe0, NOTHING));
        out.add(new Talk("MQTT clients", NOTHING, packets, BrokenConversationTest::mqtt, hidden(broker, "handle")));
        List<Message> spoken = new ArrayList<>(List.of(new Message(0, fields().uint(1, 66790).str(2, "test").toByteArray()), new Message(2, fields().str(1, "boss").str(2, "p").uint(5, 1).toByteArray())));
        spoken.addAll(List.of(new Message(3, fields().uint(1, 7).toByteArray()), new Message(7, fields().uint(2, 0).str(3, "Room").str(5, "text").toByteArray()),
                new Message(9, fields().uint(1, 1).uint(5, 1).uint(9, 1).str(14, "note").toByteArray()), new Message(11, fields().uint(3, 0).str(5, "hello").toByteArray()),
                new Message(1, new byte[] {(byte) 0x80, 1, 3, 1, 2, 3}), new Message(19, fields().uint(1, 1).bytes(2, fields().uint(1, 1).uint(2, 0).toByteArray()).toByteArray()),
                new Message(20, fields().uint(1, 0).toByteArray()), new Message(22, fields().uint(1, 1).toByteArray()), new Message(15, NOTHING), new Message(23, fields().uint(1, 1).uint(3, 0).toByteArray()),
                new Message(14, fields().uint(1, 1).str(2, "boss").toByteArray()), new Message(13, fields().uint(1, 0).uint(5, 1).toByteArray()), new Message(10, fields().uint(2, 1).toByteArray()),
                new Message(18, NOTHING), new Message(8, fields().uint(1, 1).str(3, "bye").toByteArray()), new Message(6, fields().uint(1, 1).toByteArray())));
        out.add(new Talk("voice clients", NOTHING, spoken, BrokenConversationTest::voice, hidden(voice, "serveConn")));
        return out;
    }

    private static byte[] conversation(Talk talk, Random random) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(talk.opening());
        // The first messages stay whole more often, because damage there ends most connections.
        int whole = random.nextInt(talk.messages().size() + 1);
        for (int i = 0; i < talk.messages().size() + random.nextInt(3); i++) {
            Message m = talk.messages().get(i < whole ? i : random.nextInt(talk.messages().size()));
            byte[] body = i < whole ? m.body() : BrokenInputTest.damaged(m.body(), talk.messages().get(random.nextInt(talk.messages().size())).body(), random);
            byte[] framed = talk.framing().frame(m.type(), body);
            out.writeBytes(random.nextInt(20) == 0 ? BrokenInputTest.damaged(framed, body, random) : framed);
        }
        return out.toByteArray();
    }

    private void tryOne(Talk talk, byte[] sent) {
        assertTimeoutPreemptively(SLOWEST, () -> {
            try (Socket socket = new Finished(sent)) {
                talk.listener().serve(socket);
            } catch (IOException e) {
                return;
            } catch (Throwable t) {
                unexpected.add(t);
            }
        }, () -> talk.name() + " did not end after " + shown(sent));
        if (!unexpected.isEmpty()) {
            Throwable first = unexpected.peek();
            unexpected.clear();
            throw new AssertionError(talk.name() + " broke with " + first + " on " + shown(sent), first);
        }
    }

    private static String shown(byte[] sent) {
        return HexFormat.of().formatHex(sent);
    }

    private void tryAll(Talk talk) {
        ByteArrayOutputStream whole = new ByteArrayOutputStream();
        whole.writeBytes(talk.opening());
        talk.messages().forEach(m -> whole.writeBytes(talk.framing().frame(m.type(), m.body())));
        tryOne(talk, whole.toByteArray());
        Random random = new Random(SEED);
        for (int i = 0; i < TRIES; i++) {
            tryOne(talk, conversation(talk, random));
        }
    }

    @TestFactory
    Stream<DynamicTest> damagedConversationsEndAsExpected() throws Exception {
        http = HttpServer.plain("127.0.0.1", 0, BrokenConversationTest::answer, () -> LIMIT, ConnectionGuard.uncapped());
        List<Talk> all = new ArrayList<>(web(http));
        all.addAll(media());
        Mumble voice = new Mumble("Test", (user, password, remote) -> new Mumble.Identity(user, Set.of("Blue"), user.equals("boss")), 100, "");
        all.addAll(messages(new Broker(), voice));
        assertTrue(all.size() == 7, "a protocol is missing");
        return all.stream().map(t -> DynamicTest.dynamicTest(t.name(), () -> tryAll(t)));
    }
}
