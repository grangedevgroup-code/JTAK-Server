package org.jtak;

import com.sun.net.httpserver.HttpServer;
import org.jtak.cot.CotEvent;
import org.jtak.cot.GeoChat;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Telegram bridge against a fake Bot API. */
class TelegramTest {
    @Test
    void chatAlertsAndLocationsCrossBothWays() throws Exception {
        LinkedBlockingQueue<String> updates = new LinkedBlockingQueue<>();
        LinkedBlockingQueue<Map<String, Object>> sent = new LinkedBlockingQueue<>();
        HttpServer bot = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        bot.createContext("/botSECRET123/getMe", x -> reply(x, "{\"ok\":true,\"result\":{\"id\":1,\"is_bot\":true,\"username\":\"jtak_test_bot\"}}"));
        bot.createContext("/botSECRET123/getUpdates", x -> {
            x.getRequestBody().readAllBytes();
            String batch;
            try {
                batch = updates.poll(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                batch = null;
            }
            reply(x, "{\"ok\":true,\"result\":[" + (batch == null ? "" : batch) + "]}");
        });
        bot.createContext("/botSECRET123/sendMessage", x -> {
            sent.add(Json.parseObject(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            reply(x, "{\"ok\":true,\"result\":{}}");
        });
        bot.start();
        Path dir = Files.createTempDirectory("jtak-telegram");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = FederationTest.freePort();
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = 0;
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.multicastEnabled = false;
        c.telegram = new java.util.LinkedHashMap<>(Json.map("enabled", true, "token", "SECRET123", "chatId", "-1001",
                "apiUrl", "http://127.0.0.1:" + bot.getAddress().getPort()));
        c.save(dir.resolve("config.json"));
        System.setProperty("jtak.localAgent", "false");
        Server s = new Server(dir, "test");
        try {
            s.start();
            FederationTest.await(() -> "jtak_test_bot".equals(s.telegram.status().get("bot")), 5000);
            try (FederationTest.Tak tak = new FederationTest.Tak(c.tcpPort)) {
                tak.sa("ANDROID-1", "Alpha");
                Thread.sleep(300);
                updates.add("{\"update_id\":10,\"message\":{\"message_id\":1,\"from\":{\"id\":77,\"first_name\":\"Tina\",\"is_bot\":false},"
                        + "\"chat\":{\"id\":-1001},\"date\":1,\"text\":\"hello from telegram\"}},"
                        + "{\"update_id\":11,\"message\":{\"message_id\":2,\"from\":{\"id\":78,\"first_name\":\"Spy\",\"is_bot\":false},"
                        + "\"chat\":{\"id\":-999},\"date\":1,\"text\":\"from another chat\"}},"
                        + "{\"update_id\":12,\"message\":{\"message_id\":3,\"from\":{\"id\":77,\"first_name\":\"Tina\",\"is_bot\":false},"
                        + "\"chat\":{\"id\":-1001},\"date\":1,\"location\":{\"latitude\":45.5,\"longitude\":-122.6,\"horizontal_accuracy\":12}}}");
                CotEvent chat = null;
                CotEvent pos = null;
                long end = System.currentTimeMillis() + 8000;
                while ((chat == null || pos == null) && System.currentTimeMillis() < end) {
                    CotEvent e = tak.events.poll(500, TimeUnit.MILLISECONDS);
                    if (e == null) {
                        continue;
                    }
                    if (e.type.equals("b-t-f")) {
                        assertTrue(!e.detail.child("remarks").text.contains("another chat"), "a message from another chat came through");
                        chat = e;
                    } else if (e.uid.equals("telegram-77")) {
                        pos = e;
                    }
                }
                assertNotNull(chat, "the Telegram chat line never reached TAK");
                assertEquals("hello from telegram", chat.detail.child("remarks").text);
                assertEquals("Tina", chat.detail.child("__chat").attr("senderCallsign"));
                assertNotNull(pos, "the Telegram location never reached TAK");
                assertEquals(45.5, pos.lat, 1e-9);

                CotEvent mine = GeoChat.message("Alpha", "ANDROID-1", GeoChat.ALL, GeoChat.ALL, "copy that");
                tak.out.write(mine.toXmlString().getBytes(StandardCharsets.UTF_8));
                CotEvent alarm = CotEvent.create("ANDROID-1-9-1-1", "b-a-o-tbl", 60);
                alarm.lat = 1.25;
                alarm.lon = 2.5;
                alarm.detail.add("contact").attr("callsign", "Alpha");
                tak.out.write(alarm.toXmlString().getBytes(StandardCharsets.UTF_8));
                tak.out.flush();
                Map<String, Object> first = sent.poll(5, TimeUnit.SECONDS);
                Map<String, Object> second = sent.poll(5, TimeUnit.SECONDS);
                assertNotNull(second, "TAK chat and alerts were not both sent to Telegram");
                List<String> texts = List.of(Json.str(first, "text", ""), Json.str(second, "text", ""));
                assertTrue(texts.contains("Alpha: copy that"), texts.toString());
                assertTrue(texts.stream().anyMatch(t -> t.startsWith("911 alert: Alpha at 1.25000, 2.50000")), texts.toString());
                assertEquals("-1001", Json.str(first, "chat_id", ""));
                assertNull(sent.poll(1500, TimeUnit.MILLISECONDS), "the Telegram line was echoed back to Telegram");
            }
            assertTrue(!Json.write(s.config().publicJson()).contains("SECRET123"), "the bot token showed in public settings");
        } finally {
            s.close();
            bot.stop(0);
        }
    }

    @Test
    void aBotServiceThatAnswersBadlyIsReportedAndTriedAgain() throws Exception {
        LinkedBlockingQueue<String> answers = new LinkedBlockingQueue<>(List.of("not json", "{\"ok\":false,\"description\":\"bot SECRET123 was blocked\"}",
                "{\"ok\":true,\"result\":{}}"));
        HttpServer bot = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        bot.createContext("/", x -> {
            x.getRequestBody().readAllBytes();
            boolean isPoll = x.getRequestURI().getPath().endsWith("/getUpdates");
            String answer = isPoll ? answers.poll() : "{\"ok\":true,\"result\":{\"username\":\"slow_bot\"}}";
            if (answer == null) {
                pause();
            }
            reply(x, answer == null ? "{\"ok\":true,\"result\":[7,{\"update_id\":1}]}" : answer);
        });
        bot.start();
        Map<String, Object> settings = Json.map("enabled", true, "token", "SECRET123", "chatId", "5", "group", "Blue",
                "apiUrl", "http://127.0.0.1:" + bot.getAddress().getPort() + "/");
        java.util.Set<String> errors = java.util.concurrent.ConcurrentHashMap.newKeySet();
        try (LiveServer live = new LiveServer(c -> c.telegram = settings)) {
            FederationTest.await(() -> {
                Map<String, Object> status = live.server.telegram.status();
                errors.add(Json.str(status, "error", ""));
                return answers.isEmpty() && errors.size() > 3 && Json.str(status, "error", "").isEmpty();
            }, 20_000);
            assertEquals(java.util.Set.of("", "telegram getUpdates: HTTP 200", "telegram getUpdates: bot TOKEN was blocked",
                    "telegram getUpdates: the answer has no list of messages"), errors);
            assertEquals("slow_bot", live.server.telegram.status().get("bot"));
            Config off = Config.load(live.dir.resolve("config.json"));
            off.telegram = Json.map("enabled", false);
            live.server.updateConfig(off);
            FederationTest.await(() -> Boolean.FALSE.equals(live.server.telegram.status().get("running")), 5000);
            assertEquals("", live.server.telegram.status().get("bot"), "the old bot is still named");
            java.io.IOException refused = org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, () -> live.server.telegram.test("x"));
            assertTrue(refused.getMessage().startsWith("turn on the Telegram bridge"), refused.getMessage());
        } finally {
            bot.stop(0);
        }
    }

    // Holds an answer back a little, as a long poll does.
    private static void pause() {
        try {
            TimeUnit.MILLISECONDS.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void reply(com.sun.net.httpserver.HttpExchange x, String body) throws java.io.IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "application/json");
        x.sendResponseHeaders(200, b.length);
        x.getResponseBody().write(b);
        x.close();
    }
}
