package org.jtak.core;

import org.jtak.cot.CotEvent;
import org.jtak.util.Failures;
import org.jtak.util.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Rate limits for situational awareness traffic: read and delivery limits by client count and a flood limit. */
public final class Qos {
    /** A rule that applies once at least this many clients are connected. */
    public record Rule(int clientThresholdCount, int limit) {
    }

    /** The saved settings. */
    public record Settings(boolean deliveryEnabled, List<Rule> deliveryRules, boolean readEnabled, List<Rule> readRules,
                           boolean dosEnabled, int dosIntervalSeconds, List<Rule> dosRules) {
    }

    // Default read rate limits, each a client count and the limit that applies once that many clients are connected.
    private static final List<Rule> DEFAULT_RATE = List.of(new Rule(1000, 120), new Rule(5000, 180),
            new Rule(10000, 240), new Rule(25000, 480), new Rule(50000, 960));
    // Default flood limits in the same form, tightening as more clients connect.
    private static final List<Rule> DEFAULT_DOS =
            List.of(new Rule(0, 6000), new Rule(1000, 3000), new Rule(5000, 1500));

    // Past this many remembered uids, entries older than the window are dropped.
    private static final int MAX_TRACKED_UIDS = 20000;

    private final Path file;
    private volatile Settings settings;
    java.time.InstantSource clock = java.time.InstantSource.system();
    private final Map<Client, State> state = new ConcurrentHashMap<>();

    private static final class State {
        long lastRead;
        long dosStart;
        int dosCount;
        final Map<String, Long> delivered = new java.util.HashMap<>();
    }

    public Qos(Path file) {
        this.file = file;
        Settings s = new Settings(false, DEFAULT_RATE, false, DEFAULT_RATE, false, 60, DEFAULT_DOS);
        try {
            if (Files.exists(file)) {
                s = fromJson(Json.parseObject(Files.readString(file)));
            }
        } catch (IOException | RuntimeException e) {
            java.util.logging.Logger.getLogger(Qos.class.getName()).warning("could not read " + file + ": " + Failures.reason(e));
        }
        this.settings = s;
    }

    public Settings settings() {
        return settings;
    }

    public synchronized void update(java.util.function.UnaryOperator<Settings> edit) throws IOException {
        Settings next = edit.apply(settings);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, Json.pretty(toJson(next)));
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        settings = next;
    }

    private static List<Rule> rules(Object v, String limitKey, List<Rule> def) {
        if (!(v instanceof List<?> l) || l.isEmpty()) {
            return def;
        }
        List<Rule> out = new ArrayList<>();
        for (Object o : l) {
            if (o instanceof Map<?, ?> raw) {
                @SuppressWarnings("unchecked")
                Map<String, Object> m = (Map<String, Object>) raw;
                out.add(new Rule((int) Json.num(m, "clientThresholdCount", 0), (int) Json.num(m, limitKey, 0)));
            }
        }
        return out.isEmpty() ? def : out;
    }

    /** Reads a list of rate rules sent to the API, refusing negative values. */
    public static List<Rule> parseRateRules(Object v) {
        List<Rule> r = rules(v, "reportingRateLimitSeconds", List.of());
        for (Rule x : r) {
            if (x.clientThresholdCount < 0 || x.limit < 0) {
                throw new IllegalArgumentException("rule values cannot be negative");
            }
        }
        if (r.isEmpty()) {
            throw new IllegalArgumentException("send a list of rate limit rules");
        }
        return r;
    }

    static Settings fromJson(Map<String, Object> m) {
        return new Settings(Json.bool(m, "deliveryEnabled", false), rules(m.get("deliveryRules"), "reportingRateLimitSeconds", DEFAULT_RATE),
                Json.bool(m, "readEnabled", false), rules(m.get("readRules"), "reportingRateLimitSeconds", DEFAULT_RATE),
                Json.bool(m, "dosEnabled", false), (int) Math.max(1, Json.num(m, "dosIntervalSeconds", 60)),
                rules(m.get("dosRules"), "messageLimitPerInterval", DEFAULT_DOS));
    }

    private static List<Map<String, Object>> json(List<Rule> rules, String limitKey) {
        List<Map<String, Object>> out = new ArrayList<>();
        rules.stream().sorted(Comparator.comparingInt(Rule::clientThresholdCount))
                .forEach(r -> out.add(Json.map("clientThresholdCount", r.clientThresholdCount, limitKey, r.limit)));
        return out;
    }

    static Map<String, Object> toJson(Settings s) {
        return Json.map("deliveryEnabled", s.deliveryEnabled, "deliveryRules", json(s.deliveryRules, "reportingRateLimitSeconds"),
                "readEnabled", s.readEnabled, "readRules", json(s.readRules, "reportingRateLimitSeconds"),
                "dosEnabled", s.dosEnabled, "dosIntervalSeconds", s.dosIntervalSeconds,
                "dosRules", json(s.dosRules, "messageLimitPerInterval"));
    }

    /** The configuration in the official Qos shape. */
    public Map<String, Object> officialJson() {
        Settings s = settings;
        return Json.map(
                "deliveryRateLimiter", Json.map("enabled", s.deliveryEnabled, "rateLimitRule", json(s.deliveryRules, "reportingRateLimitSeconds")),
                "readRateLimiter", Json.map("enabled", s.readEnabled, "rateLimitRule", json(s.readRules, "reportingRateLimitSeconds")),
                "dosRateLimiter", Json.map("enabled", s.dosEnabled, "intervalSeconds", s.dosIntervalSeconds,
                        "dosLimitRule", json(s.dosRules, "messageLimitPerInterval")));
    }

    /** The rule in force for this many clients, or null when none applies. */
    public static Rule active(List<Rule> rules, int clients) {
        Rule best = null;
        for (Rule r : rules) {
            if (clients >= r.clientThresholdCount
                    && (best == null || r.clientThresholdCount >= best.clientThresholdCount)) {
                best = r;
            }
        }
        return best;
    }

    // The limit in force for this many clients, or 0 when there is none.
    private static int limit(List<Rule> rules, int clients) {
        Rule r = active(rules, clients);
        return r == null ? 0 : r.limit;
    }

    private static boolean exempt(CotEvent e) {
        return e.type.startsWith("t-x-") || e.type.startsWith("b-a-") || e.type.equals("b-t-f");
    }

    /** True when a message from this client may enter the server. */
    public boolean allowRead(Client c, CotEvent e, int clients) {
        Settings s = settings;
        if ((!s.dosEnabled && !s.readEnabled) || exempt(e)) {
            return true;
        }
        long now = clock.millis();
        State st = state.computeIfAbsent(c, k -> new State());
        synchronized (st) {
            if (s.dosEnabled) {
                int limit = limit(s.dosRules, clients);
                if (limit > 0) {
                    if (now - st.dosStart > s.dosIntervalSeconds * 1000L) {
                        st.dosStart = now;
                        st.dosCount = 0;
                    }
                    if (++st.dosCount > limit) {
                        return false;
                    }
                }
            }
            if (s.readEnabled && Broker.isSa(e)) {
                int limit = limit(s.readRules, clients);
                if (limit > 0) {
                    if (now - st.lastRead < limit * 1000L) {
                        return false;
                    }
                    st.lastRead = now;
                }
            }
        }
        return true;
    }

    /** True when a position report for this uid may go to this client now. */
    public boolean allowDelivery(Client c, CotEvent e, int clients) {
        Settings s = settings;
        if (!s.deliveryEnabled || exempt(e) || !Broker.isSa(e)) {
            return true;
        }
        int limit = limit(s.deliveryRules, clients);
        if (limit <= 0) {
            return true;
        }
        long now = clock.millis();
        long window = limit * 1000L;
        State st = state.computeIfAbsent(c, k -> new State());
        synchronized (st) {
            Long last = st.delivered.get(e.uid);
            if (last != null && now - last < window) {
                return false;
            }
            st.delivered.put(e.uid, now);
            if (st.delivered.size() > MAX_TRACKED_UIDS) {
                st.delivered.values().removeIf(t -> now - t > window);
            }
            if (st.delivered.size() > MAX_TRACKED_UIDS) {
                st.delivered.clear();
            }
        }
        return true;
    }

    public void forget(Client c) {
        state.remove(c);
    }
}
