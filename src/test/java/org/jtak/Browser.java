package org.jtak;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A Chromium browser without a window that a test controls, and that remembers every error its pages report. */
final class Browser implements AutoCloseable {
    /** How the browser reports a live connection that failed. */
    static final String SOCKET_FAILED = "WebSocket connection to";
    // Windows refuses a connection this way before it leaves the browser, and the page opens it again.
    private static final String NO_ROOM_FOR_A_CONNECTION = "net::ERR_NO_BUFFER_SPACE";
    // What the browser answers when the page changes before a script has ended.
    private static final List<String> PAGE_CHANGES = List.of("Inspected target navigated or closed", "Execution context was destroyed.");
    private static final String COVERAGE = System.getenv("JTAK_BROWSER_COVERAGE");
    private static final long ANSWER_SECONDS = 30;
    private static final long SHORT_ANSWER_SECONDS = 5;
    private static final long WAIT_MILLIS = 30_000;
    private static final long LOOK_EVERY_MILLIS = 20;
    // Finds parts of a page by what a person sees on them.
    private static final String HELPERS = """
            window.test = {
              isShown: (e) => e.getClientRects().length > 0,
              button: (name, within) => within === undefined || within ? [...(within || document).querySelectorAll("button, a, label, summary, [role=button]")].find(
                (e) => test.isShown(e) && !e.disabled && [e.innerText.trim(), e.title, e.getAttribute("aria-label")].includes(name)) : null,
              row: (cell) => [...document.querySelectorAll("#main tr")].find((r) => [...r.cells].some((c) => c.innerText.trim() === cell)) || null,
              panel: (title) => [...document.querySelectorAll("#main .panel")].filter((p) => p.querySelector(".head span")?.innerText.trim() === title).pop() || null,
              field: (label, within) => {
                const named = [...(within || document).querySelectorAll("label")].find((l) => l.innerText.trim() === label);
                const inputs = "input, select, textarea";
                return named && (named.querySelector(inputs) || (named.nextElementSibling?.matches(inputs) ? named.nextElementSibling : named.nextElementSibling?.querySelector(inputs)));
              },
              enter: (e, value) => {
                if (e.type === "checkbox") e.checked = value;
                else if (e.multiple) [...e.options].forEach((o) => { o.selected = value.includes(o.value); });
                else e.value = value;
                for (const n of ["input", "change"]) e.dispatchEvent(new Event(n, { bubbles: true }));
              },
            };
            """;
    private static final List<String> NAMES = List.of("google-chrome", "google-chrome-stable", "chromium", "chromium-browser", "brave", "brave-browser", "microsoft-edge", "msedge");
    private static final List<String> PLACES = List.of("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome", "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
            "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe");

    private final HttpClient http = HttpClient.newHttpClient();
    private final Process process;
    // The browser counts time from here.
    private static final Instant BROWSER_EPOCH = Instant.parse("1601-01-01T00:00:00Z");
    private final Path profile;
    /** Where a test may let pages save files, which goes away with the browser. */
    final Path downloads;
    private final WebSocket socket;
    private final AtomicInteger lastId = new AtomicInteger();
    private final Map<Long, CompletableFuture<Map<String, Object>>> answers = new ConcurrentHashMap<>();
    /** Script errors and failed requests of the pages, oldest first. */
    final Queue<String> problems = new ConcurrentLinkedQueue<>();
    // The addresses of the requests that got no complete answer yet, by the id the browser gave them.
    private final Map<String, String> unanswered = new ConcurrentHashMap<>();
    /** The questions that pages asked in a dialog, oldest first. */
    final Queue<String> questions = new ConcurrentLinkedQueue<>();
    /** How a dialog is answered. */
    volatile boolean saysYes = true;
    volatile String typed = "";
    private CompletableFuture<WebSocket> lastSend = CompletableFuture.completedFuture(null);

    Browser() throws Exception {
        Path program = program();
        assumeTrue(program != null, "no Chromium browser is installed; set JTAK_BROWSER to the path of one");
        profile = Files.createTempDirectory("jtak-browser");
        downloads = Files.createDirectory(profile.resolve("saved by pages"));
        skipPasswordCheck();
        // Without the flooding switch a browser ignores every change of page after the first 200 in ten seconds.
        List<String> command = new ArrayList<>(List.of(program.toString(), "--headless=new", "--remote-debugging-port=0", "--user-data-dir=" + profile, "--no-first-run",
                "--no-default-browser-check", "--disable-gpu", "--disable-extensions", "--disable-background-networking", "--disable-component-update", "--disable-sync", "--mute-audio", "--disable-ipc-flooding-protection",
                "--password-store=basic", "--use-mock-keychain", "--window-size=1400,900", "--use-fake-device-for-media-stream", "--use-fake-ui-for-media-stream", "about:blank"));
        if ("root".equals(System.getProperty("user.name"))) {
            command.add("--no-sandbox");
        }
        process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(profile.resolve("output.txt").toFile()).start();
        socket = answered(http.newWebSocketBuilder().buildAsync(pageAddress(), new Answers()));
        for (String part : List.of("Page", "Runtime", "Log", "Network", "Profiler")) {
            call(part + ".enable");
        }
        call("Page.addScriptToEvaluateOnNewDocument", "source", HELPERS);
        if (COVERAGE != null) {
            call("Profiler.startPreciseCoverage", "callCount", true, "detailed", true);
        }
    }

    // Adds which parts of the page's scripts have run to a file, because a page's record ends with the page.
    private void saveCoverage() throws IOException {
        if (COVERAGE != null) {
            Files.writeString(Path.of(COVERAGE + "." + ProcessHandle.current().pid()), Json.write(call("Profiler.takePreciseCoverage")) + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    private static Path program() {
        String chosen = System.getenv("JTAK_BROWSER");
        Stream<Path> named = Stream.of(System.getenv("PATH").split(File.pathSeparator)).flatMap(folder -> NAMES.stream().map(name -> Path.of(folder, name)));
        return Stream.concat(Stream.concat(Stream.ofNullable(chosen).map(Path::of), named), PLACES.stream().map(Path::of)).filter(Files::isExecutable).findFirst().orElse(null);
    }

    // On Windows a browser with a new profile tries an empty password on the account it runs in, and enough of those tries lock the account.
    private void skipPasswordCheck() throws IOException {
        long checked = ChronoUnit.MICROS.between(BROWSER_EPOCH, Instant.now());
        Files.writeString(profile.resolve("Local State"), Json.write(Json.map("password_manager", Json.map("os_password_blank", false, "os_password_last_changed", Long.toString(checked)))));
    }

    // The browser writes the port it chose to a file in its profile.
    private URI pageAddress() throws Exception {
        Path port = profile.resolve("DevToolsActivePort");
        until(() -> Files.exists(port) && Files.readAllLines(port).size() > 1, "the browser did not start");
        String list = "http://127.0.0.1:" + Files.readAllLines(port).getFirst() + "/json/list";
        List<String> pages = new ArrayList<>();
        // The browser answers before its first page exists.
        until(() -> {
            String answer = http.send(HttpRequest.newBuilder(URI.create(list)).build(), HttpResponse.BodyHandlers.ofString()).body();
            Json.objects(Json.map("all", Json.parse(answer)), "all").stream().filter(page -> "page".equals(page.get("type")))
                    .forEach(page -> pages.add(Json.str(page, "webSocketDebuggerUrl", "")));
            return !pages.isEmpty();
        }, "the browser opened no page");
        return URI.create(pages.getFirst());
    }

    /** What the browser sends, which may come in pieces. */
    private final class Answers implements WebSocket.Listener {
        private final StringBuilder text = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket from, CharSequence data, boolean isLast) {
            text.append(data);
            if (isLast) {
                receive(Json.parseObject(text.toString()));
                text.setLength(0);
            }
            from.request(1);
            return null;
        }
    }

    private void receive(Map<String, Object> message) {
        CompletableFuture<Map<String, Object>> waiting = answers.remove(Json.num(message, "id", 0));
        if (waiting != null) {
            waiting.complete(message);
        }
        Map<String, Object> details = Json.obj(message, "params");
        switch (Json.str(message, "method", "")) {
            case "Runtime.exceptionThrown" -> problems.add("script error " + Json.write(Json.obj(details, "exceptionDetails")));
            case "Log.entryAdded" -> {
                Map<String, Object> entry = Json.obj(details, "entry");
                if ("error".equals(Json.str(entry, "level", ""))) {
                    addProblem(Json.str(entry, "text", "") + " " + Json.str(entry, "url", ""));
                }
            }
            case "Network.requestWillBeSent" -> {
                String id = Json.str(details, "requestId", "");
                // The browser gives the request for a new page the id of that page, and no longer tells how those of the old page end.
                if (id.equals(Json.str(details, "loaderId", ""))) {
                    unanswered.clear();
                }
                unanswered.put(id, Json.str(Json.obj(details, "request"), "url", ""));
            }
            case "Network.webSocketCreated" -> unanswered.put(Json.str(details, "requestId", ""), Json.str(details, "url", ""));
            case "Network.loadingFinished", "Network.loadingFailed", "Network.webSocketHandshakeResponseReceived", "Network.webSocketClosed" ->
                    unanswered.remove(Json.str(details, "requestId", ""));
            case "Page.javascriptDialogOpening" -> {
                questions.add(Json.str(details, "message", ""));
                send(lastId.incrementAndGet(), "Page.handleJavaScriptDialog", "accept", saysYes, "promptText", typed);
            }
            default -> {
            }
        }
    }

    private void addProblem(String problem) {
        if (problem.startsWith(SOCKET_FAILED) && problem.contains(NO_ROOM_FOR_A_CONNECTION)) {
            System.err.println("the system had no room for a connection of the browser, " + problem);
        } else {
            problems.add(problem);
        }
    }

    // A web socket takes one message at a time, so each waits for the one before it.
    private synchronized void send(long id, String method, Object... params) {
        String text = Json.write(Json.map("id", id, "method", method, "params", Json.map(params)));
        lastSend = lastSend.handle((done, failure) -> socket).thenCompose(to -> to.sendText(text, true));
    }

    private static <A> A answered(CompletableFuture<A> answer) throws IOException {
        try {
            return Interruptible.answer(answer, ANSWER_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new IOException("the browser did not answer", e);
        }
    }

    /** Asks the browser for something, with names and values in turn, and returns its answer. */
    Map<String, Object> call(String method, Object... params) throws IOException {
        return result(method, ask(method, params));
    }

    private Map<String, Object> ask(String method, Object... params) throws IOException {
        CompletableFuture<Map<String, Object>> answer = asked(method, params);
        try {
            return Interruptible.answer(answer, ANSWER_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new IOException("the browser did not answer " + method + " " + Json.write(Json.map(params)) + ", " + stateOfThePage() + ", and waits for " + unanswered.values(), e);
        }
    }

    private CompletableFuture<Map<String, Object>> asked(String method, Object... params) {
        long id = lastId.incrementAndGet();
        CompletableFuture<Map<String, Object>> answer = new CompletableFuture<>();
        answers.put(id, answer);
        send(id, method, params);
        return answer;
    }

    // Tells a page that hangs from an answer that was lost.
    private String stateOfThePage() {
        try {
            return "says " + Json.write(Interruptible.answer(asked("Runtime.evaluate", "expression", "document.readyState + ' ' + location.href"), SHORT_ANSWER_SECONDS, TimeUnit.SECONDS));
        } catch (TimeoutException | IOException e) {
            return "answers nothing else either";
        }
    }

    private static Map<String, Object> result(String asked, Map<String, Object> answer) {
        assertTrue(!answer.containsKey("error"), () -> asked + " gave " + Json.write(answer));
        return Json.obj(answer, "result");
    }

    /** Runs a script in the page, waits for its promise and returns its value. */
    Object run(String script) throws IOException {
        return value(script, evaluate(script));
    }

    // Runs a script that only looks at the page, which gives null while the page changes to another one.
    private Object look(String script) throws IOException {
        Map<String, Object> answer = evaluate(script);
        return PAGE_CHANGES.contains(Json.str(Json.obj(answer, "error"), "message", "")) ? null : value(script, answer);
    }

    private Map<String, Object> evaluate(String script) throws IOException {
        return ask("Runtime.evaluate", "expression", script, "awaitPromise", true, "returnByValue", true, "userGesture", true);
    }

    private static Object value(String script, Map<String, Object> answer) {
        Map<String, Object> got = result(script, answer);
        assertTrue(!got.containsKey("exceptionDetails"), () -> script + " failed with " + Json.write(got));
        return Json.obj(got, "result").get("value");
    }

    void open(String address) throws IOException {
        saveCoverage();
        call("Page.navigate", "url", address);
    }

    void reload() throws IOException {
        saveCoverage();
        call("Page.reload");
    }

    /** A condition that may not hold yet. */
    interface Condition {
        boolean holds() throws Exception;
    }

    static void until(Condition condition, String otherwise) throws Exception {
        long end = System.currentTimeMillis() + WAIT_MILLIS;
        while (!condition.holds()) {
            assertTrue(System.currentTimeMillis() < end, otherwise);
            Thread.sleep(LOOK_EVERY_MILLIS);
        }
    }

    /** A way to run a script in the page. */
    private interface Script {
        Object run(String script) throws IOException;
    }

    /** Waits until a script that only looks at the page gives true. */
    void untilTrue(String script) throws IOException, InterruptedException {
        untilTrue(script, this::look);
    }

    private void untilTrue(String script, Script way) throws IOException, InterruptedException {
        long end = System.currentTimeMillis() + WAIT_MILLIS;
        // What a script looks at may not be on the page yet.
        String patient = "(() => { try { return " + script + "; } catch (e) { return false; } })()";
        while (!Boolean.TRUE.equals(way.run(patient))) {
            assertTrue(System.currentTimeMillis() < end, () -> script + " never became true; the page shows " + text("body") + ", reported " + problems + " and waits for " + unanswered.values());
            Thread.sleep(LOOK_EVERY_MILLIS);
        }
    }

    /** Waits until every request of the page has its answer. */
    void untilQuiet() throws Exception {
        long end = System.currentTimeMillis() + WAIT_MILLIS;
        while (!unanswered.isEmpty()) {
            assertTrue(System.currentTimeMillis() < end, () -> "the page still waits for " + unanswered);
            Thread.sleep(LOOK_EVERY_MILLIS);
        }
    }

    /** Waits until an element shows this text. */
    void shows(String selector, String part) throws IOException, InterruptedException {
        untilTrue("[...document.querySelectorAll(" + Json.write(selector) + ")].some((e) => (e.innerText || e.value || '').includes(" + Json.write(part) + "))");
    }

    /** The text an element shows, or why it cannot be read. */
    String text(String selector) {
        try {
            return String.valueOf(run("(document.querySelector(" + Json.write(selector) + ") || {}).innerText"));
        } catch (IOException e) {
            return e.toString();
        }
    }

    void act(String element, String action) throws IOException, InterruptedException {
        // Asking a changed page again could do it twice.
        untilTrue("(() => { const e = " + element + "; if (!e) { return false; } " + action + " return true; })()", this::run);
    }

    /** Clicks the first visible button, link or label with exactly this text or name. */
    void click(String name) throws IOException, InterruptedException {
        act("test.button(" + Json.write(name) + ")", "e.click();");
    }

    /** Clicks a button in the table row that has a cell with this text. */
    void clickInRow(String cell, String name) throws IOException, InterruptedException {
        act("test.button(" + Json.write(name) + ", test.row(" + Json.write(cell) + "))", "e.click();");
    }

    /** Clicks a button in the panel with this title. */
    void clickInPanel(String title, String name) throws IOException, InterruptedException {
        act("test.button(" + Json.write(name) + ", test.panel(" + Json.write(title) + "))", "e.click();");
    }

    /** Clicks whatever a selector finds first. */
    void clickOn(String selector) throws IOException, InterruptedException {
        act("document.querySelector(" + Json.write(selector) + ")", "e.click();");
    }

    /** Puts a value into a field the way typing does. */
    void type(String selector, String value) throws IOException, InterruptedException {
        act("document.querySelector(" + Json.write(selector) + ")", "test.enter(e, " + Json.write(value) + ");");
    }

    /** Fills in the field that belongs to a label, in the panel with this title or anywhere when it is empty. */
    void fill(String title, String label, Object value) throws IOException, InterruptedException {
        String within = title.isEmpty() ? "null" : "test.panel(" + Json.write(title) + ")";
        act("test.field(" + Json.write(label) + ", " + within + ")", "test.enter(e, " + Json.write(value) + ");");
    }

    /** Chooses a file in the first file field a selector finds. */
    void choose(String selector, Path... files) throws IOException, InterruptedException {
        untilTrue("!!document.querySelector(" + Json.write(selector) + ")");
        Map<String, Object> found = call("Runtime.evaluate", "expression", "document.querySelector(" + Json.write(selector) + ")");
        call("DOM.setFileInputFiles", "files", Stream.of(files).map(Path::toString).toList(), "objectId", Json.str(Json.obj(found, "result"), "objectId", ""));
    }

    @Override
    public void close() throws IOException {
        saveCoverage();
        socket.abort();
        org.jtak.util.Proc.startedBy(process.toHandle()).forEach(ProcessHandle::destroy);
        process.destroy();
        assertTrue(Interruptible.succeeded(() -> process.waitFor(ANSWER_SECONDS, TimeUnit.SECONDS)), "the browser did not end");
        http.close();
        // The browser's helpers may still write for a moment after it has ended.
        Interruptible.finished(() -> Interruptible.pauseUntil(Duration.ofMillis(WAIT_MILLIS), this::isProfileDeleted));
    }

    private boolean isProfileDeleted() {
        try (Stream<Path> files = Files.walk(profile)) {
            for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(file);
            }
            return true;
        } catch (IOException | java.io.UncheckedIOException e) {
            return false;
        }
    }
}
