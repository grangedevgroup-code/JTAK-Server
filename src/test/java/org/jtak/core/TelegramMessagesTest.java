package org.jtak.core;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;
import org.jtak.Config;
import org.jtak.auth.Directory;
import org.jtak.cot.CotEvent;
import org.jtak.cot.GeoChat;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which messages cross between Telegram and TAK, and what they say on the other side. */
class TelegramMessagesTest {
    private static final long CHAT = -5;
    private static final int OUTBOX = 256;
    private final Config config = new Config();
    private final Broker broker = new Broker(() -> config);
    private final List<Message> published = new CopyOnWriteArrayList<>();
    private Directory directory;
    private Telegram telegram;
    @TempDir
    private Path dir;

    @BeforeEach
    void start() throws Exception {
        directory = new Directory(dir, () -> config);
        telegram = new Telegram(broker, directory, () -> config);
        broker.addListener(published::add);
    }

    @AfterEach
    void stop() throws Exception {
        broker.shutdown();
        directory.close();
    }

    private Telegram.Run run(Object... settings) {
        Map<String, Object> all = Json.map("token", "T", "chatId", String.valueOf(CHAT));
        all.putAll(Json.map(settings));
        return telegram.new Run(all);
    }

    // What one bridge would send for these events, line by line.
    private static List<String> sent(Telegram.Run run, Message... messages) {
        for (Message m : messages) {
            run.offer(m);
        }
        List<String> lines = new ArrayList<>();
        while (!run.outbox.isEmpty()) {
            lines.add(run.outbox.remove().text());
        }
        return lines;
    }

    private static Message in(String group, CotEvent event) {
        return new Message(event, null, java.util.Set.of(group));
    }

    private static CotEvent chat(String from, String text) {
        return GeoChat.message(from, "uid-" + from, GeoChat.ALL, GeoChat.ALL, text);
    }

    private static CotEvent alert(String uid, String type) {
        return CotEvent.create(uid, type, 60);
    }

    private static Map<String, Object> from(Object... parts) {
        Map<String, Object> message = Json.map("chat", Json.map("id", CHAT), "from", Json.map("id", 9, "first_name", "Tina"));
        message.putAll(Json.map(parts));
        return message;
    }

    @Test
    void theSettingsDecideWhatGoesOut() {
        assertEquals(List.of("Al: hi", "911 alert: u1 at 0.00000, 0.00000"), sent(run(), in("Blue", chat("Al", "hi")), in("Blue", alert("u1", "b-a-o-tbl"))));
        assertEquals(List.of("Alert: u2 at 0.00000, 0.00000"), sent(run("chat", false), in("Blue", chat("Al", "hi")), in("Blue", alert("u2", "b-a-x"))));
        assertEquals(List.of("Al: hi"), sent(run("alerts", false), in("Blue", chat("Al", "hi")), in("Blue", alert("u3", "b-a-o-tbl"))));
        assertEquals(List.of(), sent(run(), in("Blue", alert("u4", "a-f-G"))), "a position was sent");
    }

    @Test
    void aBridgeForOneGroupKeepsTheOtherGroupsPrivate() {
        Message everyone = in("Blue", chat("Al", "for all"));
        everyone.everyone = true;
        assertEquals(List.of("Al: for red", "Al: for all"),
                sent(run("group", "Red"), in("Blue", chat("Al", "for blue")), in("Red", chat("Al", "for red")), everyone));
    }

    @Test
    void onlyChatForEveryoneWithWordsInItGoesOut() {
        CotEvent direct = GeoChat.message("Al", "a", "Bo", "b", "only for Bo");
        CotEvent addressed = chat("Al", "only for a device");
        addressed.detail.add("marti").add("dest").attr("callsign", "Bo");
        CotEvent wordless = chat("Al", "  ");
        CotEvent bare = CotEvent.create("x", "b-t-f", 60);
        CotEvent noRemarks = CotEvent.create("y", "b-t-f", 60);
        noRemarks.detail.add("__chat").attr("chatroom", GeoChat.ALL);
        CotEvent byCallsign = CotEvent.create("z", "b-t-f", 60);
        byCallsign.detail.add("__chat").attr("chatroom", GeoChat.ALL);
        byCallsign.detail.add("remarks").text = "named by contact";
        CotEvent nameless = CotEvent.parse(byCallsign.toXmlString());
        byCallsign.detail.add("contact").attr("callsign", "Cy");
        List<String> lines = sent(run(), in("Blue", direct), in("Blue", addressed), in("Blue", wordless), in("Blue", bare),
                in("Blue", noRemarks), in("Blue", byCallsign), in("Blue", nameless));
        assertEquals(List.of("Cy: named by contact", "TAK: named by contact"), lines);
    }

    @Test
    void anAlertGoesOutOnceUntilItIsCancelledOrChanges() {
        CotEvent cancel = alert("u1-cancel", "b-a-o-can");
        cancel.detail.add("link").attr("uid", "u1");
        CotEvent linked = alert("u5", "b-a-g");
        linked.detail.add("link").attr("uid", "u1");
        Telegram.Run run = run();
        assertEquals(1, sent(run, in("Blue", alert("u1", "b-a-o-tbl")), in("Blue", alert("u1", "b-a-o-tbl"))).size(), "a repeat was sent");
        assertEquals(1, sent(run, in("Blue", linked)).size());
        assertEquals(0, sent(run, in("Blue", alert("u1", "b-a-o-tbl"))).size(), "an alert that only links to another one ended it");
        assertEquals(1, sent(run, in("Blue", alert("u1", "b-a-o-pan"))).size(), "a changed alert was not sent");
        sent(run, in("Blue", cancel));
        assertEquals(1, sent(run, in("Blue", alert("u1", "b-a-o-pan"))).size(), "an alert after a cancel was not sent");
    }

    @Test
    void anAlertThatDidNotFitGoesOutWithItsNextRepeat() {
        Telegram.Run run = run();
        IntStream.range(0, OUTBOX).forEach(i -> run.offer(in("Blue", chat("Al", "line " + i))));
        run.offer(in("Blue", alert("late", "b-a-o-tbl")));
        assertEquals(OUTBOX, sent(run).size());
        assertEquals(List.of("911 alert: late at 0.00000, 0.00000"), sent(run, in("Blue", alert("late", "b-a-o-tbl"))));
    }

    @Test
    void manyAlertsAtOnceStayRemembered() {
        Telegram.Run run = run();
        for (int i = 0; i <= 1100; i++) {
            assertEquals(1, sent(run, in("Blue", alert("many-" + i, "b-a-o-tbl"))).size());
        }
        assertEquals(List.of(), sent(run, in("Blue", alert("many-0", "b-a-o-tbl"))), "a recent alert was forgotten");
    }

    @Test
    void onlyPeopleInTheChosenChatReachTheMap() {
        telegram.handle(run(), from("chat", Json.map("id", 77), "text", "from another chat"));
        telegram.handle(run(), from("from", Map.of(), "text", "from nobody"));
        telegram.handle(run(), from("from", Json.map("id", 1, "is_bot", true), "text", "from a bot"));
        telegram.handle(run(), from("text", "/start"));
        telegram.handle(run(), from("text", " "));
        telegram.handle(run("chat", false), from("text", "chat is off"));
        telegram.handle(run("locations", false), from("location", Json.map("latitude", 1, "longitude", 2)));
        telegram.handle(run(), from("location", Json.map("latitude", 91, "longitude", 2)));
        telegram.handle(run(), from("location", Json.map("longitude", 2)));
        assertEquals(0, published.size());
        telegram.handle(run(), from("caption", "a picture"));
        telegram.handle(run("group", "Red"), from("text", "x".repeat(2500)));
        assertEquals("a picture", published.getFirst().event.detail.child("remarks").text);
        assertTrue(published.getFirst().everyone);
        assertEquals("x".repeat(2000), published.getLast().event.detail.child("remarks").text);
        assertEquals(java.util.Set.of("Red"), published.getLast().groups);
        assertTrue(!published.getLast().everyone, "a line for one group went to everyone");
    }

    @Test
    void sharedLocationsKeepTheirDetails() {
        telegram.handle(run(), from("location", Json.map("latitude", 1.5, "longitude", 2.5, "live_period", 1_000_000, "heading", 90, "horizontal_accuracy", 7)));
        telegram.handle(run(), from("location", Json.map("latitude", 1.5, "longitude", 2.5)));
        CotEvent live = published.getFirst().event;
        CotEvent pin = published.getLast().event;
        assertEquals("telegram-9", live.uid);
        assertEquals(7, live.ce);
        assertEquals("90.0", live.detail.child("track").attr("course"));
        assertEquals(86_400, java.time.Duration.between(live.time, live.stale).toSeconds());
        assertEquals(600, java.time.Duration.between(pin.time, pin.stale).toSeconds());
        assertEquals(null, pin.detail.child("track"));
        assertEquals(List.of(), sent(run(), published.toArray(Message[]::new)), "a Telegram position was echoed");
    }

    @Test
    void anAlertThatGoesOnIsSentAgainAfterAWhile() {
        java.time.Instant start = java.time.Instant.parse("2026-01-01T00:00:00Z");
        Telegram.Run run = run();
        telegram.clock = java.time.InstantSource.fixed(start);
        for (int i = 0; i < 1000; i++) {
            assertEquals(1, sent(run, in("Blue", alert("a-" + i, "b-a-o-tbl"))).size());
        }
        assertEquals(List.of(), sent(run, in("Blue", alert("a-1", "b-a-o-tbl"))));
        telegram.clock = java.time.InstantSource.fixed(start.plus(java.time.Duration.ofMinutes(5)));
        assertEquals(1, sent(run, in("Blue", alert("a-1", "b-a-o-tbl"))).size(), "an alert that goes on was sent only once");
        assertEquals(List.of(), sent(run, in("Blue", alert("a-1", "b-a-o-tbl"))));
        assertEquals(1, sent(run, in("Blue", alert("b-1", "b-a-o-tbl"))).size());
    }

    @Test
    void theBridgeRunsOnlyWithATokenAndAChat() {
        for (Map<String, Object> incomplete : List.of(Json.map(), Json.map("enabled", true), Json.map("enabled", true, "token", "T"), Json.map("enabled", true, "token", " ", "chatId", "5"),
                Json.map("enabled", true, "token", "T", "chatId", " "), Json.map("token", "T", "chatId", "5"))) {
            config.telegram = incomplete;
            telegram.apply();
            assertEquals(false, telegram.status().get("running"), incomplete.toString());
        }
        for (String group : List.of("", "a\nb", "Made up")) {
            config.telegram = Json.map("enabled", true, "token", "T", "chatId", "5", "group", group, "apiUrl", "http://127.0.0.1:1");
            telegram.apply();
            telegram.apply();
            assertEquals(true, telegram.status().get("running"));
            assertEquals(group.equals("Made up"), directory.groupNames().contains(group));
        }
        config.telegram = Json.map();
        telegram.apply();
        assertEquals(false, telegram.status().get("running"));
    }

    @Test
    void theServiceIsTelegramUnlessAnotherIsNamed() throws Exception {
        assertEquals("https://api.telegram.org/botT/", Telegram.api(run()));
        assertEquals("http://127.0.0.1:1/x/botT/", Telegram.api(run("apiUrl", "http://127.0.0.1:1/x/")));
        Telegram.Run stopped = run("apiUrl", "http://127.0.0.1:1");
        stopped.stop = true;
        telegram.poll(stopped);
        assertEquals("", stopped.error(), "a bridge that was stopped asked for messages");
    }

    @Test
    void aBotThatDoesNotSayItsNameStillWorks() throws Exception {
        com.sun.net.httpserver.HttpServer bot = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        Telegram.Run run = run("apiUrl", "http://127.0.0.1:" + bot.getAddress().getPort());
        List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        bot.createContext("/", x -> {
            String method = x.getRequestURI().getPath().replaceFirst(".*/", "");
            asked.add(method);
            run.stop = asked.size() == 4;
            byte[] answer = ("{\"ok\":true,\"result\":" + (method.equals("getMe") ? "\"soon\"" : "[]") + "}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, answer.length);
            x.getResponseBody().write(answer);
            x.close();
        });
        bot.start();
        try {
            telegram.poll(run);
        } finally {
            bot.stop(0);
        }
        assertEquals(List.of("getMe", "getUpdates", "getMe", "getUpdates"), asked);
        assertEquals(List.of("", ""), List.of(run.botName, run.error()));
    }

    @Test
    void theSameFaultIsWrittenToTheLogOnce() {
        try (org.jtak.util.KeptLog log = new org.jtak.util.KeptLog(Telegram.class)) {
            String before = "";
            for (String error : List.of("no answer", "no answer", "refused", "no answer")) {
                before = Telegram.logged(error, before);
            }
            assertEquals(List.of(2L, 1L), List.of(log.count("Telegram bridge: no answer"), log.count("Telegram bridge: refused")));
        }
    }
}
