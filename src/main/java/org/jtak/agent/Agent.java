package org.jtak.agent;

import org.jtak.Main;
import org.jtak.core.Updates;
import org.jtak.install.Installer;
import org.jtak.store.DataFolderLock;
import org.jtak.util.Digests;
import org.jtak.util.Failures;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.jtak.util.Proc;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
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
    public static final List<String> ACTIONS = Action.names();
    private static final Pattern ZT_NETWORK = Pattern.compile("[0-9a-fA-F]{16}");
    private static final Pattern TS_KEY = Pattern.compile("tskey-[A-Za-z0-9-]{1,200}");
    private static final Pattern HOSTNAME = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?");
    private static final Pattern REQUEST_NAME = Pattern.compile("[0-9a-f-]{36}\\.json");
    private static final int KEEP_RESULTS = 200;
    private static final String WINDOWS_SERVER_TASK = "JTAK Server";
    // The Windows launcher sets this when it starts the agent again after RELAUNCH_EXIT_CODE.
    private static final String RELAUNCH_VARIABLE = "JTAK_RELAUNCH";
    /** The exit code that asks the launcher or service manager to start the updated agent. */
    public static final int RELAUNCH_EXIT_CODE = 75;
    private static final long SWAP_RETRY_MILLIS = 1000;
    private static final int START_ATTEMPTS = 12;
    // Staged temporary files older than this were left by a crash, since a download takes minutes at most.
    private static final Duration UNFINISHED_AGE = Duration.ofHours(1);

    // How long Windows may take to end the server or to start it, which tests shorten.
    long swapWaitMillis = 60_000;
    // Whether a server uses the data folder, which tests replace.
    BooleanSupplier isServerRunning;
    private final AgentFiles files;
    private final Path home;
    private final Path dataDir;
    private final Installer.Layout layout;
    private final PublicKey releaseKey;
    private volatile boolean stop;
    private volatile boolean programReplaced;

    public Agent(Path dataDir, Path home) {
        this(dataDir, home, ReleaseSignature.releaseKey());
    }

    Agent(Path dataDir, Path home, PublicKey releaseKey) {
        this.releaseKey = releaseKey;
        this.files = new AgentFiles(dataDir);
        this.dataDir = dataDir;
        this.isServerRunning = () -> !DataFolderLock.isFree(dataDir);
        this.home = home;
        this.layout = Installer.defaults(home);
    }

    public void stop() {
        stop = true;
    }

    @Override
    public void run() {
        prepareFolders();
        FileTime startedFrom = modified(installedProgram());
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
                if (isNewProgram(installedProgram(), startedFrom) && startsAgain()) {
                    programReplaced = true;
                    LOG.info("the agent is restarting into the new program");
                    return;
                }
            } catch (IOException | RuntimeException e) {
                LOG.log(Level.WARNING, "agent loop error", e);
                prepareFolders();
            }
            if (!Interruptible.pause(POLL_MS)) {
                return;
            }
        }
    }

    // Creates the request, staging and result folders that are missing and clears old unfinished downloads.
    private void prepareFolders() {
        try {
            files.prepare(true);
            files.removeUnfinished(UNFINISHED_AGE);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "agent could not prepare its folders", e);
        }
    }

    /** True when the agent stopped so that it can be started from the new program. */
    public boolean programReplaced() {
        return programReplaced;
    }

    private Path installedProgram() {
        return home.resolve("lib").resolve("jtak-server.jar");
    }

    private static FileTime modified(Path program) {
        try {
            return Files.getLastModifiedTime(program);
        } catch (IOException e) {
            // A program that is missing or being replaced has no time yet.
            return null;
        }
    }

    // True once a whole program with another time stands where the agent's own program was.
    static boolean isNewProgram(Path program, FileTime startedFrom) {
        FileTime now = modified(program);
        return startedFrom != null && now != null && !now.equals(startedFrom) && !jarVersion(program).isEmpty();
    }

    // Every service manager starts a stopped agent again except Windows, where the launcher does it.
    private boolean startsAgain() {
        return switch (manager()) {
            case NONE -> false;
            case WINDOWS -> System.getenv(RELAUNCH_VARIABLE) != null;
            default -> true;
        };
    }

    // Lists the waiting requests and passes over folders, links and pipes, which would keep the service from its work.
    List<Path> pending() throws IOException {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(files.requests())) {
            for (Path p : ds) {
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                if (REQUEST_NAME.matcher(p.getFileName().toString()).matches()) {
                    out.add(p);
                } else if (isAbandoned(p)) {
                    Files.deleteIfExists(p);
                }
            }
        }
        out.sort(null);
        return out;
    }

    // True for a file no request writer is still working on.
    static boolean isAbandoned(Path p) {
        FileTime written = modified(p);
        return written != null && written.toInstant().isBefore(Instant.now().minus(UNFINISHED_AGE));
    }

    void heartbeat() throws IOException {
        files.writeResult("agent", Json.map("alive", Instant.now().toString(), "version", Main.version(), "os", layout.os(),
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
        } catch (Json.ParseException | ClassCastException | CharacterCodingException e) {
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
            o = Interruptible.call(() -> perform(action, args, true));
        } catch (IllegalArgumentException e) {
            o = new Outcome(false, e.getMessage(), "");
        } catch (IOException e) {
            o = new Outcome(false, "failed: " + Failures.reason(e), "");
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
        switch (Action.of(action)) {
            case UPDATE -> {
                if (!Json.str(args, "file", "").matches("[0-9a-f]{64}\\.jar")) {
                    throw new IllegalArgumentException("update needs a staged jar");
                }
            }
            case TAILSCALE_UP -> {
                String key = Json.str(args, "authKey", "");
                if (!key.isEmpty() && !TS_KEY.matcher(key).matches()) {
                    throw new IllegalArgumentException("a Tailscale auth key starts with tskey-");
                }
                String host = Json.str(args, "hostname", "");
                if (!host.isEmpty() && !HOSTNAME.matcher(host).matches()) {
                    throw new IllegalArgumentException("the host name may hold letters, digits and dashes");
                }
            }
            case ZEROTIER_JOIN, ZEROTIER_LEAVE -> {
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
        Outcome o = perform(action, args, false);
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

    // Runs an action, holding one asked for by the server account to signed releases only.
    Outcome perform(String action, Map<String, Object> args, boolean fromServer) throws IOException, InterruptedException {
        validate(action, args);
        if (Action.of(action) != Action.VPN_STATUS && !Proc.isAdministrator()) {
            return new Outcome(false, action + " needs the control service to run with administrator rights", "");
        }
        return switch (Action.of(action)) {
            case RESTART -> restart();
            case REBOOT -> reboot();
            case UPDATE -> update(args, fromServer);
            case TAILSCALE_UP -> Vpn.tailscaleUp(this, Json.str(args, "authKey", ""), Json.str(args, "hostname", ""));
            case TAILSCALE_DOWN -> Vpn.tailscaleDown();
            case ZEROTIER_JOIN -> Vpn.zerotier(this, "join", Json.str(args, "network", "").toLowerCase(java.util.Locale.ROOT));
            case ZEROTIER_LEAVE -> Vpn.zerotier(this, "leave", Json.str(args, "network", "").toLowerCase(java.util.Locale.ROOT));
            case VPN_STATUS -> {
                heartbeat();
                yield new Outcome(true, "status refreshed", "");
            }
            case FIREWALL -> firewall();
        };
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

    // The folders to look for programs in, where an empty entry would mean the current folder and is left out.
    static List<String> searched(String path) {
        List<String> dirs = new ArrayList<>(List.of(java.util.Objects.requireNonNullElse(path, "").split(java.io.File.pathSeparator)));
        dirs.removeIf(String::isBlank);
        dirs.addAll(List.of("/usr/local/sbin", "/usr/local/bin", "/usr/sbin", "/usr/bin", "/sbin", "/bin",
                "/opt/homebrew/bin", "C:\\Program Files\\Tailscale", "C:\\ProgramData\\ZeroTier\\One"));
        return dirs;
    }

    static String which(String cmd) {
        for (String dir : searched(System.getenv("PATH"))) {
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
        if (manager() == Installer.Manager.WINDOWS) {
            exec(CHECK_TIMEOUT_SECONDS, Proc.windowsTool("schtasks"), "/End", "/TN", WINDOWS_SERVER_TASK);
            Interruptible.pauseUntil(Duration.ofMillis(swapWaitMillis), () -> !isServerRunning.getAsBoolean());
            Run started = startOnWindows();
            return new Outcome(started.ok(), started.ok() ? "restarted" : "restart failed", started.output());
        }
        String[] cmd = switch (manager()) {
            case SYSTEMD -> new String[] {"systemctl", "restart", "jtak"};
            case OPENRC -> new String[] {"rc-service", "jtak", "restart"};
            case RUNIT -> new String[] {"sv", "restart", "jtak"};
            case RCD -> new String[] {"service", "jtak", "restart"};
            case SYSVINIT -> new String[] {"/etc/init.d/jtak", "restart"};
            case OPENBSD_RC -> new String[] {"rcctl", "restart", "jtak"};
            case NETBSD_RC -> new String[] {"/etc/rc.d/jtak", "restart"};
            case LAUNCHD -> new String[] {"launchctl", "kickstart", "-k", "system/org.jtak.server"};
            case WINDOWS, NONE -> null;
        };
        if (cmd == null) {
            return new Outcome(false, "JTAK is not running as a service here, so it cannot be restarted for you", "");
        }
        if (manager() == Installer.Manager.LAUNCHD) {
            new ProcessBuilder(cmd).redirectErrorStream(true).start();
            return new Outcome(true, "restarting", "");
        }
        Run r = exec(CHANGE_TIMEOUT_SECONDS, cmd);
        return new Outcome(r.ok(), r.ok() ? "restarted" : "restart failed", r.output());
    }

    private String[] linuxReboot() {
        if (manager() == Installer.Manager.SYSTEMD) {
            return new String[] {"systemctl", "reboot"};
        }
        // Alpine and other small systems have no shutdown command.
        String shutdown = which("shutdown");
        return shutdown != null ? new String[] {shutdown, "-r", "+1"} : new String[] {"reboot"};
    }

    private Outcome reboot() throws IOException, InterruptedException {
        String[] cmd = switch (layout.os()) {
            case "windows" -> new String[] {Proc.windowsTool("shutdown"), "/r", "/t", "10", "/c", "JTAK Server administrator reboot"};
            case "macos", "freebsd", "openbsd", "netbsd", "dragonfly" -> new String[] {"shutdown", "-r", "+1"};
            default -> linuxReboot();
        };
        Run r = exec(CHECK_TIMEOUT_SECONDS, cmd);
        return new Outcome(r.ok(), r.ok() ? "the host is rebooting" : "reboot failed", r.output());
    }

    public static String sha256(Path p) throws IOException {
        try (InputStream in = Files.newInputStream(p)) {
            MessageDigest md = Digests.sha256();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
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

    private Outcome update(Map<String, Object> args, boolean fromServer) throws IOException, InterruptedException {
        files.removeUnfinished(UNFINISHED_AGE);
        Path staged = files.staged().resolve(Json.str(args, "file", ""));
        if (!Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) {
            return new Outcome(false, "the staged update is missing", "");
        }
        Path jar = installedProgram();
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
        String problem = problemWith(next, jar, args, fromServer);
        if (!problem.isEmpty()) {
            Files.deleteIfExists(next);
            return new Outcome(false, problem, "");
        }
        String version = jarVersion(next);
        keepPrevious(jar);
        if (windows) {
            return replaceOnWindows(next, jar, version);
        }
        swapProgram(next, jar, version);
        Outcome restarted = restart();
        return new Outcome(restarted.ok(), restarted.ok() ? "updated to " + version + " and restarting"
                : "updated to " + version + " but the restart failed; restart the service by hand", restarted.output());
    }

    /** Why a prepared program may not be installed, or empty when it may. */
    String problemWith(Path next, Path installed, Map<String, Object> args, boolean fromServer) throws IOException {
        String sha = sha256(next);
        String expected = Json.str(args, "sha256", "");
        if (!Json.str(args, "file", "").equals(sha + ".jar") || !expected.isEmpty() && !expected.equalsIgnoreCase(sha)) {
            return "the staged update does not match its checksum";
        }
        String signedVersion = Json.str(args, "version", "");
        if (fromServer && !ReleaseSignature.isSupported()) {
            return "the update was not installed: " + ReleaseSignature.UNSUPPORTED;
        }
        if (fromServer && !ReleaseSignature.valid(releaseKey, signedVersion, sha, Json.str(args, "signature", ""))) {
            return "the update is not signed with the JTAK release key; to install your own build, run jtak update FILE.jar as an administrator";
        }
        String version = jarVersion(next);
        if (version.isEmpty()) {
            return "the file is not a JTAK Server program";
        }
        if (fromServer && !version.equals(signedVersion)) {
            return "the update reports version " + version + ", not " + signedVersion;
        }
        String current = jarVersion(installed);
        if (fromServer && Updates.newer(current, version)) {
            return "version " + version + " is older than the installed " + current
                    + "; to go back, run jtak update FILE.jar as an administrator";
        }
        return "";
    }

    // Moves the staged program out of reach of the server account, to a copy beside the running one.
    Path prepareProgram(Path staged, Path jar) throws IOException {
        Path next = jar.resolveSibling("jtak-server.jar.new");
        copyDurably(staged, next);
        matchAccess(jar, next);
        Files.deleteIfExists(staged);
        return next;
    }

    static void keepPrevious(Path jar) throws IOException {
        Files.copy(jar, jar.resolveSibling("jtak-server.jar.prev"), StandardCopyOption.REPLACE_EXISTING);
    }

    // Gives the new program the running program's owner, group and permissions, so the service user can read it.
    static void matchAccess(Path from, Path to) throws IOException {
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
    private static boolean runsFrom(Path jar) throws IOException {
        return Files.isSameFile(Proc.programFile(), jar);
    }

    // Stops the Windows server task, which holds its program open, swaps the program in, and starts the task again.
    private Outcome replaceOnWindows(Path next, Path jar, String version) throws IOException, InterruptedException {
        exec(CHECK_TIMEOUT_SECONDS, Proc.windowsTool("schtasks"), "/End", "/TN", WINDOWS_SERVER_TASK);
        boolean moved = false;
        long deadline = System.currentTimeMillis() + swapWaitMillis;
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
        Run started = startOnWindows();
        if (!moved) {
            return new Outcome(false, "the server kept its program open, so the update was not installed", started.output());
        }
        return new Outcome(started.ok(), started.ok() ? "updated to " + version + " and restarting"
                : "updated to " + version + " but the server task did not start", started.output());
    }

    // Repeats the start until the server runs, because Windows passes over a start while the last run of a task has not quite ended.
    private Run startOnWindows() throws IOException, InterruptedException {
        for (int attempt = 1; attempt <= START_ATTEMPTS; attempt++) {
            Run started = exec(CHECK_TIMEOUT_SECONDS, Proc.windowsTool("schtasks"), "/Run", "/TN", WINDOWS_SERVER_TASK);
            Interruptible.pauseUntil(Duration.ofMillis(swapWaitMillis / START_ATTEMPTS), isServerRunning);
            if (!started.ok() || isServerRunning.getAsBoolean()) {
                return started;
            }
        }
        return new Run(1, "the server did not start; its log file says why");
    }

    /** Tailscale and ZeroTier addresses and names found in an agent status report. */
    public static List<String> vpnNames(Map<String, Object> agentStatus) {
        return Vpn.names(Json.obj(agentStatus, "vpn"));
    }

    Map<String, Object> vpnStatus() {
        return Json.map("tailscale", Vpn.tailscaleStatus(), "zerotier", Vpn.zerotierStatus());
    }
}
