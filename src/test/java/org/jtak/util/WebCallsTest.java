package org.jtak.util;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Stream;
import org.jtak.TestHosts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Requests to servers that stop in the middle of an answer, answer slowly or answer without end. */
@Timeout(40)
class WebCallsTest {
    private static final Duration SHORT = Duration.ofMillis(700);
    private static final Duration LONG = Duration.ofSeconds(30);
    private static final long DRIP_MS = 300;
    private static final String DRIPPED = "drip";
    private final HttpClient http = HttpClient.newHttpClient();
    private ServerSocket server;
    @TempDir
    private Path dir;

    @BeforeEach
    void start() throws IOException {
        server = new ServerSocket(0, 0, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket client = server.accept();
                    Thread.ofVirtual().start(() -> answer(client));
                } catch (IOException e) {
                    return;
                }
            }
        });
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
        http.shutdownNow();
    }

    // Answers every request of a connection by the path asked for, and stays silent after half an answer.
    private static void answer(Socket client) {
        byte[] request = new byte[4096];
        try {
            for (int n; (n = client.getInputStream().read(request)) > 0; ) {
                answer(client, new String(request, 0, n, StandardCharsets.US_ASCII).split(" ")[1]);
            }
        } catch (IOException | InterruptedException e) {
            // The client went away, which these tests cause on purpose.
            Closing.quietly(client);
        }
    }

    private static void answer(Socket client, String path) throws IOException, InterruptedException {
        switch (path) {
            case "/half" -> send(client, "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nhalf");
            case "/whole" -> send(client, "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nwhole");
            case "/slow" -> {
                send(client, "HTTP/1.1 200 OK\r\nContent-Length: " + DRIPPED.length() + "\r\n\r\n");
                for (String letter : DRIPPED.split("")) {
                    Thread.sleep(DRIP_MS);
                    send(client, letter);
                }
            }
            case "/endless" -> {
                send(client, "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n");
                while (true) {
                    send(client, "x".repeat(1 << 16));
                }
            }
            default -> assertEquals("/silent", path);
        }
    }

    private static void send(Socket client, String text) throws IOException {
        client.getOutputStream().write(text.getBytes(StandardCharsets.US_ASCII));
    }

    private HttpRequest ask(String path, Duration limit) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getLocalPort() + path)).timeout(limit).build();
    }

    @Test
    void anAnswerThatStopsHalfwayEndsTheCall() {
        String why = assertThrows(HttpTimeoutException.class, () -> WebCalls.text(http, ask("/half", SHORT))).getMessage();
        assertTrue(why.contains("did not finish its answer"), why);
        assertThrows(HttpTimeoutException.class, () -> WebCalls.file(http, ask("/half", SHORT), dir.resolve("half")));
        assertThrows(HttpTimeoutException.class, () -> WebCalls.text(http, ask("/silent", SHORT)));
    }

    @Test
    void wholeAnswersArrive() throws Exception {
        assertEquals("whole", WebCalls.text(http, ask("/whole", LONG)).body());
        assertEquals("whole", Files.readString(WebCalls.file(http, ask("/whole", LONG), dir.resolve("whole")).body()));
        try (WebCalls.Download answer = WebCalls.open(http, ask("/whole", LONG), LONG)) {
            InputStream in = answer.body();
            assertEquals('w', in.read());
            assertEquals("hole", new String(in.readAllBytes(), StandardCharsets.US_ASCII));
            assertEquals(-1, in.read());
        }
    }

    @Test
    void aStreamMayBeSlowButNotSilent() throws Exception {
        try (WebCalls.Download answer = WebCalls.open(http, ask("/slow", LONG), SHORT)) {
            InputStream in = answer.body();
            assertEquals(DRIPPED, new String(in.readAllBytes(), StandardCharsets.US_ASCII), "a slow answer was cut off");
        }
        try (WebCalls.Download answer = WebCalls.open(http, ask("/half", LONG), SHORT)) {
            InputStream in = answer.body();
            assertEquals("half", new String(in.readNBytes(4), StandardCharsets.US_ASCII));
            String why = assertThrows(HttpTimeoutException.class, in::read).getMessage();
            assertTrue(why.contains("stopped in the middle"), why);
        }
    }

    @Test
    void anEndlessTextIsRefused() {
        String why = assertThrows(IOException.class, () -> WebCalls.text(http, ask("/endless", LONG))).getMessage();
        assertTrue(why.contains("larger than"), why);
    }

    @Test
    void anInterruptedCallEndsAtOnce() {
        Thread.currentThread().interrupt();
        assertEquals("interrupted", assertThrows(IOException.class, () -> WebCalls.text(http, ask("/half", LONG))).getMessage());
        assertTrue(Thread.interrupted(), "the thread was no longer marked as interrupted");
    }

    @Test
    void aRequestWithoutATimeLimitIsRefused() {
        HttpRequest forever = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getLocalPort() + "/whole")).build();
        assertThrows(IllegalArgumentException.class, () -> WebCalls.text(http, forever));
    }

    /** Only a plugin's own web page may answer without end, so everything else has to call through here. */
    @Test
    void noOtherCodeSendsRequestsByItself() throws IOException {
        Map<String, Boolean> allowed = Map.of("WebCalls.java", true, "PluginRoutes.java", true);
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            assertEquals("", String.join(" ", files.filter(f -> f.toString().endsWith(".java") && !allowed.containsKey(f.getFileName().toString()))
                    .filter(WebCallsTest::readsAnswersItself).map(Path::toString).toList()));
        }
    }

    private static boolean readsAnswersItself(Path source) {
        try {
            return Files.readString(source).contains("BodyHandlers.");
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test
    void anAddressNobodyAnswersAtIsNamed() throws Exception {
        int closed = server.getLocalPort();
        server.close();
        for (String host : java.util.List.of("127.0.0.1", TestHosts.UNKNOWN)) {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + host + ":" + closed + "/")).timeout(LONG).build();
            String said = String.valueOf(assertThrows(IOException.class, () -> WebCalls.text(http, request)).getMessage());
            assertTrue(said.startsWith("could not connect to " + host), said);
        }
    }
}
