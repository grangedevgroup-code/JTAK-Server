package org.jtak.core;

import org.jtak.Config;
import org.jtak.Server;
import org.jtak.auth.Directory;
import org.jtak.store.Collection;
import org.jtak.util.Failures;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** Runs the programs listed in plugins.json as supervised server plugins with their own API accounts. */
public final class ServerPlugins implements AutoCloseable {
    private static final int STOP_WAIT_MS = 10_000;
    private static final int STOP_GRACE_MS = 15_000;
    // A plugin that ran this long before exiting gets its restart backoff reset.
    private static final long HEALTHY_RUN_MS = 60_000;
    private static final long MAX_BACKOFF_MS = 60_000;

    // Plugin output lines are cut to this length in the log.
    private static final int MAX_LOG_LINE_CHARS = 2000;
    // Plugin folders are checked for changes this often.
    private static final int RELOAD_CHECK_MS = 2000;
    private static final int MAX_SETTING_CHARS = 8192;
    // After a plugin exits, its output reader gets this long to pass on the last lines.
    private static final int READER_STOP_WAIT_MS = 2000;
    // This file in a plugin's folder says which process the plugin runs as.
    private static final String RUN_FILE = ".running";
    private static final byte[] NO_PLUGINS = "[]".getBytes(StandardCharsets.UTF_8);
    private static final long FIRST_RESTART_DELAY_MS = 1000;
    // A start time is worked out from the system clock, which may have been set in the meantime.
    private static final long START_TIME_SLACK_MS = 5000;
    private static final Logger LOG = Logger.getLogger(ServerPlugins.class.getName());
    private static final SecureRandom RANDOM = new SecureRandom();
    public static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,47}");
    public static final String SECRET_MASK = "********";
    private static final int LOG_LINES = 300;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Server server;
    private final Path file;
    private final Collection state;
    private final Map<String, Proc> procs = new TreeMap<>();
    private volatile boolean closed;
    private byte[] loaded;
    private boolean isUnreadable;
    private Thread watcher;

    /** One plugin as plugins.json describes it. */
    public record Def(String name, String command, List<String> args, String dir, Map<String, String> env,
            boolean admin, List<String> groups, boolean enabled) {
        String key() {
            return Json.write(Json.map("c", command, "a", args, "d", dir, "e", env, "ad", admin, "g", groups));
        }
    }

    /** A plugin's running process and what it printed. */
    static final class Proc {
        final Def def;
        final ArrayDeque<String> logs = new ArrayDeque<>();
        volatile String state = "stopped";
        volatile long pid;
        volatile Instant started;
        volatile int restarts;
        volatile String lastExit = "";
        volatile Instant nextStart;
        volatile String httpAddr = "";
        volatile Process process;
        volatile boolean stop;
        Thread thread;

        Proc(Def def) {
            this.def = def;
        }

        synchronized void log(String line) {
            logs.addLast(
                    LocalDateTime.now().format(STAMP)
                            + "  "
                            + (line.length() > MAX_LOG_LINE_CHARS ? line.substring(0, MAX_LOG_LINE_CHARS) : line));
            while (logs.size() > LOG_LINES) {
                logs.removeFirst();
            }
        }

        synchronized List<String> lines() {
            return new ArrayList<>(logs);
        }
    }

    public ServerPlugins(Server server) throws IOException {
        this.server = server;
        this.file = server.dataDir.resolve("plugins.json");
        this.state = server.store("server-plugins.jsonl");
    }

    /** Starts the plugins and watches plugins.json for changes. */
    public void start() {
        endLeftovers();
        reload();
        watcher = Thread.ofVirtual().name("plugins-watch").start(() -> {
            Runnable check = Jobs.repeatable("look for changes in plugins.json", this::reload);
            while (!closed && Interruptible.pause(RELOAD_CHECK_MS)) {
                check.run();
            }
        });
    }

    /** Ends plugins that kept running because the server was killed before it could stop them, or each would soon run twice. */
    private void endLeftovers() {
        Path folders = server.dataDir.resolve("plugins");
        if (!Files.isDirectory(folders)) {
            return;
        }
        try (java.nio.file.DirectoryStream<Path> all = Files.newDirectoryStream(folders)) {
            for (Path folder : all) {
                Path record = folder.resolve(RUN_FILE);
                if (!Files.isRegularFile(record)) {
                    continue;
                }
                ProcessHandle left = recorded(Files.readString(record));
                if (left != null) {
                    LOG.warning("ending plugin " + folder.getFileName() + ", which was still running after the server stopped unexpectedly");
                    terminate(left);
                }
                Files.deleteIfExists(record);
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "could not look for plugins left running", e);
        }
    }

    /** The running process a record names, or null when it ended, even if another program has its number now. */
    private static ProcessHandle recorded(String record) {
        String[] parts = record.strip().split(" ");
        try {
            long started = Long.parseLong(parts[parts.length - 1]);
            return ProcessHandle.of(Long.parseLong(parts[0])).filter(p -> p.info().startInstant()
                    .filter(at -> Math.abs(at.toEpochMilli() - started) < START_TIME_SLACK_MS).isPresent()).orElse(null);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void record(Path file, Process proc) {
        proc.info().startInstant().ifPresent(at -> {
            try {
                Files.writeString(file, proc.pid() + " " + at.toEpochMilli() + "\n");
            } catch (IOException e) {
                LOG.log(Level.WARNING, "could not record which process a plugin runs as", e);
            }
        });
    }

    // A missing file lists no plugins, and one that cannot be read is an error.
    private static byte[] contentOf(Path file) throws IOException {
        try {
            return Files.readAllBytes(file);
        } catch (java.nio.file.NoSuchFileException e) {
            return NO_PLUGINS;
        }
    }

    /** Reads and validates plugins.json. */
    public static List<Def> readDefs(Path file) throws IOException {
        return defsIn(contentOf(file));
    }

    private static List<Def> defsIn(byte[] content) throws IOException {
        List<Def> out = new ArrayList<>();
        Object parsed = Json.parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString());
        if (!(parsed instanceof List<?> list)) {
            throw new IOException("plugins.json must hold a list of plugins");
        }
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> raw)) {
                throw new IOException("every entry in plugins.json must be an object");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) raw;
            String name = Json.str(m, "name", "");
            if (!NAME.matcher(name).matches()) {
                throw new IOException("plugin name \"" + name + "\" must start with a letter or digit and use only letters, digits, dot, dash and underscore");
            }
            if (!seen.add(name.toLowerCase(Locale.ROOT))) {
                throw new IOException("two plugins are named " + name);
            }
            String command = Json.str(m, "command", "").strip();
            if (command.isEmpty()) {
                throw new IOException("plugin " + name + " has no command");
            }
            Map<String, String> env = new TreeMap<>();
            for (Map.Entry<String, Object> e : Json.obj(m, "env").entrySet()) {
                if (e.getKey().isEmpty() || e.getKey().contains("=") || e.getKey().indexOf(0) >= 0) {
                    throw new IOException("plugin " + name + " has an invalid environment variable name");
                }
                env.put(e.getKey(), String.valueOf(e.getValue()));
            }
            out.add(new Def(name, command, Json.strings(m, "args"), Json.str(m, "dir", ""), env,
                    Json.bool(m, "admin", false), Json.strings(m, "groups"), Json.bool(m, "enabled", true)));
        }
        return out;
    }

    /** Writes plugins.json readable only by its owner. */
    public static void writeDefs(Path file, List<Def> defs) throws IOException {
        List<Object> out = new ArrayList<>();
        for (Def d : defs) {
            Map<String, Object> m = Json.map("name", d.name(), "command", d.command(), "enabled", d.enabled());
            if (!d.args().isEmpty()) {
                m.put("args", d.args());
            }
            if (!d.dir().isEmpty()) {
                m.put("dir", d.dir());
            }
            if (!d.env().isEmpty()) {
                m.put("env", d.env());
            }
            if (d.admin()) {
                m.put("admin", true);
            }
            if (!d.groups().isEmpty()) {
                m.put("groups", d.groups());
            }
            out.add(m);
        }
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling("plugins.json.tmp");
        org.jtak.util.PrivateFiles.write(tmp, Json.pretty(out));
        org.jtak.util.PrivateFiles.shareWithOwner(file.getParent(), tmp, "rw-------");
        Files.move(
                tmp,
                file,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    /** Applies plugins.json by stopping removed or changed plugins and starting new ones. */
    public synchronized void reload() {
        byte[] content;
        try {
            content = contentOf(file);
            isUnreadable = false;
        } catch (IOException e) {
            if (!isUnreadable) {
                LOG.log(Level.WARNING, "plugins.json cannot be read, so the plugins stay as they are until it can", e);
            }
            isUnreadable = true;
            return;
        }
        if (Arrays.equals(content, loaded) || closed) {
            return;
        }
        loaded = content;
        List<Def> defs;
        try {
            defs = defsIn(content);
        } catch (IOException | RuntimeException e) {
            LOG.warning("plugins.json was not applied: " + Failures.reason(e));
            return;
        }
        Map<String, Def> want = new LinkedHashMap<>();
        for (Def d : defs) {
            want.put(d.name().toLowerCase(Locale.ROOT), d);
        }
        for (var it = procs.entrySet().iterator(); it.hasNext();) {
            var e = it.next();
            Def d = want.get(e.getKey());
            if (d != null && d.key().equals(e.getValue().def.key()) && d.name().equals(e.getValue().def.name())
                    && d.enabled() == e.getValue().def.enabled()) {
                continue;
            }
            stop(e.getValue());
            it.remove();
            if (d == null) {
                try {
                    forget(e.getValue().def.name());
                } catch (IOException | RuntimeException ex) {
                    LOG.warning("could not remove the account of plugin " + e.getValue().def.name() + ": " + Failures.reason(ex));
                }
            }
        }
        for (Map.Entry<String, Def> e : want.entrySet()) {
            if (!procs.containsKey(e.getKey())) {
                Proc p = new Proc(e.getValue());
                procs.put(e.getKey(), p);
                if (enabled(p.def)) {
                    launch(p);
                }
            }
        }
    }

    /** Whether a plugin should run, using the dashboard's choice when there is one. */
    public boolean enabled(Def d) {
        Map<String, Object> s = state.get(d.name().toLowerCase(Locale.ROOT));
        return s != null && s.get("enabled") instanceof Boolean b ? b : d.enabled();
    }

    private Map<String, Object> stateOf(String name) {
        Map<String, Object> s = state.get(name.toLowerCase(Locale.ROOT));
        return s == null ? Json.map("name", name.toLowerCase(Locale.ROOT)) : s;
    }

    public synchronized boolean exists(String name) {
        return procs.containsKey(name.toLowerCase(Locale.ROOT));
    }

    public synchronized List<Def> defs() {
        return procs.values().stream().map(p -> p.def).toList();
    }

    public List<String> names() {
        return defs().stream().map(Def::name).toList();
    }

    /** Switches a plugin on or off and remembers the choice. */
    public synchronized boolean setEnabled(String name, boolean on) {
        Proc p = procs.get(name.toLowerCase(Locale.ROOT));
        if (p == null) {
            return false;
        }
        boolean isRunning = enabled(p.def) && p.state.equals("running");
        Map<String, Object> s = stateOf(name);
        s.put("enabled", on);
        state.put(name.toLowerCase(Locale.ROOT), s);
        if (on && isRunning) {
            return true;
        }
        stop(p);
        if (on) {
            p.restarts = 0;
            launch(p);
        }
        return true;
    }

    public synchronized boolean restart(String name) {
        Proc p = procs.get(name.toLowerCase(Locale.ROOT));
        if (p == null) {
            return false;
        }
        stop(p);
        if (enabled(p.def)) {
            p.restarts = 0;
            launch(p);
        }
        return true;
    }

    public synchronized List<String> logs(String name) {
        Proc p = procs.get(name.toLowerCase(Locale.ROOT));
        return p == null ? null : p.lines();
    }

    /** The loopback address a running plugin serves its web page on, or empty. */
    public synchronized String httpAddr(String name) {
        Proc p = procs.get(name.toLowerCase(Locale.ROOT));
        return p == null || !p.state.equals("running") ? "" : p.httpAddr;
    }

    public synchronized Def def(String name) {
        Proc p = procs.get(name.toLowerCase(Locale.ROOT));
        return p == null ? null : p.def;
    }

    public Path pluginDir(String name) {
        return server.dataDir.resolve("plugins").resolve(name);
    }

    /** The folder a plugin runs in. */
    public Path workDir(Def d) {
        Path base = pluginDir(d.name());
        if (d.dir().isEmpty()) {
            return base;
        }
        Path p = Path.of(d.dir());
        return p.isAbsolute() ? p : base.resolve(p);
    }

    /** The plugin's plugin.json manifest, or an empty map. */
    public Map<String, Object> manifest(Def d) {
        Path f = workDir(d).resolve("plugin.json");
        try {
            if (Files.size(f) > 1 << 20) {
                return new LinkedHashMap<>();
            }
            return Json.parseObject(Files.readString(f));
        } catch (IOException | RuntimeException e) {
            // A plugin without a readable plugin.json has no manifest.
            return new LinkedHashMap<>();
        }
    }

    /** The setting definitions a manifest declares. */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> schema(Map<String, Object> manifest) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (manifest.get("settings") instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m && !Json.str((Map<String, Object>) m, "key", "").isEmpty()) {
                    out.add((Map<String, Object>) m);
                }
            }
        }
        return out;
    }

    /** A plugin's settings with the manifest defaults filled in. */
    public Map<String, String> settings(Def d, Map<String, Object> manifest) {
        Map<String, String> out = new TreeMap<>();
        for (Map<String, Object> s : schema(manifest)) {
            String def = Json.str(s, "default", "");
            if (!def.isEmpty()) {
                out.put(Json.str(s, "key", ""), def);
            }
        }
        for (Map.Entry<String, Object> e : Json.obj(stateOf(d.name()), "settings").entrySet()) {
            out.put(e.getKey(), String.valueOf(e.getValue()));
        }
        return out;
    }

    /** Validates and saves changed settings and restarts the plugin, returning an error text or null. */
    public synchronized String saveSettings(String name, Map<String, Object> body) {
        Proc p = procs.get(name.toLowerCase(Locale.ROOT));
        if (p == null) {
            return "no server plugin named " + name;
        }
        List<Map<String, Object>> schema = schema(manifest(p.def));
        Map<String, Object> s = stateOf(name);
        Map<String, Object> next = new TreeMap<>(Json.obj(s, "settings"));
        for (Map.Entry<String, Object> e : body.entrySet()) {
            String k = e.getKey();
            String v = e.getValue() == null ? "" : String.valueOf(e.getValue());
            if (v.length() > MAX_SETTING_CHARS) {
                return "setting " + k + " is too long";
            }
            Map<String, Object> def = null;
            for (Map<String, Object> x : schema) {
                if (Json.str(x, "key", "").equals(k)) {
                    def = x;
                }
            }
            if (!schema.isEmpty() && def == null) {
                return "the plugin has no setting " + k;
            }
            if (def != null) {
                String type = Json.str(def, "type", "text");
                String label = Json.str(def, "label", k);
                if (type.equals("secret") && v.equals(SECRET_MASK)) {
                    continue;
                }
                String bad = check(type, label, v, Json.strings(def, "options"));
                if (bad != null) {
                    return bad;
                }
                if (Json.bool(def, "required", false) && v.isBlank()) {
                    return label + " is required";
                }
            }
            next.put(k, v);
        }
        s.put("settings", next);
        state.put(name.toLowerCase(Locale.ROOT), s);
        stop(p);
        if (enabled(p.def)) {
            launch(p);
        }
        return null;
    }

    private static String check(String type, String label, String v, List<String> options) {
        switch (type) {
            case "number" -> {
                if (!v.isBlank()) {
                    try {
                        new java.math.BigDecimal(v.strip());
                    } catch (NumberFormatException ex) {
                        return label + " must be a number";
                    }
                }
            }
            case "bool" -> {
                if (!v.equals("true") && !v.equals("false")) {
                    return label + " must be true or false";
                }
            }
            case "select" -> {
                if (!v.isEmpty() && !options.contains(v)) {
                    return label + " must be one of " + String.join(", ", options);
                }
            }
            default -> {
                return null;
            }
        }
        return null;
    }

    /** Status of every plugin for the dashboard and the Marti plugin API. */
    public synchronized List<Map<String, Object>> status() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Proc p : procs.values()) {
            Def d = p.def;
            boolean on = enabled(d);
            Map<String, Object> m = Json.map("name", d.name(), "command", d.command(), "args", d.args(),
                    "dir", workDir(d).toString(), "enabled", on, "admin", d.admin(), "groups", d.groups(),
                    "env", new ArrayList<>(d.env().keySet()), "state", on ? p.state : "disabled",
                    "pid", p.pid, "restarts", p.restarts, "lastExit", p.lastExit,
                    "started", p.started == null ? "" : p.started.toString(),
                    "nextStart", p.nextStart == null ? "" : p.nextStart.toString());
            Map<String, Object> man = manifest(d);
            if (!man.isEmpty()) {
                List<Map<String, Object>> schema = schema(man);
                Map<String, String> settings = settings(d, man);
                for (Map<String, Object> s : schema) {
                    String k = Json.str(s, "key", "");
                    if (Json.str(s, "type", "").equals("secret") && !settings.getOrDefault(k, "").isEmpty()) {
                        settings.put(k, SECRET_MASK);
                    }
                }
                m.put("version", Json.str(man, "version", ""));
                m.put("description", Json.str(man, "description", ""));
                m.put("author", Json.str(man, "author", ""));
                m.put("homepage", Json.str(man, "homepage", ""));
                m.put("adminOnly", Json.bool(man, "adminOnly", false));
                m.put("schema", schema);
                m.put("settings", settings);
                if (Json.bool(man, "http", false)) {
                    m.put("page", Json.str(man, "page", d.name()));
                    m.put("url", "/plugins/" + d.name() + "/");
                }
            }
            out.add(m);
        }
        return out;
    }

    /** Pages that plugins serve, for the dashboard menu. */
    public synchronized List<Map<String, Object>> pages(boolean admin) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Proc p : procs.values()) {
            if (!enabled(p.def)) {
                continue;
            }
            Map<String, Object> man = manifest(p.def);
            if (!Json.bool(man, "http", false) || Json.bool(man, "adminOnly", false) && !admin) {
                continue;
            }
            out.add(Json.map("name", p.def.name(), "page", Json.str(man, "page", p.def.name()),
                    "url", "/plugins/" + p.def.name() + "/", "description", Json.str(man, "description", "")));
        }
        return out;
    }

    // A plugin that is switched on while the server closes is not started.
    private void launch(Proc p) {
        p.stop = closed;
        p.thread = Thread.ofVirtual().name("plugin-" + p.def.name()).start(Interruptible.loop(() -> supervise(p)));
    }

    private void stop(Proc p) {
        p.stop = true;
        Process proc = p.process;
        if (proc != null) {
            terminate(proc.toHandle());
        }
        Thread t = p.thread;
        if (t != null) {
            t.interrupt();
            Interruptible.finished(() -> t.join(STOP_WAIT_MS));
        }
        p.state = "stopped";
        p.pid = 0;
        p.nextStart = null;
    }

    private static void terminate(ProcessHandle proc) {
        List<ProcessHandle> kids = org.jtak.util.Proc.startedBy(proc);
        proc.destroy();
        kids.forEach(ProcessHandle::destroy);
        boolean ended = proc.onExit().thenApply(p -> true).completeOnTimeout(false, 5, TimeUnit.SECONDS).join();
        if (!ended) {
            proc.destroyForcibly();
            kids.forEach(ProcessHandle::destroyForcibly);
        }
    }

    private void supervise(Proc p) throws InterruptedException {
        long delay = 0;
        while (!p.stop) {
            long began = System.currentTimeMillis();
            String why;
            try {
                why = runOnce(p);
            } catch (IOException | RuntimeException e) {
                why = Failures.reason(e);
                p.log("JTAK: " + why);
            }
            if (p.stop) {
                return;
            }
            delay = restartDelay(delay, System.currentTimeMillis() - began);
            p.state = "restarting";
            p.pid = 0;
            p.lastExit = why;
            p.restarts++;
            p.nextStart = Instant.now().plusMillis(delay);
            p.log("JTAK: plugin " + why + "; starting again in " + delay / 1000 + "s");
            LOG.warning("server plugin " + p.def.name() + " stopped: " + why);
            Thread.sleep(delay);
        }
    }

    // Waits twice as long after each short run, and starts over after a run that lasted.
    static long restartDelay(long last, long ranMs) {
        return last == 0 || ranMs >= HEALTHY_RUN_MS ? FIRST_RESTART_DELAY_MS : Math.min(last * 2, MAX_BACKOFF_MS);
    }

    /** The java launcher of the runtime JTAK itself runs on, so Java plugins need no other install. */
    static String javaCommand(Path runtime, String os) {
        Path bin = runtime.resolve("bin");
        Path exe = bin.resolve(os.startsWith("Windows") ? "java.exe" : "java");
        return Files.isExecutable(exe) ? exe.toString() : "java";
    }

    private String runOnce(Proc p) throws IOException, InterruptedException {
        Def d = p.def;
        Path dir = pluginDir(d.name());
        Files.createDirectories(dir);
        Path work = workDir(d);
        String command = d.command();
        if (command.equals("java") || command.equalsIgnoreCase("java.exe")) {
            command = javaCommand(Path.of(System.getProperty("java.home")), System.getProperty("os.name", ""));
        }
        if ((command.contains("/") || command.contains("\\")) && !Path.of(command).isAbsolute()) {
            command = work.resolve(command).toString();
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(command);
        cmd.addAll(d.args());
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(work.toFile());
        Map<String, String> env = pb.environment();
        Map<String, Object> man = manifest(d);
        for (Map.Entry<String, String> e : environment(d, man, p).entrySet()) {
            env.put("JTAK_" + e.getKey(), e.getValue());
            env.put("GOLANGTAKSERVER_" + e.getKey(), e.getValue());
        }
        env.putAll(d.env());
        pb.redirectErrorStream(true);
        p.state = "starting";
        Process proc = pb.start();
        Path record = dir.resolve(RUN_FILE);
        record(record, proc);
        p.process = proc;
        p.pid = proc.pid();
        p.started = Instant.now();
        p.nextStart = null;
        p.state = "running";
        p.log("JTAK: started " + command + " (process " + proc.pid() + ")");
        LOG.info("server plugin " + d.name() + " started as process " + proc.pid());
        Thread reader = Thread.ofVirtual().start(() -> pipe(p, proc.getInputStream()));
        int code;
        try {
            code = proc.waitFor();
        } catch (InterruptedException e) {
            terminate(proc.toHandle());
            throw e;
        } finally {
            Files.deleteIfExists(record);
        }
        reader.join(READER_STOP_WAIT_MS);
        p.process = null;
        if (p.stop) {
            p.log("JTAK: plugin stopped");
            return "stopped";
        }
        return "exited with status " + code;
    }

    /** The variables a plugin gets, without their prefix. */
    private Map<String, String> environment(Def d, Map<String, Object> man, Proc p) throws IOException {
        Map<String, String> vars = new LinkedHashMap<>();
        Config c = server.config();
        String host = c.bind.equals("0.0.0.0") || c.bind.equals("::") || c.bind.isBlank() ? "127.0.0.1" : c.bind;
        String hostPort = org.jtak.util.Hosts.forUrl(host) + ":";
        vars.put("PLUGIN", d.name());
        vars.put("PLUGIN_DATA", pluginDir(d.name()).toString());
        vars.put("TOKEN", token(d));
        vars.put("CA", server.ca.dir().resolve("ca.pem").toString());
        vars.put("VERSION", server.version);
        vars.put("SERVER_NAME", c.name);
        if (c.httpPort > 0) {
            vars.put("URL", "http://" + hostPort + c.httpPort);
            vars.put("STREAM_URL", "ws://" + hostPort + c.httpPort + "/api/stream");
        } else if (c.httpsPort > 0) {
            vars.put("URL", "https://" + hostPort + c.httpsPort);
            vars.put("STREAM_URL", "wss://" + hostPort + c.httpsPort + "/api/stream");
        }
        if (c.tcpPort > 0) {
            vars.put("COT_TCP", hostPort + c.tcpPort);
        }
        vars.put("PLUGIN_SETTINGS", Json.write(settings(d, man)));
        p.httpAddr = "";
        if (Json.bool(man, "http", false)) {
            try (ServerSocket s = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
                p.httpAddr = "127.0.0.1:" + s.getLocalPort();
            }
            vars.put("PLUGIN_HTTP", p.httpAddr);
        }
        return vars;
    }

    static void pipe(Proc p, InputStream in) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            StringBuilder line = new StringBuilder();
            int before = '\n';
            for (int c; (c = r.read()) >= 0; before = c) {
                if (c == '\n' && before == '\r') {
                    continue;
                }
                if (c == '\n' || c == '\r') {
                    p.log(line.toString().stripTrailing());
                    line.setLength(0);
                } else if (line.length() < MAX_LOG_LINE_CHARS) {
                    line.append((char) c);
                }
            }
            if (!line.isEmpty()) {
                p.log(line.toString().stripTrailing());
            }
        } catch (IOException e) {
            LOG.finest("plugin output ended");
        }
    }

    /** The user name of a plugin's own account. */
    public static String user(String name) {
        return "plugin-" + name.toLowerCase(Locale.ROOT);
    }

    /** Creates the plugin's account if needed and returns a working API token, reusing the saved one. */
    private String token(Def d) throws IOException {
        String user = user(d.name());
        Directory dir = server.directory;
        Directory.User u = dir.user(user);
        List<String> groups = d.groups().isEmpty() ? server.config().defaultGroups : d.groups();
        if (u == null || u.admin() != d.admin() || !u.inGroups().equals(groups) || !u.outGroups().equals(groups)) {
            byte[] pw = new byte[24];
            RANDOM.nextBytes(pw);
            dir.putUser(user, u == null ? Base64.getUrlEncoder().withoutPadding().encodeToString(pw) + "aA1!" : null,
                    d.admin(), groups, groups);
        }
        Path f = pluginDir(d.name()).resolve(".token");
        if (Files.exists(f)) {
            String saved = Files.readString(f).strip();
            if (user.equalsIgnoreCase(String.valueOf(server.tokens.userFor(saved)))) {
                return saved;
            }
        }
        for (Map<String, Object> t : server.tokens.list(user)) {
            server.tokens.delete(Json.str(t, "id", ""));
        }
        String secret = server.tokens.create(user, "server plugin " + d.name(), 0).token();
        org.jtak.util.PrivateFiles.write(f, secret + "\n");
        return secret;
    }

    /** Removes a plugin's account, tokens and saved state. */
    public void forget(String name) throws IOException {
        String user = user(name);
        for (Map<String, Object> t : server.tokens.list(user)) {
            server.tokens.delete(Json.str(t, "id", ""));
        }
        if (server.directory.user(user) != null) {
            server.directory.deleteUser(user);
        }
        state.delete(name.toLowerCase(Locale.ROOT));
        Files.deleteIfExists(pluginDir(name).resolve(".token"));
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (watcher != null) {
            watcher.interrupt();
        }
        List<Thread> waits = new ArrayList<>();
        for (Proc p : procs.values()) {
            waits.add(Thread.ofVirtual().start(() -> stop(p)));
        }
        for (Thread t : waits) {
            Interruptible.finished(() -> t.join(STOP_GRACE_MS));
        }
    }
}
