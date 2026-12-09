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
    private static final Logger LOG = Logger.getLogger(Telegram.class.getName());
    private static final String UID_PREFIX = "telegram-";
    private static final Map<String, String> ALERTS = Map.of("b-a-o-tbl", "911 alert", "b-a-o-pan", "Ring the bell",
            "b-a-g", "Geofence breach", "b-a-o-opn", "Troops in contact", "b-a-o-can", "Emergency canceled");

    private final Broker broker;
    private final Directory directory;
    private final Supplier<Config> config;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final AtomicLong in = new AtomicLong();
    private final AtomicLong out = new AtomicLong();
    private final Map<String, Instant> seenAlerts = new ConcurrentHashMap<>();
    private volatile Run run;
    private volatile String lastError = "";
    private volatile String botName = "";

    /** One running bridge with its own settings, threads and outgoing queue. */
    final class Run {
        final Map<String, Object> cfg;
        final BlockingQueue<String> outbox = new ArrayBlockingQueue<>(256);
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
            String text;
            if (chat) {
                Xml remarks = e.detail.child("remarks");
                String body = remarks == null ? "" : remarks.text.strip();
                if (body.isEmpty()) {
                    return;
                }
                Xml c = e.detail.child("__chat");
                String from = c != null && !c.attr("senderCallsign").isEmpty() ? c.attr("senderCallsign") : e.callsign();
                text = (from.isEmpty() ? "TAK" : from) + ": " + body;
            } else {
                String key = e.uid + "|" + e.type;
                Instant seen = seenAlerts.get(key);
                if (seen != null && seen.isAfter(Instant.now().minus(Duration.ofMinutes(5)))) {
                    return;
                }
                seenAlerts.put(key, Instant.now());
                if (seenAlerts.size() > 1000) {
                    seenAlerts.values().removeIf(t -> t.isBefore(Instant.now().minus(Duration.ofMinutes(5))));
                }
                text = alertText(e);
            }
            if (!outbox.offer(text)) {
                LOG.fine("Telegram outbox full, dropped a message");
            }
        }
    }

    public Telegram(Broker broker, Directory directory, Supplier<Config> config) {
        this.broker = broker;
        this.directory = directory;
        this.config = config;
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

    static String alertText(CotEvent e) {
        String kind = ALERTS.getOrDefault(e.type, "Alert");
        Xml em = e.detail.child("emergency");
        if (em != null) {
            if (!em.attr("type").isEmpty()) {
                kind = em.attr("type");
            }
            if ("true".equals(em.attr("cancel"))) {
                kind = "Emergency canceled";
            }
        }
        String who = e.callsign().isEmpty() ? e.uid : e.callsign();
        return String.format(java.util.Locale.ROOT, "%s: %s at %.5f, %.5f", kind, who, e.lat, e.lon);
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

    private void setError(String e) {
        if (!e.isEmpty() && !e.equals(lastError)) {
            LOG.warning("Telegram bridge: " + e);
        }
        lastError = e;
    }

    private void poll(Run r) {
        try {
            if (call(r, "getMe", Map.of(), Duration.ofSeconds(30)) instanceof Map<?, ?> me) {
                botName = String.valueOf(me.get("username"));
            }
        } catch (IOException e) {
            setError(e.getMessage());
        }
        long offset = 0;
        long delay = 1000;
        while (!r.stop) {
            Object res;
            try {
                res = call(r, "getUpdates", Json.map("offset", offset, "timeout", 25,
                        "allowed_updates", List.of("message", "edited_message")), Duration.ofSeconds(50));
                setError("");
                delay = 1000;
            } catch (IOException e) {
                if (r.stop) {
                    return;
                }
                setError(e.getMessage());
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ie) {
                    return;
                }
                delay = Math.min(delay * 2, 120_000);
                continue;
            }
            if (!(res instanceof List<?> ups)) {
                continue;
            }
            for (Object o : ups) {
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
            double lat = Json.dbl(loc, "latitude", 999);
            double lon = Json.dbl(loc, "longitude", 999);
            if (lat < -90 || lat > 90 || lon < -180 || lon > 180) {
                return;
            }
            long live = Json.num(loc, "live_period", 0);
            CotEvent e = CotEvent.create(uid, "a-f-G-U-C", live > 0 ? Math.min(live, 86400) : 600);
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
        if (text.length() > 2000) {
            text = text.substring(0, 2000);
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
            String text;
            try {
                text = r.outbox.poll(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                return;
            }
            if (text == null) {
                continue;
            }
            try {
                call(r, "sendMessage", Json.map("chat_id", r.opt("chatId"), "text", text, "disable_web_page_preview", true),
                        Duration.ofSeconds(30));
                out.incrementAndGet();
            } catch (IOException e) {
                setError(e.getMessage());
            }
        }
    }

    /** Sends a test line to the chat, or explains why it cannot. */
    public void test(String serverName) throws IOException {
        Run r = run;
        if (r == null) {
            throw new IOException("turn on the Telegram bridge and save its bot token and chat id first");
        }
        call(r, "sendMessage", Json.map("chat_id", r.opt("chatId"), "text", "Test message from " + serverName), Duration.ofSeconds(20));
    }

    public Map<String, Object> status() {
        Map<String, Object> cfg = config.get().telegram;
        return Json.map("enabled", Json.bool(cfg, "enabled", false), "running", run != null, "error", lastError,
                "bot", botName, "received", in.get(), "sent", out.get());
    }
}
