package org.jtak.core;

import org.jtak.Config;
import org.jtak.auth.Directory;
import org.jtak.cot.CotEvent;
import org.jtak.cot.GeoChat;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** Relays chat, alerts and shared locations between TAK and one Telegram chat through a bot. */
public final class Telegram {
    private static final int MAX_RETRY_DELAY_MS = 120_000;

    private static final int CONNECT_TIMEOUT_SECONDS = 15;
    private static final int REQUEST_TIMEOUT_SECONDS = 30;
    private static final int TEST_MESSAGE_TIMEOUT_SECONDS = 20;
    // Telegram holds a getUpdates request open this long, so the client waits a little longer before giving up.
    private static final int LONG_POLL_SECONDS = 25;
    private static final int LONG_POLL_TIMEOUT_SECONDS = 50;
    private static final int OUTBOX_MESSAGES = 256;
    // Shared locations last as long as Telegram's live period, at most a day, or ten minutes for a single pin.
    private static final long MAX_LIVE_SECONDS = 86400;
    private static final int PIN_STALE_SECONDS = 600;
    // The same alert is sent again only after this long, and old ones are forgotten once this many are remembered.
    private static final Duration ALERT_QUIET_TIME = Duration.ofMinutes(5);
    private static final int MAX_REMEMBERED_ALERTS = 1000;
    private static final int MAX_CHAT_CHARS = 2000;
    // Stands in for a missing coordinate so the range check rejects it.
    private static final double NO_COORDINATE = 999;

    private static final Logger LOG = Logger.getLogger(Telegram.class.getName());
    private static final String UID_PREFIX = "telegram-";
    private static final Map<String, String> ALERTS = Map.of("b-a-o-tbl", "911 alert", "b-a-o-pan", "Ring the bell",
            "b-a-g", "Geofence breach", "b-a-o-opn", "Troops in contact");

    private final Broker broker;
    private final Directory directory;
    private final Supplier<Config> config;
    private final HttpClient http =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                    .build();
    private final AtomicLong in = new AtomicLong();
    private final AtomicLong out = new AtomicLong();
    private final Map<String, SentAlert> sentAlerts = new ConcurrentHashMap<>();
    private volatile Run run;
    // Why the last read or send failed, or empty after one that worked.
    private volatile String readError = "";
    private volatile String sendError = "";
    private volatile String botName = "";

    /** The last alert sent for a uid. */
    private record SentAlert(String kind, Instant at) {
        boolean isRecent() {
            return at.isAfter(Instant.now().minus(ALERT_QUIET_TIME));
        }
    }

    /** A line waiting to be sent, with the uid of the alert it tells about or an empty one for chat. */
    private record Line(String text, String alertUid) {
    }

    /** One running bridge with its own settings, threads and outgoing queue. */
    final class Run {
        final Map<String, Object> cfg;
        final BlockingQueue<Line> outbox = new ArrayBlockingQueue<>(OUTBOX_MESSAGES);
        final Consumer<Message> tap = this::offer;
        volatile boolean stop;
        Thread poller;
        Thread sender;

        Run(Map<String, Object> cfg) {
            this.cfg = cfg;
        }

        String opt(String k) {
            return Json.str(cfg, k, "").strip();
        }

        boolean flag(String k, boolean def) {
            return Json.bool(cfg, k, def);
        }

        Set<String> groups() {
            return opt("group").isEmpty() ? Set.of() : Set.of(opt("group"));
        }

        void offer(Message m) {
            CotEvent e = m.event;
            if (e.uid.startsWith(UID_PREFIX) || fromTelegram(e)) {
                return;
            }
            boolean chat = flag("chat", true) && e.type.equals("b-t-f") && toEveryone(e);
            boolean alert = flag("alerts", true) && e.type.startsWith("b-a-");
            if (!chat && !alert || !opt("group").isEmpty() && !m.everyone && !m.groups.contains(opt("group"))) {
                return;
            }
            Line line;
            if (chat) {
                Xml remarks = e.detail.child("remarks");
                String body = remarks == null ? "" : remarks.text.strip();
                if (body.isEmpty()) {
                    return;
                }
                Xml c = e.detail.child("__chat");
                String from = c != null && !c.attr("senderCallsign").isEmpty() ? c.attr("senderCallsign") : e.callsign();
                line = new Line((from.isEmpty() ? "TAK" : from) + ": " + body, "");
            } else if (isRepeat(e)) {
                return;
            } else {
                line = new Line(alertText(e), e.uid);
            }
            if (!outbox.offer(line)) {
                sentAlerts.remove(line.alertUid());
                LOG.warning("too many messages are waiting for Telegram, so one was dropped");
            }
        }
    }

    public Telegram(Broker broker, Directory directory, Supplier<Config> config) {
        this.broker = broker;
        this.directory = directory;
        this.config = config;
    }

    // True when the same alert went out a short time ago, which a cancel in between ends.
    private boolean isRepeat(CotEvent e) {
        String kind = alertKind(e);
        SentAlert last = sentAlerts.get(e.uid);
        if (last != null && last.kind().equals(kind) && last.isRecent()) {
            return true;
        }
        Xml link = e.detail.child("link");
        if (link != null && Broker.isEmergencyCancel(e)) {
            sentAlerts.remove(link.attr("uid"));
        }
        if (sentAlerts.size() >= MAX_REMEMBERED_ALERTS) {
            sentAlerts.values().removeIf(sent -> !sent.isRecent());
        }
        sentAlerts.put(e.uid, new SentAlert(kind, Instant.now()));
        return false;
    }

    static boolean toEveryone(CotEvent e) {
        Xml c = e.detail.child("__chat");
        return c != null && GeoChat.ALL.equals(c.attr("chatroom")) && e.destinations().isEmpty();
    }

    static boolean fromTelegram(CotEvent e) {
        Xml c = e.detail.child("__chat");
        Xml g = c == null ? null : c.child("chatgrp");
        return g != null && g.attr("uid0").startsWith(UID_PREFIX);
    }

    private static String alertKind(CotEvent e) {
        Xml em = e.detail.child("emergency");
        if (Broker.isEmergencyCancel(e)) {
            return "Emergency canceled";
        }
        return em == null || em.attr("type").isEmpty() ? ALERTS.getOrDefault(e.type, "Alert") : em.attr("type");
    }

    static String alertText(CotEvent e) {
        String who = e.callsign().isEmpty() ? e.uid : e.callsign();
        return String.format(java.util.Locale.ROOT, "%s: %s at %.5f, %.5f", alertKind(e), who, e.lat, e.lon);
    }

    /** Starts, restarts or stops the bridge to match the saved settings. */
    public synchronized void apply() {
        Map<String, Object> cfg = config.get().telegram;
        Run cur = run;
        if (cur != null && cur.cfg.equals(cfg)) {
            return;
        }
        if (cur != null) {
            stop(cur);
            run = null;
            botName = "";
            readError = "";
            sendError = "";
        }
        if (!Json.bool(cfg, "enabled", false) || Json.str(cfg, "token", "").isBlank() || Json.str(cfg, "chatId", "").isBlank()) {
            return;
        }
        Run r = new Run(Map.copyOf(cfg));
        if (!r.opt("group").isEmpty() && Directory.validGroup(r.opt("group"))) {
            directory.ensureGroup(r.opt("group"));
        }
        broker.addListener(r.tap);
        r.poller = Thread.ofVirtual().name("telegram-poll").start(() -> poll(r));
        r.sender = Thread.ofVirtual().name("telegram-send").start(() -> send(r));
        run = r;
        LOG.info("Telegram bridge started for chat " + r.opt("chatId"));
    }

    private void stop(Run r) {
        r.stop = true;
        broker.removeListener(r.tap);
        r.poller.interrupt();
        r.sender.interrupt();
    }

    public synchronized void close() {
        Run r = run;
        if (r != null) {
            stop(r);
            run = null;
        }
    }

    private String api(Run r) {
        String base = r.opt("apiUrl").isEmpty() ? "https://api.telegram.org" : org.jtak.util.Trim.end(r.opt("apiUrl"), "/");
        return base + "/bot" + r.opt("token") + "/";
    }

    /** Calls a Bot API method and returns its result, with the token kept out of any error text. */
    Object call(Run r, String method, Map<String, Object> body, Duration timeout) throws IOException {
        String token = r.opt("token");
        try {
            HttpResponse<String> resp = http.send(HttpRequest.newBuilder(URI.create(api(r) + method)).timeout(timeout)
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build(),
                    HttpResponse.BodyHandlers.ofString());
            Map<String, Object> env;
            try {
                env = Json.parseObject(resp.body());
            } catch (RuntimeException e) {
                throw new IOException("telegram " + method + ": HTTP " + resp.statusCode());
            }
            if (!Json.bool(env, "ok", false)) {
                throw new IOException("telegram " + method + ": " + Json.str(env, "description", "HTTP " + resp.statusCode()));
            }
            return env.get("result");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        } catch (IOException | IllegalArgumentException e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new IOException(token.isEmpty() ? msg : msg.replace(token, "TOKEN"));
        }
    }

    private static String logged(String error, String before) {
        if (!error.equals(before)) {
            LOG.warning("Telegram bridge: " + error);
        }
        return error;
    }

    private void poll(Run r) {
        try {
            if (call(r, "getMe", Map.of(), Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS)) instanceof Map<?, ?> me) {
                botName = String.valueOf(me.get("username"));
            }
        } catch (IOException e) {
            readError = logged(e.getMessage(), readError);
        }
        long offset = 0;
        long delay = 1000;
        while (!r.stop) {
            List<?> updates;
            try {
                Object res = call(r, "getUpdates", Json.map("offset", offset, "timeout", LONG_POLL_SECONDS,
                        "allowed_updates", List.of("message", "edited_message")), Duration.ofSeconds(LONG_POLL_TIMEOUT_SECONDS));
                if (!(res instanceof List<?> list)) {
                    throw new IOException("telegram getUpdates: the answer has no list of messages");
                }
                updates = list;
                readError = "";
                delay = 1000;
            } catch (IOException e) {
                if (r.stop) {
                    return;
                }
                readError = logged(e.getMessage(), readError);
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ie) {
                    return;
                }
                delay = Math.min(delay * 2, MAX_RETRY_DELAY_MS);
                continue;
            }
            for (Object o : updates) {
                if (!(o instanceof Map<?, ?> raw)) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> u = (Map<String, Object>) raw;
                offset = Math.max(offset, Json.num(u, "update_id", 0) + 1);
                Map<String, Object> msg = Json.obj(u, "message");
                if (!msg.isEmpty()) {
                    handle(r, msg);
                }
                Map<String, Object> edited = Json.obj(u, "edited_message");
                if (!edited.isEmpty() && !Json.obj(edited, "location").isEmpty()) {
                    handle(r, edited);
                }
            }
        }
    }

    static String name(Map<String, Object> from) {
        String n = (Json.str(from, "first_name", "") + " " + Json.str(from, "last_name", "")).strip();
        if (n.isEmpty()) {
            n = Json.str(from, "username", "");
        }
        return n.isEmpty() ? "Telegram " + Json.num(from, "id", 0) : n;
    }

    /** Turns one Telegram message from the configured chat into a position or a chat line. */
    void handle(Run r, Map<String, Object> msg) {
        Map<String, Object> from = Json.obj(msg, "from");
        String chatId = String.valueOf(Json.num(Json.obj(msg, "chat"), "id", 0));
        if (!chatId.equals(r.opt("chatId")) || from.isEmpty() || Json.bool(from, "is_bot", false)) {
            return;
        }
        String uid = UID_PREFIX + Json.num(from, "id", 0);
        String name = name(from);
        Map<String, Object> loc = Json.obj(msg, "location");
        if (!loc.isEmpty()) {
            if (!r.flag("locations", true)) {
                return;
            }
            double lat = Json.dbl(loc, "latitude", NO_COORDINATE);
            double lon = Json.dbl(loc, "longitude", NO_COORDINATE);
            if (!org.jtak.util.Geo.isOnGlobe(lat, lon)) {
                return;
            }
            long live = Json.num(loc, "live_period", 0);
            CotEvent e = CotEvent.create(uid, "a-f-G-U-C", live > 0 ? Math.min(live, MAX_LIVE_SECONDS) : PIN_STALE_SECONDS);
            e.how = "m-g";
            e.lat = lat;
            e.lon = lon;
            double acc = Json.dbl(loc, "horizontal_accuracy", 0);
            if (acc > 0) {
                e.ce = acc;
            }
            e.detail.add("contact").attr("callsign", name);
            if (loc.containsKey("heading")) {
                e.detail.add("track").attr("course", String.valueOf(Json.dbl(loc, "heading", 0)));
            }
            e.detail.add("remarks").text = "Shared from Telegram";
            publish(r, e, false);
            return;
        }
        String text = Json.str(msg, "text", "").isBlank() ? Json.str(msg, "caption", "") : Json.str(msg, "text", "");
        text = text.strip();
        if (text.isEmpty() || text.startsWith("/") || !r.flag("chat", true)) {
            return;
        }
        if (text.length() > MAX_CHAT_CHARS) {
            text = text.substring(0, MAX_CHAT_CHARS);
        }
        publish(r, GeoChat.message(name, uid, GeoChat.ALL, GeoChat.ALL, text), true);
    }

    private void publish(Run r, CotEvent e, boolean chat) {
        Set<String> groups = new LinkedHashSet<>(r.groups());
        Message m = new Message(e, null, groups);
        m.everyone = groups.isEmpty();
        m.noCache = chat;
        broker.publish(m);
        in.incrementAndGet();
    }

    private void send(Run r) {
        while (!r.stop) {
            Line line;
            try {
                line = r.outbox.poll(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                return;
            }
            if (line == null) {
                continue;
            }
            try {
                call(r, "sendMessage", Json.map("chat_id", r.opt("chatId"), "text", line.text(), "disable_web_page_preview", true),
                        Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS));
                out.incrementAndGet();
                sendError = "";
            } catch (IOException e) {
                // The next repeat of an alert that was not sent goes out again.
                sentAlerts.remove(line.alertUid());
                sendError = logged(e.getMessage(), sendError);
            }
        }
    }

    /** Sends a test line to the chat, or explains why it cannot. */
    public void test(String serverName) throws IOException {
        Run r = run;
        if (r == null) {
            throw new IOException("turn on the Telegram bridge and save its bot token and chat id first");
        }
        call(r, "sendMessage", Json.map("chat_id", r.opt("chatId"), "text", "Test message from " + serverName), Duration.ofSeconds(TEST_MESSAGE_TIMEOUT_SECONDS));
    }

    public Map<String, Object> status() {
        Map<String, Object> cfg = config.get().telegram;
        return Json.map("enabled", Json.bool(cfg, "enabled", false), "running", run != null, "error", readError.isEmpty() ? sendError : readError,
                "bot", botName, "received", in.get(), "sent", out.get());
    }
}
