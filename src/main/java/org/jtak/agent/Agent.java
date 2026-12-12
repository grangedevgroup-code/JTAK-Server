package org.jtak.agent;

import org.jtak.install.Installer;
import org.jtak.util.Json;
import org.jtak.util.Proc;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** The root helper that runs a fixed list of server control actions requested through files. */
public final class Agent implements Runnable {
    private static final long HEARTBEAT_INTERVAL_MS = 10_000;

    private static final int POLL_MS = 2000;
    // Commands that install or change the system may take a minute and a half, while checks should be quick.
    private static final int CHANGE_TIMEOUT_SECONDS = 90;
    private static final int CHECK_TIMEOUT_SECONDS = 30;
    private static final Logger LOG = Logger.getLogger("jtak.agent");
    public static final List<String> ACTIONS = List.of("restart", "reboot", "update", "tailscale-up", "tailscale-down",
            "zerotier-join", "zerotier-leave", "vpn-status", "firewall");
    private static final Pattern ZT_NETWORK = Pattern.compile("[0-9a-fA-F]{16}");
    private static final Pattern TS_KEY = Pattern.compile("tskey-[A-Za-z0-9-]{1,200}");
    private static final Pattern HOSTNAME = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?");
    private static final Pattern REQUEST_NAME = Pattern.compile("[0-9a-f-]{36}\\.json");
    private static final int KEEP_RESULTS = 200;
    private static final String WINDOWS_SERVER_TASK = "JTAK Server";
    // How long the Windows swap waits for the stopped server to let go of its program file.
    private static final long SWAP_WAIT_MILLIS = 60_000;
    private static final long SWAP_RETRY_MILLIS = 1000;
    // Staged temporary files older than this were left by a crash, since a download takes minutes at most.
    private static final java.time.Duration UNFINISHED_AGE = java.time.Duration.ofHours(1);

    private final AgentFiles files;
    private final Path home;
    private final Path dataDir;
    private final Installer.Layout layout;
    private volatile boolean stop;

    public Agent(Path dataDir, Path home) {
        this.files = new AgentFiles(dataDir);
        this.dataDir = dataDir;
        this.home = home;
        this.layout = Installer.defaults(home);
    }

    public void stop() {
        stop = true;
    }

    @Override
    public void run() {
        try {
            files.prepare(true);
            files.removeUnfinished(UNFINISHED_AGE);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "agent could not prepare its folders", e);
        }
        long lastBeat = 0;
        while (!stop) {
            try {
                if (System.currentTimeMillis() - lastBeat > HEARTBEAT_INTERVAL_MS) {
                    heartbeat();
                    lastBeat = System.currentTimeMillis();
                }
                for (Path p : pending()) {
                    handle(p);
                }
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException | RuntimeException e) {
                LOG.log(Level.WARNING, "agent loop error", e);
            }
        }
    }

    private List<Path> pending() throws IOException {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(files.requests())) {
            for (Path p : ds) {
                if (REQUEST_NAME.matcher(p.getFileName().toString()).matches()) {
                    out.add(p);
                } else if (Files.isRegularFile(p)) {
                    Files.deleteIfExists(p);
                }
            }
        }
        out.sort(null);
        return out;
    }

    void heartbeat() throws IOException {
        files.writeResult("agent", Json.map("alive", Instant.now().toString(), "os", layout.os(),
                "serviceManager", new Installer(layout, true).detect().name().toLowerCase(java.util.Locale.ROOT),
                "home", home.toString(), "vpn", vpnStatus()));
    }

    /** One finished action. */
    record Outcome(boolean ok, String message, String output) {
    }

    void handle(Path p) throws IOException {
        String id = p.getFileName().toString().replace(".json", "");
        Map<String, Object> req;
        try {
            req = Files.size(p) > 64 * 1024 ? null : Json.parseObject(Files.readString(p, StandardCharsets.UTF_8));
            if (req == null) {
                Files.deleteIfExists(p);
                files.writeResult(id, result(id, "", new Outcome(false, "request too large", "")));
                return;
            }
        } catch (Json.ParseException | ClassCastException e) {
            Files.deleteIfExists(p);
            files.writeResult(id, result(id, "", new Outcome(false, "unreadable request", "")));
            return;
        }
        Files.deleteIfExists(p);
        String action = Json.str(req, "action", "");
        Map<String, Object> args = Json.obj(req, "args");
        LOG.info("agent action " + action + " requested by " + Json.str(req, "by", "?"));
        files.writeResult(id, Json.map("id", id, "action", action, "running", true));
        Outcome o;
        try {
            o = perform(action, args);
        } catch (IllegalArgumentException e) {
            o = new Outcome(false, e.getMessage(), "");
        } catch (IOException e) {
            o = new Outcome(false, "failed: " + e.getMessage(), "");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            o = new Outcome(false, "interrupted", "");
        }
        files.writeResult(id, result(id, action, o));
        files.trimResults(KEEP_RESULTS);
    }

    private static Map<String, Object> result(String id, String action, Outcome o) {
        return Json.map("id", id, "action", action, "ok", o.ok(), "message", o.message(), "output", o.output(),
                "finished", Instant.now().toString());
    }

    /** Checks an action and its arguments without running anything. */
    public static void validate(String action, Map<String, Object> args) {
        if (!ACTIONS.contains(action)) {
            throw new IllegalArgumentException("unknown action " + action);
        }
        switch (action) {
            case "update" -> {
                if (!Json.str(args, "file", "").matches("[0-9a-f]{64}\\.jar")) {
                    throw new IllegalArgumentException("update needs a staged jar");
                }
            }
            case "tailscale-up" -> {
                String key = Json.str(args, "authKey", "");
                if (!key.isEmpty() && !TS_KEY.matcher(key).matches()) {
                    throw new IllegalArgumentException("a Tailscale auth key starts with tskey-");
                }
                String host = Json.str(args, "hostname", "");
                if (!host.isEmpty() && !HOSTNAME.matcher(host).matches()) {
                    throw new IllegalArgumentException("the host name may hold letters, digits and dashes");
                }
            }
            case "zerotier-join", "zerotier-leave" -> {
                if (!ZT_NETWORK.matcher(Json.str(args, "network", "")).matches()) {
                    throw new IllegalArgumentException("a ZeroTier network id is 16 hexadecimal characters");
                }
            }
            default -> {
                if (!args.isEmpty()) {
                    throw new IllegalArgumentException(action + " takes no arguments");
                }
            }
        }
    }

    /** Runs an action straight away, for the command line, and returns whether it worked and what it said. */
    public String[] runNow(String action, Map<String, Object> args) throws IOException, InterruptedException {
        Outcome o = perform(action, args);
        return new String[] {o.ok() ? "ok" : "failed", o.message(), o.output()};
    }

    /** Copies a local program file into staging and returns its staged name. */
    public String stageFile(Path jar) throws IOException {
        files.prepare(true);
        try (InputStream in = Files.newInputStream(jar)) {
            return files.stage(in, 512L << 20);
        }
    }

    public Map<String, Object> status() {
        return Json.map("os", layout.os(), "home", home.toString(), "vpn", vpnStatus());
    }

    /** True when this process runs as root or as a Windows administrator. */
    static boolean privileged() {
        if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) {
            return "root".equals(System.getProperty("user.name"));
        }
        try {
            return exec(10, "net", "session").ok();
        } catch (IOException e) {
            // When the check cannot run, the agent is treated as not elevated.
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    Outcome perform(String action, Map<String, Object> args) throws IOException, InterruptedException {
        validate(action, args);
        if (!action.equals("vpn-status") && !privileged()) {
            return new Outcome(false, action + " needs the control service to run with administrator rights", "");
        }
        return switch (action) {
            case "restart" -> restart();
            case "reboot" -> reboot();
            case "update" -> update(Json.str(args, "file", ""), Json.str(args, "sha256", ""));
            case "tailscale-up" -> Vpn.tailscaleUp(this, Json.str(args, "authKey", ""), Json.str(args, "hostname", ""));
            case "tailscale-down" -> Vpn.tailscaleDown();
            case "zerotier-join" -> Vpn.zerotier(this, "join", Json.str(args, "network", "").toLowerCase(java.util.Locale.ROOT));
            case "zerotier-leave" -> Vpn.zerotier(this, "leave", Json.str(args, "network", "").toLowerCase(java.util.Locale.ROOT));
            case "vpn-status" -> {
                heartbeat();
                yield new Outcome(true, "status refreshed", "");
            }
            case "firewall" -> firewall();
            default -> throw new IllegalArgumentException("unknown action " + action);
        };
    }

    Path dataDir() {
        return dataDir;
    }

    /** Opens the ports the saved settings listen on, as the service does before it starts. */
    private Outcome firewall() throws IOException, InterruptedException {
        Installer.Layout at =
                new Installer.Layout(
                        layout.home(), layout.launcher(), dataDir, layout.log(), layout.os());
        int[][] ports = Installer.ports(org.jtak.Config.load(dataDir.resolve("config.json")), dataDir);
        org.jtak.install.Firewall.apply(new Installer(at, false), layout.os(), ports[0], ports[1]);
        return new Outcome(true, "firewall opened for TCP " + java.util.Arrays.toString(ports[0]) + " and UDP "
                + java.util.Arrays.toString(ports[1]), "");
    }

    String os() {
        return layout.os();
    }

    /** Runs a command without a shell and returns its exit code and output. */
    static Run exec(long seconds, String... cmd) throws IOException, InterruptedException {
        Proc.Result r = Proc.run(seconds, cmd);
        return new Run(r.code(), r.output());
    }

    /** A finished command. */
    record Run(int code, String output) {
        boolean ok() {
            return code == 0;
        }
    }

    static String which(String cmd) {
        String path = System.getenv("PATH");
        List<String> dirs = new ArrayList<>();
        if (path != null) {
            dirs.addAll(List.of(path.split(java.io.File.pathSeparator)));
        }
        dirs.addAll(List.of("/usr/local/sbin", "/usr/local/bin", "/usr/sbin", "/usr/bin", "/sbin", "/bin",
                "/opt/homebrew/bin", "C:\\Program Files\\Tailscale", "C:\\ProgramData\\ZeroTier\\One"));
        for (String dir : dirs) {
            for (String n : List.of(cmd, cmd + ".exe", cmd + ".bat")) {
                Path p = Path.of(dir, n);
                if (Files.isExecutable(p)) {
                    return p.toString();
                }
            }
        }
        return null;
    }

    private Installer.Manager manager() {
        return new Installer(layout, true).detect();
    }

    private Outcome restart() throws IOException, InterruptedException {
        String[] cmd = switch (manager()) {
            case SYSTEMD -> new String[] {"systemctl", "restart", "jtak"};
            case OPENRC -> new String[] {"rc-service", "jtak", "restart"};
            case RUNIT -> new String[] {"sv", "restart", "jtak"};
            case RCD -> new String[] {"service", "jtak", "restart"};
            case SYSVINIT -> new String[] {"/etc/init.d/jtak", "restart"};
            case OPENBSD_RC -> new String[] {"rcctl", "restart", "jtak"};
            case NETBSD_RC -> new String[] {"/etc/rc.d/jtak", "restart"};
            case LAUNCHD -> new String[] {"launchctl", "kickstart", "-k", "system/org.jtak.server"};
            case WINDOWS -> new String[] {org.jtak.util.Proc.windowsTool("cmd"), "/c",
                    "\"" + org.jtak.util.Proc.windowsTool("schtasks") + "\" /End /TN \"JTAK Server\" & \""
                            + org.jtak.util.Proc.windowsTool("timeout") + "\" /t 3 /nobreak & \""
                            + org.jtak.util.Proc.windowsTool("schtasks") + "\" /Run /TN \"JTAK Server\""};
            case NONE -> null;
        };
        if (cmd == null) {
            return new Outcome(false, "JTAK is not running as a service here, so it cannot be restarted for you", "");
        }
        if (manager() == Installer.Manager.WINDOWS || manager() == Installer.Manager.LAUNCHD) {
            new ProcessBuilder(cmd).redirectErrorStream(true).start();
            return new Outcome(true, "restarting", "");
        }
        Run r = exec(CHANGE_TIMEOUT_SECONDS, cmd);
        return new Outcome(r.ok(), r.ok() ? "restarted" : "restart failed", r.output());
    }

    private Outcome reboot() throws IOException, InterruptedException {
        String[] cmd = switch (layout.os()) {
            case "windows" -> new String[] {"shutdown", "/r", "/t", "10", "/c", "JTAK Server administrator reboot"};
            case "macos", "freebsd", "openbsd", "netbsd", "dragonfly" -> new String[] {"shutdown", "-r", "+1"};
            default -> which("systemctl") != null ? new String[] {"systemctl", "reboot"}
                    : new String[] {"shutdown", "-r", "+1"};
        };
        Run r = exec(CHECK_TIMEOUT_SECONDS, cmd);
        return new Outcome(r.ok(), r.ok() ? "the host is rebooting" : "reboot failed", r.output());
    }

    public static String sha256(Path p) throws IOException {
        try (InputStream in = Files.newInputStream(p)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The JTAK version a jar reports, or an empty string when it is not a JTAK Server jar. */
    public static String jarVersion(Path jar) {
        try (java.util.jar.JarFile j = new java.util.jar.JarFile(jar.toFile())) {
            java.util.jar.Manifest m = j.getManifest();
            if (m == null || j.getEntry("org/jtak/Main.class") == null) {
                return "";
            }
            String v = m.getMainAttributes().getValue("Implementation-Version");
            return v == null ? "" : v;
        } catch (IOException e) {
            return "";
        }
    }

    private Outcome update(String file, String expectSha) throws IOException, InterruptedException {
        files.removeUnfinished(UNFINISHED_AGE);
        Path staged = files.staged().resolve(file);
        if (!Files.isRegularFile(staged)) {
            return new Outcome(false, "the staged update is missing", "");
        }
        String sha = sha256(staged);
        if (!file.equals(sha + ".jar") || !expectSha.isEmpty() && !expectSha.equalsIgnoreCase(sha)) {
            Files.deleteIfExists(staged);
            return new Outcome(false, "the staged update does not match its checksum", "");
        }
        String version = jarVersion(staged);
        if (version.isEmpty()) {
            Files.deleteIfExists(staged);
            return new Outcome(false, "the file is not a JTAK Server program", "");
        }
        Path jar = home.resolve("lib").resolve("jtak-server.jar");
        if (!Files.isRegularFile(jar)) {
            return new Outcome(false, "the installed program was not found at " + jar, "");
        }
        boolean windows = manager() == Installer.Manager.WINDOWS;
        if (windows && runsFrom(jar)) {
            Files.deleteIfExists(staged);
            return new Outcome(false, "server control runs from the program it would replace; run the installer once"
                    + " to turn on updates", "");
        }
        Path next = prepareProgram(staged, jar);
        if (windows) {
            return replaceOnWindows(next, jar, version);
        }
        swapProgram(next, jar, version);
        Outcome restarted = restart();
        return new Outcome(restarted.ok(), restarted.ok() ? "updated to " + version + " and restarting"
                : "updated to " + version + " but the restart failed; restart the service by hand", restarted.output());
    }

    // Keeps the running program as the previous one and writes the new one beside it, flushed to disk.
    Path prepareProgram(Path staged, Path jar) throws IOException {
        Files.copy(jar, jar.resolveSibling("jtak-server.jar.prev"), StandardCopyOption.REPLACE_EXISTING);
        Path next = jar.resolveSibling("jtak-server.jar.new");
        copyDurably(staged, next);
        matchAccess(jar, next);
        Files.deleteIfExists(staged);
        return next;
    }

    // Gives the new program the running program's owner, group and permissions, so the service user can read it.
    private static void matchAccess(Path from, Path to) throws IOException {
        java.nio.file.attribute.PosixFileAttributeView source =
                Files.getFileAttributeView(from, java.nio.file.attribute.PosixFileAttributeView.class);
        java.nio.file.attribute.PosixFileAttributeView target =
                Files.getFileAttributeView(to, java.nio.file.attribute.PosixFileAttributeView.class);
        if (source == null || target == null) {
            return;
        }
        java.nio.file.attribute.PosixFileAttributes a = source.readAttributes();
        target.setOwner(a.owner());
        target.setGroup(a.group());
        target.setPermissions(a.permissions());
    }

    // Puts the new program in place in one step and records its version.
    void swapProgram(Path next, Path jar, String version) throws IOException {
        Files.move(next, jar, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        writeVersion(version);
        LOG.info("installed JTAK Server " + version + "; the previous program is kept beside it");
    }

    // Copies a file and flushes it to disk, so a power loss after the following rename cannot leave it empty.
    private static void copyDurably(Path from, Path to) throws IOException {
        Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
        try (java.nio.channels.FileChannel c = java.nio.channels.FileChannel.open(to,
                java.nio.file.StandardOpenOption.WRITE)) {
            c.force(true);
        }
    }

    // Replaces the VERSION file in one step, so a crash leaves the old or the new version and never a partial one.
    private void writeVersion(String version) throws IOException {
        Path versionFile = home.resolve("VERSION");
        if (!Files.isRegularFile(versionFile)) {
            return;
        }
        Path tmp = versionFile.resolveSibling("VERSION.new");
        Files.writeString(tmp, version + "\n");
        Files.move(tmp, versionFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    // True when this agent runs from the given program file, which Windows then keeps from being replaced.
    private static boolean runsFrom(Path jar) {
        try {
            Path self = Path.of(Agent.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return Files.isSameFile(self, jar);
        } catch (java.net.URISyntaxException | IOException | RuntimeException e) {
            return false;
        }
    }

    // Stops the Windows server task, which holds its program open, swaps the program in, and starts the task again.
    private Outcome replaceOnWindows(Path next, Path jar, String version) throws IOException, InterruptedException {
        String schtasks = Proc.windowsTool("schtasks");
        exec(CHECK_TIMEOUT_SECONDS, schtasks, "/End", "/TN", WINDOWS_SERVER_TASK);
        boolean moved = false;
        long deadline = System.currentTimeMillis() + SWAP_WAIT_MILLIS;
        while (!moved && System.currentTimeMillis() < deadline) {
            try {
                Files.move(next, jar, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                moved = true;
            } catch (IOException e) {
                Thread.sleep(SWAP_RETRY_MILLIS);
            }
        }
        if (moved) {
            writeVersion(version);
            LOG.info("installed JTAK Server " + version + "; the previous program is kept beside it");
        } else {
            Files.deleteIfExists(next);
        }
        Run started = exec(CHECK_TIMEOUT_SECONDS, schtasks, "/Run", "/TN", WINDOWS_SERVER_TASK);
        if (!moved) {
            return new Outcome(false, "the server kept its program open, so the update was not installed", started.output());
        }
        return new Outcome(started.ok(), started.ok() ? "updated to " + version + " and restarting"
                : "updated to " + version + " but the server task did not start", started.output());
    }

    /** Tailscale and ZeroTier addresses and names found in an agent status report. */
    public static List<String> vpnNames(Map<String, Object> agentStatus) {
        return Vpn.names(Json.obj(agentStatus, "vpn"));
    }

    Map<String, Object> vpnStatus() {
        return Json.map("tailscale", Vpn.tailscaleStatus(), "zerotier", Vpn.zerotierStatus());
    }
}
