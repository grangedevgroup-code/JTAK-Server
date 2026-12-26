package org.jtak.api;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jtak.Config;
import org.jtak.Server;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.http.TestRequests;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Sends every page every setting it reads with values nobody expects, and none may end in an internal error. */
class OddValuesTest {
    private static final Path SOURCES = Path.of("src/main/java/org/jtak/api");
    private static final Pattern QUERY_NAME = Pattern.compile("(?:query|queryAny|has|bool|splitList|query\\.get)\\((?:q, )?((?:\"\\w+\"(?:, )?)+)");
    private static final Pattern BODY_NAME = Pattern.compile("(?:Json\\.\\w+|containsKey|\\.get)\\((?:[\\w.()]+, )?\"(\\w+)\"");
    private static final Pattern METHOD = Pattern.compile("(?ms)^    [\\w<>\\[\\], .?]+ (\\w+)\\([^;{]*\\) (?:throws [\\w., ]+ )?\\{$.*?^    }$");
    private static final Pattern REGISTRATION = Pattern.compile("(?s)r\\.add\\(\\s*\"[A-Z*]+\",\\s*(?:base \\+ )?\"([^\"]+)\".*?(?=r\\.add\\(|\\n    }\\n)");
    private static final Pattern CALL = Pattern.compile("(?:(\\w+)\\s*\\.\\s*)?\\b(\\w+)\\(|this::(\\w+)");
    private static final Pattern FIELD = Pattern.compile("(?m)^    (?:private )?final (\\w+) (\\w+)(?: =.*)?;$");
    private static final Pattern QUOTED = Pattern.compile("\"(\\w+)\"");
    private static final Pattern PATH_NAME = Pattern.compile("\\{\\w+\\*?}");
    private static final String KNOWN = "SEED";
    private static final List<String> ODD_TEXT = List.of("", " ", "9223372036854775807", "-9223372036854775808", "-1", "1e999", "NaN", "\0", "../odd-value/../odd-value",
            "\"", "%", "[", "2026-13-45T99:99:99Z", "+1000000000-01-01T00:00:00Z", "\ud83d\ude00", "x".repeat(5000));
    private static final List<String> ODD_JSON = List.of("null", "true", "-1", "9223372036854775807", "-9223372036854775808", "1e308", "[]", "{}", "\"\"", "\"x\"", "[null]", "[1,{}]", "[[]]",
            "{\"a\":null}", "\"\\u0000\"", "\"../odd-value/../odd-value\"");
    private static final List<String> ODD_BODIES = List.of("", "x", "null", "1", "[]", "[1]", "[null]", "[{}]", "[[]]", "{}", "{\"\":1}", "\"x\"", "{\"a\":", "<event/>", "<", "PK\u0003\u0004", "\0");
    private static final int WORKERS = 4;
    private static final int MIN_PAGES = 500;
    private static final int MIN_REQUESTS = 25_000;
    private static final ThreadLocal<Throwable> LAST_ERROR = new ThreadLocal<>();
    @TempDir
    static Path dir;
    private final Map<String, String> failures = new ConcurrentSkipListMap<>();
    private final AtomicInteger tried = new AtomicInteger();
    private final AtomicInteger sent = new AtomicInteger();
    private final Map<String, String> methods = new HashMap<>();
    private final Map<String, String> registrations = new HashMap<>();
    private final Map<String, String> fields = new HashMap<>();
    private ProxySelector usualProxy;
    private final Handler errors = new Handler() {
        @Override
        public void publish(LogRecord r) {
            if (r.getThrown() != null) {
                LAST_ERROR.set(r.getThrown());
            }
        }

        @Override
        public void flush() {
            // Nothing is buffered.
        }

        @Override
        public void close() {
            // Nothing is open.
        }
    };

    /** Sends everything but this computer's own addresses to a port that nothing listens on. */
    private static final class NowhereElse extends ProxySelector {
        @Override
        public List<Proxy> select(URI uri) {
            return List.of(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(InetAddress.getLoopbackAddress(), 1)));
        }

        @Override
        public void connectFailed(URI uri, SocketAddress address, IOException e) {
            // The refusal is what the test wants.
        }
    }

    @BeforeEach
    void start() {
        usualProxy = ProxySelector.getDefault();
        ProxySelector.setDefault(new NowhereElse());
        System.setProperty("jtak.localAgent", "false");
        Logger.getLogger(Api.class.getName()).addHandler(errors);
    }

    @AfterEach
    void stop() {
        Logger.getLogger(Api.class.getName()).removeHandler(errors);
        ProxySelector.setDefault(usualProxy);
    }

    private void readSources() throws IOException {
        try (var files = Files.list(SOURCES)) {
            for (Path p : files.toList()) {
                String text = Files.readString(p);
                String owner = p.getFileName().toString().replace(".java", "");
                Matcher field = FIELD.matcher(text);
                while (field.find()) {
                    fields.put(owner + "." + field.group(2), field.group(1));
                }
                Matcher method = METHOD.matcher(text);
                while (method.find()) {
                    methods.merge(owner + "." + method.group(1), method.group(), String::concat);
                }
                Matcher added = REGISTRATION.matcher(text);
                while (added.find()) {
                    registrations.merge(added.group(1), added.group(), String::concat);
                }
            }
        }
    }

    // The code a page runs, which is its registration and every method of the web pages that this reaches.
    private String codeOf(Router.Route route) {
        String owner = route.handler().getClass().getName().replaceAll(".*\\.|\\$\\$.*", "");
        StringBuilder code = new StringBuilder();
        Set<String> seen = new HashSet<>();
        Queue<Map.Entry<String, String>> next = new ArrayDeque<>(List.of(Map.entry(owner, registrations.getOrDefault(route.pattern(), ""))));
        while (!next.isEmpty()) {
            Map.Entry<String, String> part = next.poll();
            code.append(part.getValue());
            Matcher call = CALL.matcher(part.getValue());
            while (call.find()) {
                String target = targetOf(part.getKey(), call);
                if (methods.containsKey(target) && seen.add(target)) {
                    next.add(Map.entry(target.substring(0, target.indexOf('.')), methods.get(target)));
                }
            }
        }
        return code.toString();
    }

    // The class and name of a called method, whose class is that of the field or class before the dot.
    private String targetOf(String owner, Matcher call) {
        if (call.group(3) != null) {
            return owner + "." + call.group(3);
        }
        String before = call.group(1) == null ? owner : call.group(1);
        return fields.getOrDefault(owner + "." + before, before) + "." + call.group(2);
    }

    private static Set<String> names(String source, Pattern call) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = call.matcher(source);
        while (m.find()) {
            Matcher name = QUOTED.matcher(m.group(1).startsWith("\"") ? m.group(1) : "\"" + m.group(1) + "\"");
            while (name.find()) {
                out.add(name.group(1));
            }
        }
        return out;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** One server that a share of the pages is tried on. */
    private final class Worker implements AutoCloseable {
        private final Server server;
        private final Api api;
        private String token;

        Worker(Path folder) throws Exception {
            Files.createDirectories(folder);
            Config c = new Config();
            c.bind = "127.0.0.1";
            c.address = "127.0.0.1";
            c.save(folder.resolve("config.json"));
            server = new Server(folder, "test");
            api = new Api(server);
        }

        @Override
        public void close() {
            server.close();
        }

        void run(Queue<Router.Route> routes) throws Exception {
            for (Router.Route route = routes.poll(); route != null; route = routes.poll()) {
                String source = codeOf(route);
                sweep(find(route), names(source, QUERY_NAME), names(source, BODY_NAME));
                tried.incrementAndGet();
            }
        }

        // The same page of this worker's own server.
        private Router.Route find(Router.Route route) {
            return api.router().routes().stream().filter(r -> r.method().equals(route.method()) && r.pattern().equals(route.pattern())).findFirst().orElseThrow();
        }

        // Something of every kind exists under one name, so that pages get past "not found".
        private void seed() throws Exception {
            if (server.directory.user("chief") == null || !server.directory.user("chief").admin()) {
                server.directory.putUser("chief", "Sweep-pass-2026", true, List.of("Blue"), List.of("Blue"));
            }
            if (token == null || server.tokens.list(null).isEmpty()) {
                token = server.tokens.create("chief", "test", 1).token();
            }
            if (server.directory.user(KNOWN) == null) {
                server.directory.putUser(KNOWN, "Sweep-pass-2026", false, List.of("Blue"), List.of("Blue"));
            }
            if (server.missions.get(KNOWN) == null) {
                server.missions.put(Json.map("name", KNOWN, "guid", KNOWN, "groups", List.of("Blue"), "created", "2026-01-01T00:00:00Z", "tool", "public"));
            }
            if (server.files.get(KNOWN, r -> true) == null) {
                org.jtak.store.Files.Stored s = server.files.put(KNOWN.getBytes(StandardCharsets.UTF_8));
                server.files.record(Json.map("uid", KNOWN, "hash", s.hash(), "size", s.size(), "name", KNOWN + ".txt", "groups", List.of("Blue"), "submitter", "chief"));
            }
            if (server.history.latest(KNOWN) == null) {
                CotEvent e = CotEvent.create(KNOWN, "a-f-G", 600);
                e.lat = 5;
                e.lon = 7;
                server.broker.publish(new Message(e, null, Set.of("Blue")));
            }
        }

        private void send(Router.Route route, String target, String body, String what) throws Exception {
            seed();
            String method = route.method().equals("*") ? "GET" : route.method();
            LAST_ERROR.remove();
            Response r = api.handle(TestRequests.of(method, target, Map.of("authorization", "Bearer " + token, "host", "127.0.0.1:8080", "content-type", "application/json"),
                    body.getBytes(StandardCharsets.UTF_8)));
            sent.incrementAndGet();
            assertTrue(r.status != 401 || route.access().equals(Api.PUBLIC), "signed out at " + what);
            if (r.status == 500) {
                Throwable e = LAST_ERROR.get();
                String where = e == null ? "no exception" : e + " at " + java.util.Arrays.stream(e.getStackTrace()).filter(f -> f.getClassName().startsWith("org.jtak")).findFirst().orElse(null);
                failures.putIfAbsent(method + " " + where.replaceAll("[\"'].*[\"']", "\"...\""), what);
            }
        }

        private void sweep(Router.Route route, Set<String> queryNames, Set<String> bodyNames) throws Exception {
            String path = PATH_NAME.matcher(route.pattern()).replaceAll(KNOWN);
            String method = route.method();
            for (String body : method.equals("GET") ? List.of("") : ODD_BODIES) {
                send(route, path, body, method + " " + route.pattern() + " body " + body);
            }
            if (route.pattern().contains("{")) {
                for (String odd : ODD_TEXT) {
                    send(route, PATH_NAME.matcher(route.pattern()).replaceAll(Matcher.quoteReplacement(enc(odd))), "{}", method + " " + route.pattern() + " path " + odd);
                }
            }
            for (String name : queryNames) {
                for (String odd : ODD_TEXT) {
                    send(route, path + "?" + name + "=" + enc(odd), "{}", method + " " + route.pattern() + " " + name + "=" + odd);
                }
            }
            if (!method.equals("GET")) {
                for (String name : bodyNames) {
                    for (String odd : ODD_JSON) {
                        send(route, path, "{\"" + name + "\":" + odd + "}", method + " " + route.pattern() + " body " + name + ":" + odd);
                    }
                }
            }
        }
    }

    @Test
    void noPageEndsInAnInternalError() throws Exception {
        readSources();
        Queue<Router.Route> routes = new ConcurrentLinkedQueue<>();
        try (Worker first = new Worker(dir.resolve("list")); ExecutorService pool = Executors.newFixedThreadPool(WORKERS)) {
            first.api.router().routes().stream().sorted(Comparator.comparingInt(r -> List.of("GET", "PUT", "POST", "DELETE").indexOf(r.method()))).forEach(routes::add);
            List<Future<Void>> workers = new ArrayList<>();
            for (int i = 0; i < WORKERS; i++) {
                Path folder = dir.resolve("worker-" + i);
                workers.add(pool.submit(() -> {
                    try (Worker w = new Worker(folder)) {
                        w.run(routes);
                    }
                    return null;
                }));
            }
            for (Future<Void> w : workers) {
                w.get();
            }
        }
        StringBuilder all = new StringBuilder();
        failures.forEach((where, what) -> all.append(what.length() > 200 ? what.substring(0, 200) : what).append("\n    ").append(where).append('\n'));
        assertEquals("", all.toString());
        assertTrue(tried.get() > MIN_PAGES && sent.get() > MIN_REQUESTS, "only " + sent + " requests to " + tried + " pages were tried");
        System.out.println("odd values: " + sent + " requests to " + tried + " pages");
    }
}
