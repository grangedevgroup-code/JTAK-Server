package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.jtak.cot.CotEvent;
import org.jtak.cot.GeoChat;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What the Telegram bridge sends, repeats and refuses, against a bot that sometimes fails. */
class TelegramAlertsTest {
    private static final int WAIT_SECONDS = 10;
    private final BlockingQueue<String> updates = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> sent = new LinkedBlockingQueue<>();
    private final AtomicInteger failures = new AtomicInteger();
    private HttpServer bot;
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        bot = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        bot.createContext("/botTOKEN9/", this::answer);
        bot.setExecutor(Thread::startVirtualThread);
        bot.start();
        live = new LiveServer(c -> c.telegram = Json.map("enabled", true, "token", "TOKEN9", "chatId", "-5", "group", "Blue",
                "apiUrl", "http://127.0.0.1:" + bot.getAddress().getPort() + "/"));
    }

    @AfterEach
    void stop() {
        live.close();
        bot.stop(0);
    }

    private void answer(HttpExchange x) throws java.io.IOException {
        String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String method = x.getRequestURI().getPath().replace("/botTOKEN9/", "");
        if (method.equals("getUpdates")) {
            try {
                String batch = updates.poll(1, TimeUnit.SECONDS);
                TelegramTest.reply(x, "{\"ok\":true,\"result\":" + (batch == null ? "[]" : batch) + "}");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        if (method.equals("sendMessage")) {
            sent.add(Json.str(Json.parseObject(body), "text", ""));
            if (failures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                TelegramTest.reply(x, "{\"ok\":false,\"description\":\"no such chat for TOKEN9\"}");
                return;
            }
        }
        TelegramTest.reply(x, "{\"ok\":true,\"result\":{\"username\":\"bot\"}}");
    }

    private static CotEvent alert(String uid, String type, String kind, boolean isCancel) {
        CotEvent e = CotEvent.create(uid, type, 60);
        e.lat = 1;
        e.lon = 2;
        e.detail.add("contact").attr("callsign", "BEA");
        var emergency = e.detail.add("emergency").attr("type", kind);
        if (isCancel) {
            emergency.attr("cancel", "true");
        }
        return e;
    }

    private void expectSent(String start) throws InterruptedException {
        String text = sent.poll(WAIT_SECONDS, TimeUnit.SECONDS);
        assertNotNull(text, start + " was never sent");
        assertTrue(text.startsWith(start), text + " was sent instead of " + start);
    }

    @Test
    void anAlertRaisedAgainAfterACancelIsSent() throws Exception {
        live.until(ADMIN, "/api/telegram", "\"bot\":\"bot\"");
        try (ServerTest.TakClient bea = live.device(BLUE, "B-1", "BEA"); ServerTest.TakClient ray = live.device(RED, "R-1", "RAY")) {
            for (int repeat = 0; repeat < 3; repeat++) {
                bea.send(alert("B-1-9-1-1", "b-a-o-tbl", "911 Alert", false).toXmlString());
            }
            expectSent("911 Alert: BEA at 1.00000, 2.00000");
            bea.send(alert("B-1-9-1-1", "b-a-o-can", "", true).toXmlString());
            expectSent("Emergency canceled: BEA");
            bea.send(alert("B-1-9-1-1", "b-a-o-tbl", "911 Alert", false).toXmlString());
            expectSent("911 Alert: BEA");
            CotEvent cancel = alert("B-1-CANCEL", "b-a-o-can", "", true);
            cancel.detail.add("link").attr("uid", "B-1-9-1-1");
            bea.send(cancel.toXmlString());
            expectSent("Emergency canceled: BEA");
            bea.send(alert("B-1-9-1-1", "b-a-o-tbl", "911 Alert", false).toXmlString());
            expectSent("911 Alert: BEA");
            bea.send(alert("B-2", "b-a-g", "", false).toXmlString());
            expectSent("Geofence breach: BEA");
            bea.send(alert("B-3", "b-a-x", "", false).toXmlString());
            expectSent("Alert: BEA");
            ray.send(alert("R-1-9-1-1", "b-a-o-tbl", "911 Alert", false).toXmlString());
            assertNull(sent.poll(1, TimeUnit.SECONDS), "another group's alert was sent");
        }
    }

    @Test
    void anAlertThatCouldNotBeSentIsTriedOnItsNextRepeat() throws Exception {
        try (ServerTest.TakClient bea = live.device(BLUE, "B-1", "BEA")) {
            failures.set(1);
            bea.send(alert("B-1-9-1-1", "b-a-o-tbl", "911 Alert", false).toXmlString());
            expectSent("911 Alert: BEA");
            live.until(ADMIN, "/api/telegram", "no such chat for TOKEN");
            live.get(ADMIN, "/api/telegram", "!TOKEN9");
            bea.send(alert("B-1-9-1-1", "b-a-o-tbl", "911 Alert", false).toXmlString());
            expectSent("911 Alert: BEA");
            live.until(ADMIN, "/api/telegram", "\"sent\":1");
            failures.set(1);
            live.expect(502, ADMIN, "POST", "/api/telegram", "", "no such chat for TOKEN");
            live.expect(200, ADMIN, "POST", "/api/telegram", "", "\"running\":true");
        }
    }

    private static String message(long id, String fields) {
        return "{\"update_id\":" + id + ",\"message\":{\"from\":{\"id\":" + id + ",\"username\":\"tina\"},\"chat\":{\"id\":-5}," + fields + "}}";
    }

    @Test
    void onlyUsefulMessagesReachTheGroup() throws Exception {
        try (ServerTest.TakClient bea = live.device(BLUE, "B-1", "BEA"); ServerTest.TakClient ray = live.device(RED, "R-1", "RAY")) {
            updates.add("{\"not\":\"a list\"}");
            updates.add("[5," + String.join(",", List.of(message(1, "\"text\":\"/start\""), message(2, "\"text\":\"  \""),
                    message(3, "\"location\":{\"latitude\":95,\"longitude\":2}"), message(4, "\"location\":{\"longitude\":2}"),
                    "{\"update_id\":5,\"message\":{\"from\":{\"id\":5,\"is_bot\":true},\"chat\":{\"id\":-5},\"text\":\"from a bot\"}}",
                    "{\"update_id\":6,\"edited_message\":{\"from\":{\"id\":6},\"chat\":{\"id\":-5},\"text\":\"edited words\"}}",
                    "{\"update_id\":7,\"edited_message\":{\"from\":{\"id\":7},\"chat\":{\"id\":-5},\"location\":{\"latitude\":3,\"longitude\":4,\"live_period\":900,\"heading\":90}}}",
                    message(8, "\"caption\":\"" + "x".repeat(3000) + "\""))) + "]");
            CotEvent place = bea.next("a-f-G-U-C", 10_000);
            assertEquals(List.of("telegram-7", "Telegram 7", "90.0"), List.of(place.uid, place.callsign(), place.detail.child("track").attr("course")));
            CotEvent chat = bea.next("b-t-f", 10_000);
            assertEquals("tina", chat.detail.child("__chat").attr("senderCallsign"));
            assertEquals(2000, chat.detail.child("remarks").text.length());
            assertNull(ray.next("b-t-f", 500), "another group received the chat");
            bea.send(GeoChat.message("BEA", "B-1", GeoChat.ALL, GeoChat.ALL, " ").toXmlString());
            CotEvent direct = GeoChat.message("BEA", "B-1", "RAY", "R-1", "only for ray");
            direct.detail.add("marti").add("dest").attr("uid", "R-1");
            bea.send(direct.toXmlString());
            assertNull(sent.poll(1, TimeUnit.SECONDS), "an empty or a private message was sent");
        }
    }

    @Test
    void savingTheSameSettingsKeepsTheBridge() throws Exception {
        live.server.telegram.apply();
        expectAlertAfter("SAME-1");
        live.server.updateConfig(Config.load(live.dir.resolve("config.json")));
        expectAlertAfter("SAME-2");
        assertEquals(Boolean.TRUE, live.server.telegram.status().get("running"));
    }

    @Test
    void theBridgeCanBeTurnedOffWhileTheBotServiceIsAway() throws Exception {
        bot.stop(0);
        ServerTest.waitFor(() -> String.valueOf(live.server.telegram.status().get("error")).isEmpty() ? "fine" : "away", "away", WAIT_SECONDS * 1000L);
        assertFalse(String.valueOf(live.server.telegram.status().get("error")).isEmpty());
        live.server.telegram.close();
        assertEquals("gone", ServerTest.waitFor(() -> Thread.getAllStackTraces().keySet().stream().anyMatch(t -> t.getName().startsWith("telegram-")) ? "running" : "gone", "gone", WAIT_SECONDS * 1000L));
    }

    private void expectAlertAfter(String uid) throws InterruptedException {
        live.server.broker.publish(new org.jtak.core.Message(alert(uid, "b-a-o-tbl", "911 Alert", false), null, java.util.Set.of("Blue")));
        expectSent("911 Alert: BEA");
    }
}
