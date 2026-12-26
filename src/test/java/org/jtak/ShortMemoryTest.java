package org.jtak;

import java.io.IOException;
import java.net.Socket;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jtak.http.HttpServer;
import org.jtak.net.StreamServer;
import org.jtak.util.HeldMemory;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.jtak.util.KeptLog;
import org.jtak.util.MemoryBudget;
import org.jtak.voice.Mumble;
import org.jtak.voice.VoiceUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What happens to devices, voice users and web requests when the memory for large messages is used up. */
class ShortMemoryTest {
    private static final Duration LONGEST_WAIT = Duration.ofSeconds(25);
    private static final int LARGE_BYTES = 100 << 10;
    private static final int CONNECTIONS = 3;
    private static final String TEXT = "x".repeat(LARGE_BYTES);
    private static final String OPENED = "<event version='2.0' uid='LARGE' type='b-m-r'><detail>" + TEXT;

    private int voicePort;
    private final KeptLog devices = new KeptLog(StreamServer.class);
    private final KeptLog voices = new KeptLog(Mumble.class);
    private final KeptLog web = new KeptLog(HttpServer.class);
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        voicePort = TestPorts.free();
        live = new LiveServer(c -> c.voice = Json.map("enabled", true, "port", voicePort));
    }

    @AfterEach
    void stop() {
        live.close();
        List.of(devices, voices, web).forEach(KeptLog::close);
    }

    private static void waitForLine(KeptLog log, String line) throws InterruptedException {
        Interruptible.pauseUntil(LONGEST_WAIT, () -> log.has(line));
        assertTrue(log.has(line), () -> line + " is missing in " + log.lines);
    }

    private Socket startUpload() throws IOException {
        Socket s = new Socket("127.0.0.1", live.config.httpPort);
        String head = "POST /oauth/token HTTP/1.1\r\nHost: x\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: " + 2 * LARGE_BYTES + "\r\n\r\n";
        s.getOutputStream().write((head + TEXT).getBytes(StandardCharsets.US_ASCII));
        return s;
    }

    @Test
    void whoeverTakesTooLongMakesRoomForOthers() throws Exception {
        try (ServerTest.TakClient device = live.connect(LiveServer.BLUE);
                VoiceUser talker = new VoiceUser(voicePort, live.server.ca.cert(), LiveServer.RED, LiveServer.PASSWORD);
                Socket upload = startUpload();
                MemoryBudget.Holding other = MemoryBudget.SERVER.holding(() -> { })) {
            device.out.write(OPENED.getBytes(StandardCharsets.US_ASCII));
            device.out.flush();
            talker.startText(2 * LARGE_BYTES, LARGE_BYTES);
            HeldMemory.assertHeldByStrangers(LARGE_BYTES);
            HeldMemory.makeOlder(CONNECTIONS, LARGE_BYTES);
            other.resize(HeldMemory.mostBytes());
            waitForLine(devices, "WARNING closing a connection because it needs too long for a large event while memory is short");
            waitForLine(voices, "WARNING closing the connection of voice user remy because a large message takes too long while memory is short");
            waitForLine(web, "WARNING closing a web connection because it needs too long for a large request while memory is short");
            assertEquals(-1, upload.getInputStream().read(), "the upload was answered");
        }
    }

    @Test
    void whatNeedsMemoryIsRefusedWhileOthersHoldIt() throws Exception {
        try (ServerTest.TakClient device = live.connect(LiveServer.BLUE);
                VoiceUser talker = new VoiceUser(voicePort, live.server.ca.cert(), LiveServer.RED, LiveServer.PASSWORD);
                MemoryBudget.Holding other = MemoryBudget.SERVER.holding(() -> { });
                ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            device.send(LiveServer.event("OLD", "a-f-G", 1, 1).replace("<contact", "<remarks>" + TEXT + "</remarks><contact"));
            live.until(LiveServer.BLUE, "/Marti/api/cot/search/OLD", "OLD");
            Interruptible.pauseUntil(LONGEST_WAIT, () -> MemoryBudget.SERVER.used() == 0);
            other.resize(HeldMemory.mostBytes());
            Future<HttpResponse<byte[]>> search = pool.submit(
                    () -> live.send(LiveServer.ADMIN, "GET", "/Marti/CotQueryServlet?hostName=127.0.0.1&port=9&uid=OLD", null));
            device.out.write(OPENED.getBytes(StandardCharsets.US_ASCII));
            device.out.flush();
            talker.startText(2 * LARGE_BYTES, LARGE_BYTES);
            live.expect(503, LiveServer.ADMIN, "GET", "/api/openapi.json", null, "the server has no memory left for this answer");
            waitForLine(devices, "WARNING closing a connection because the server has no memory left for");
            waitForLine(voices, "WARNING closing the connection of voice user remy because the server has no memory left for");
            assertEquals(503, search.get().statusCode());
            assertEquals(HeldMemory.mostBytes(), MemoryBudget.SERVER.used(), "a refused message or search still holds memory");
        }
        live.get(LiveServer.ADMIN, "/api/openapi.json", "3.1.0");
    }
}
