package org.jtak.http;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

import org.jtak.net.ConnectionGuard;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpServerTest {
    private static final int MAX_BODY_BYTES = 1000;
    private static final int MAX_MESSAGE_BYTES = 70_000;
    private static final int TIMEOUT_MS = 10_000;
    private static final String CLOSE = "Host: a\r\nConnection: close\r\n\r\n";
    private static HttpServer server;

    @BeforeAll
    static void start() throws Exception {
        server = HttpServer.plain("127.0.0.1", 0, HttpServerTest::answer, () -> MAX_BODY_BYTES, ConnectionGuard.uncapped());
        server.start();
    }

    @AfterAll
    static void stop() throws Exception {
        server.close();
    }

    private static Response answer(Request q) {
        return switch (q.path) {
            case "/echo" -> echo(q);
            case "/ignored" -> Response.ok("ignored");
            case "/nothing" -> null;
            case "/broken" -> throw new IllegalStateException("broken on purpose");
            case "/refused" -> throw new HttpException(409, "refused on purpose");
            case "/file" -> file(q);
            case "/stream" -> streamed();
            case "/socket" -> WebSocket.accept(q, new String[] {"tak", "cot"}, MAX_MESSAGE_BYTES, HttpServerTest::echoMessages);
            default -> Response.text(404, "no page");
        };
    }

    private static Response echo(Request q) {
        try {
            return Response.ok(q.method + " " + q.query + " " + new String(q.body(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            return Response.text(400, "unreadable: " + e.getMessage());
        }
    }

    private static Response file(Request q) {
        try {
            Response r = new Response(200);
            r.file = Files.writeString(Files.createTempFile("jtak-http", ".txt"), "0123456789");
            r.file.toFile().deleteOnExit();
            if (q.query("from") != null) {
                r.fileOffset = Long.parseLong(q.query("from"));
                r.fileLength = Long.parseLong(q.query("count"));
            }
            return r;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static Response streamed() {
        Response r = new Response(200);
        r.writer = out -> out.write("streamed".getBytes(StandardCharsets.UTF_8));
        return r;
    }

    private static void echoMessages(WebSocket socket) throws IOException {
        WebSocket.Message m;
        while ((m = socket.read()) != null) {
            if (m.text()) {
                socket.sendText(m.asText());
            } else {
                socket.sendBinary(m.data());
            }
        }
    }

    private static Socket connect() throws IOException {
        Socket s = new Socket("127.0.0.1", server.port());
        s.setSoTimeout(TIMEOUT_MS);
        return s;
    }

    /** Sends raw text on one connection and returns everything the server sends until it closes. */
    private static String raw(String request) throws IOException {
        try (Socket s = connect()) {
            s.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            s.shutdownOutput();
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void expect(String request, String... parts) throws IOException {
        String got = raw(request);
        for (String part : parts) {
            assertTrue(got.contains(part), part + " is missing from " + got + " for " + request);
        }
    }

    @Test
    void severalRequestsShareAConnection() throws Exception {
        String got = raw("\r\nGET /echo?a=1&b=&&c HTTP/1.1\r\nHost: a\r\n\r\nPOST /ignored HTTP/1.1\r\nHost: a\r\nContent-Length: 5\r\n\r\n12345GET /nothing HTTP/1.1\r\n" + CLOSE);
        assertTrue(got.contains("GET {a=[1], b=[], c=[]}"), got);
        assertTrue(got.contains("ignored") && got.contains("404"), got);
        expect("GET /echo HTTP/1.0\r\n\r\n", "200 OK", "Connection: close");
        expect("GET /echo HTTP/1.0\r\nConnection: keep-alive\r\n\r\nGET /missing HTTP/1.0\r\n\r\n", "200 OK", "no page");
    }

    @Test
    void malformedRequestsAreRefused() throws Exception {
        StringBuilder many = new StringBuilder();
        for (int i = 0; i <= 100; i++) {
            many.append("X-").append(i).append(": 1\r\n");
        }
        for (String head : List.of("GET /echo\r\n\r\n", "GET /echo HTTP/2\r\n\r\n", "GET echo HTTP/1.1\r\n" + CLOSE, "GET /echo HTTP/1.1\r\nno colon\r\n\r\n",
                "GET /echo HTTP/1.1\r\n: empty\r\n\r\n", "GET /echo HTTP/1.1\r\nContent-Length : 5\r\n\r\n", "GET /echo HTTP/1.1\r\nX-A: 1\r\n folded: 1\r\n\r\n",
                "POST /echo HTTP/1.1\r\nContent-Length: +5\r\n\r\n12345", "POST /echo HTTP/1.1\r\nContent-Length: -5\r\n\r\n", "POST /echo HTTP/1.1\r\nContent-Length:\r\n\r\n",
                "POST /echo HTTP/1.1\r\nContent-Length: 99999999999999999999\r\n\r\n", "POST /echo HTTP/1.1\r\nContent-Length: 5\r\nContent-Length: 5\r\n\r\n12345",
                "POST /echo HTTP/1.1\r\nTransfer-Encoding: gzip\r\n\r\n", "POST /echo HTTP/1.1\r\nTransfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\n",
                "GET /%zz HTTP/1.1\r\n" + CLOSE, "GET /echo?a=%zz HTTP/1.1\r\n" + CLOSE)) {
            expect(head, "400 Bad Request");
        }
        expect("GET /echo HTTP/1.1\r\n" + many + "\r\n", "431 Request Header Fields Too Large");
        assertEquals("", raw("GET /echo HTTP/1.1\r\nHost"), "a cut header was answered");
        assertEquals("", raw("GET /" + "a".repeat(20_000)), "an endless line was answered");
        assertEquals("", raw(""));
        assertEquals("", raw("\r\n"));
    }

    @Test
    void bodiesAreReadInEveryForm() throws Exception {
        String chunked = "POST /echo HTTP/1.1\r\nTransfer-Encoding: chunked\r\n" + CLOSE;
        expect(chunked + "3;note=1\r\nabc\r\nA\r\n0123456789\r\n0\r\nTrailer: 1\r\n\r\n", "abc0123456789");
        for (String bad : List.of("zz\r\n", "-1\r\n", "3\r\nabcdef\r\n0\r\n\r\n", "3\r\nab", "0\r\n" + "T: 1\r\n".repeat(101) + "\r\n")) {
            expect(chunked + bad, "400 Bad Request");
        }
        expect("POST /echo HTTP/1.1\r\nContent-Length: 9\r\n" + CLOSE + "short", "400 Bad Request", "body ended early");
        expect("POST /echo HTTP/1.1\r\nContent-Length: 1001\r\n" + CLOSE + "x".repeat(1001), "413 Payload Too Large");
        expect(chunked + "3E9\r\n" + "x".repeat(1001) + "\r\n0\r\n\r\n", "413 Payload Too Large");
        expect("POST /echo HTTP/1.1\r\nExpect: 100-continue\r\nContent-Length: 2\r\n" + CLOSE + "ok", "100 Continue", "ok");
        expect("POST /echo HTTP/1.1\r\nExpect: 100-continue\r\nContent-Length: 5000\r\n" + CLOSE, "413 Payload Too Large");
        expect("POST /ignored HTTP/1.1\r\nContent-Length: 2000000\r\nHost: a\r\n\r\n" + "x".repeat(1_500_000), "ignored", "Connection: close");
    }

    @Test
    void failuresAndFilesAreAnswered() throws Exception {
        expect("GET /broken HTTP/1.1\r\n" + CLOSE, "500 Internal Server Error", "internal server error");
        expect("GET /refused HTTP/1.1\r\n" + CLOSE, "409 Conflict", "refused on purpose");
        expect("GET /file HTTP/1.1\r\n" + CLOSE, "0123456789");
        expect("GET /file?from=2&count=3 HTTP/1.1\r\n" + CLOSE, "\r\n\r\n234");
        expect("GET /stream HTTP/1.1\r\n" + CLOSE, "streamed");
        assertFalse(raw("HEAD /file HTTP/1.1\r\n" + CLOSE).contains("0123"));
        for (Map.Entry<Integer, String> e : Map.of(301, "Moved Permanently", 304, "Not Modified", 405, "Method Not Allowed", 410, "Gone",
                415, "Unsupported Media Type", 429, "Too Many Requests", 501, "Not Implemented", 777, "Status").entrySet()) {
            assertEquals(e.getValue(), HttpServer.reason(e.getKey()));
        }
    }

    private static final String HANDSHAKE = "GET /socket HTTP/1.1\r\nHost: tak.example\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
            + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n";

    @Test
    void socketHandshakesAreChecked() throws Exception {
        expect("GET /socket HTTP/1.1\r\n" + CLOSE, "426");
        expect(HANDSHAKE.replace("Version: 13", "Version: 8") + "\r\n", "400 Bad Request", "Sec-WebSocket-Version: 13");
        expect(HANDSHAKE + "\r\n", "101 Switching Protocols", "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=");
        expect(HANDSHAKE + "Sec-WebSocket-Protocol: other, cot\r\n\r\n", "Sec-WebSocket-Protocol: cot");
        for (String good : List.of("Origin: https://tak.example", "Origin: https://TAK.example\r\nSec-Fetch-Site: same-origin", "Origin: null\r\nSec-Fetch-Site: none", "Origin: null", "Origin:")) {
            expect(HANDSHAKE + good + "\r\n\r\n", "101 Switching Protocols");
        }
        for (String bad : List.of("Origin: https://evil.example", "Origin: https://tak.example:8443", "Sec-Fetch-Site: cross-site", "Sec-Fetch-Site: same-site")) {
            expect(HANDSHAKE + bad + "\r\n\r\n", "403 Forbidden");
        }
        expect(HANDSHAKE.replace("Host: tak.example\r\n", "") + "Origin: https://tak.example\r\n\r\n", "403 Forbidden");
    }

    private static byte[] frame(int first, byte[] data) {
        ByteBuffer b = ByteBuffer.allocate(data.length + 14).put((byte) first);
        if (data.length < 126) {
            b.put((byte) (0x80 | data.length));
        } else if (data.length < 65_536) {
            b.put((byte) (0x80 | 126)).putShort((short) data.length);
        } else {
            b.put((byte) (0x80 | 127)).putLong(data.length);
        }
        byte[] mask = {1, 2, 3, 4};
        b.put(mask);
        for (int i = 0; i < data.length; i++) {
            b.put((byte) (data[i] ^ mask[i & 3]));
        }
        return java.util.Arrays.copyOf(b.array(), b.position());
    }

    /** Opens a socket, sends raw frames and returns what follows the handshake. */
    private static DataInputStream frames(Socket s, byte[]... frames) throws IOException {
        s.getOutputStream().write((HANDSHAKE + "\r\n").getBytes(StandardCharsets.US_ASCII));
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (byte[] f : frames) {
            all.writeBytes(f);
        }
        s.getOutputStream().write(all.toByteArray());
        InputStream in = s.getInputStream();
        StringBuilder head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            head.append((char) in.read());
        }
        return new DataInputStream(in);
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    @Test
    void socketMessagesOfEverySizeComeBack() throws Exception {
        for (int size : new int[] {0, 125, 126, 65_536}) {
            byte[] data = "x".repeat(size).getBytes(StandardCharsets.US_ASCII);
            try (Socket s = connect()) {
                DataInputStream in = frames(s, frame(0x82, data));
                assertEquals(0x82, in.readUnsignedByte());
                long length = in.readUnsignedByte();
                if (length == 126) {
                    length = in.readUnsignedShort();
                } else if (length == 127) {
                    length = in.readLong();
                }
                assertEquals(size, length);
                assertArrayEquals(data, in.readNBytes(size));
            }
        }
        try (Socket s = connect()) {
            DataInputStream in = frames(s, frame(0x01, ascii("he")), frame(0x89, ascii("ping")), frame(0x8a, new byte[0]), frame(0x00, ascii("l")), frame(0x80, ascii("lo")),
                    frame(0x88, new byte[] {0x03, (byte) 0xe8}));
            assertEquals("\u008a\u0004ping\u0081\u0005hello\u0088\u0002\u0003\u00e8", new String(in.readAllBytes(), StandardCharsets.ISO_8859_1));
        }
    }

    @Test
    void brokenSocketFramesCloseTheConnection() throws Exception {
        byte[] unmasked = {(byte) 0x81, 1, 'a'};
        byte[] negative = ByteBuffer.allocate(10).put((byte) 0x82).put((byte) 0xff).putLong(-1).array();
        byte[] half = frame(0x02, new byte[MAX_MESSAGE_BYTES / 2 + 1]);
        Map<String, byte[][]> wrong = Map.of("an unmasked frame", new byte[][] {unmasked}, "reserved bits", new byte[][] {frame(0xc1, ascii("a"))},
                "an unknown kind", new byte[][] {frame(0x83, ascii("a"))}, "a lone continuation", new byte[][] {frame(0x80, ascii("a"))},
                "a message inside a message", new byte[][] {frame(0x01, ascii("a")), frame(0x81, ascii("b"))});
        for (Map.Entry<String, byte[][]> e : wrong.entrySet()) {
            assertEquals(WebSocket.CLOSE_PROTOCOL_ERROR, closeCode(e.getValue()), e.getKey());
        }
        assertEquals(WebSocket.CLOSE_TOO_BIG, closeCode(negative));
        assertEquals(WebSocket.CLOSE_TOO_BIG, closeCode(frame(0x82, new byte[MAX_MESSAGE_BYTES + 1])));
        assertEquals(WebSocket.CLOSE_TOO_BIG, closeCode(frame(0x89, new byte[126])));
        assertEquals(WebSocket.CLOSE_TOO_BIG, closeCode(half, frame(0x80, new byte[MAX_MESSAGE_BYTES / 2 + 1])));
        for (byte[] cut : List.of(new byte[] {(byte) 0x81}, new byte[] {(byte) 0x81, (byte) 0x85, 1, 2}, new byte[] {(byte) 0x81, (byte) 0x85, 1, 2, 3, 4, 5})) {
            try (Socket s = connect()) {
                DataInputStream in = frames(s, cut);
                s.shutdownOutput();
                assertTrue(in.readAllBytes().length <= 4, "a cut frame was answered with a message");
            }
        }
    }

    private static int closeCode(byte[]... frames) throws IOException {
        try (Socket s = connect()) {
            DataInputStream in = frames(s, frames);
            assertEquals(0x88, in.readUnsignedByte());
            assertEquals(2, in.readUnsignedByte());
            return in.readUnsignedShort();
        }
    }

    @Test
    void formsAreSplitIntoParts() throws Exception {
        String body = "preamble\r\n--b \t\r\nContent-Disposition: form-data; name=\"a;b\"; filename=\"x\\\"y.txt\"\r\nContent-Type: text/plain\r\nno colon\r\n\r\nfirst\r\n--b\r\n\r\nsecond\r\n--b--";
        Multipart form = new Multipart(new java.io.ByteArrayInputStream(ascii(body)), "b");
        Multipart.Part first = form.next();
        assertEquals("a;b", first.name);
        assertEquals("x\"y.txt", first.filename);
        assertEquals("text/plain", first.contentType());
        assertEquals('f', first.read());
        assertEquals(0, first.read(new byte[1], 0, 0));
        Multipart.Part second = form.next();
        assertEquals("second", new String(second.readAllBytes(), StandardCharsets.US_ASCII));
        assertEquals(-1, second.read());
        assertEquals(null, form.next());
        assertEquals(null, form.next());
        for (String bad : List.of("--b\r\n\r\nno end", "--bx\r\n\r\n", "--b\r\n" + ("A: " + "x".repeat(10_000) + "\r\n").repeat(2) + "\r\n")) {
            assertThrows(Multipart.FormatException.class, () -> {
                Multipart m = new Multipart(new java.io.ByteArrayInputStream(ascii(bad)), "b");
                m.next().readAllBytes();
            }, bad);
        }
        assertEquals("a b", Multipart.boundary("multipart/form-data; boundary=\"a b\""));
        for (String none : List.of("text/plain", "multipart/form-data", "multipart/form-data; boundary=", "multipart/form-data; boundary=" + "x".repeat(1000))) {
            assertEquals(null, Multipart.boundary(none));
        }
        assertEquals(null, Multipart.boundary(null));
    }
}
