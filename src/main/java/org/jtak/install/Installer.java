package org.jtak.install;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jtak.Config;
import org.jtak.core.Calls;
import org.jtak.core.LetsEncrypt;
import org.jtak.core.LiveVideo;
import org.jtak.core.Voice;
import org.jtak.fed.FedConfig;
import org.jtak.net.Ports;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.jtak.util.PrivateFiles;
import org.jtak.util.Proc;

/** Installs JTAK as a system service with firewall rules on Linux, macOS, FreeBSD and Windows. */
public final class Installer {
    static final String NAME = "jtak";
    private static final String WINDOWS_CONTROL_TASK = "JTAK Server Control";
    /** The account the installer makes for the server. */
    public static final String ACCOUNT = "jtak";
    private static final PrintStream OUT = System.out;
    // Install steps such as package installs may take minutes, while status queries should answer quickly.
    private static final int QUERY_TIMEOUT_SECONDS = 30;

    /** Where things go on this machine. */
    public record Layout(Path home, Path launcher, Path data, Path log, String os) {
    }

    private final Layout layout;
    final boolean dryRun;
    // Long enough for a package manager on a slow connection, which tests shorten.
    long commandTimeoutSeconds = 600;
    private final List<String> actions = new ArrayList<>();
    final Computer computer;

    public Installer(Layout layout, boolean dryRun) {
        this(layout, dryRun, new Computer());
    }

    Installer(Layout layout, boolean dryRun, Computer computer) {
        this.layout = layout;
        this.dryRun = dryRun;
        this.computer = computer;
    }

    public List<String> actions() {
        return actions;
    }

    public static String os() {
        return osNamed(System.getProperty("os.name", ""));
    }

    /** The system that Java calls by this name. */
    static String osNamed(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.startsWith("win")) {
            return "windows";
        }
        if (n.contains("mac") || n.contains("darwin")) {
            return "macos";
        }
        for (String bsd : List.of("freebsd", "openbsd", "netbsd", "dragonfly")) {
            if (n.contains(bsd)) {
                return bsd;
            }
        }
        return "linux";
    }

    /** The default layout for this operating system, with the program in home. */
    public static Layout defaults(Path home) {
        String os = os();
        boolean win = os.equals("windows");
        Path launcher = home.resolve("bin").resolve(win ? "jtak.cmd" : "jtak");
        Path data = switch (os) {
            case "windows" -> Path.of(orElse(System.getenv("ProgramData"), "C:\\ProgramData"), "JTAK");
            case "macos" -> Path.of("/Library/Application Support/JTAK");
            case "freebsd", "openbsd", "netbsd", "dragonfly" -> Path.of("/var/db/jtak");
            default -> Path.of("/var/lib/jtak");
        };
        Path log = win ? data.resolve("jtak.log") : Path.of("/var/log/jtak.log");
        return new Layout(home, launcher, data, log, os);
    }

    static String orElse(String text, String fallback) {
        return text == null || text.isBlank() ? fallback : text;
    }

    /** Runs a command and returns its exit code, recording it in dry runs instead. */
    int run(String... cmd) throws IOException, InterruptedException {
        actions.add(String.join(" ", cmd));
        if (dryRun) {
            return 0;
        }
        Proc.Result r = finished(cmd);
        if (!r.ok() && !r.output().isBlank()) {
            OUT.println("  " + r.output().strip().replace("\n", "\n  "));
        }
        return r.code();
    }

    /** Runs a best-effort cleanup command whose failure is expected when there is nothing to clean up. */
    int quiet(String... cmd) throws IOException, InterruptedException {
        actions.add(String.join(" ", cmd));
        if (dryRun) {
            return 0;
        }
        return finished(cmd).code();
    }

    private Proc.Result finished(String... cmd) throws IOException, InterruptedException {
        Proc.Result r = computer.run(commandTimeoutSeconds, cmd);
        if (r.code() == -1) {
            throw new IOException("timed out: " + String.join(" ", cmd));
        }
        return r;
    }

    String output(String... cmd) {
        try {
            Proc.Result r = Interruptible.call(() -> computer.run(QUERY_TIMEOUT_SECONDS, cmd));
            return r.ok() ? r.output() : "";
        } catch (IOException e) {
            // A query that cannot run is treated as finding nothing.
            return "";
        }
    }

    /** Writes a service file of a system that has POSIX permissions, which is every one except Windows. */
    void write(Path p, String content, String perms) throws IOException {
        actions.add("write " + p);
        if (dryRun) {
            return;
        }
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(perms));
    }

    /** The service managers this installer knows. */
    public enum Manager { SYSTEMD, OPENRC, RUNIT, SYSVINIT, LAUNCHD, RCD, OPENBSD_RC, NETBSD_RC, WINDOWS, NONE }

    // Adds a port to those the firewall opens, unless it is turned off or no port at all.
    private static void add(List<Integer> ports, long port) {
        if (port > 0 && port <= Ports.MAX_PORT) {
            ports.add((int) port);
        }
    }

    private static int[] once(List<Integer> ports) {
        return ports.stream().distinct().mapToInt(Integer::intValue).toArray();
    }

    /** The TCP and UDP ports the saved configuration and federation settings listen on, for the firewall. */
    public static int[][] ports(Config c, Path data) {
        List<Integer> tcp = new ArrayList<>();
        for (int p : new int[] {c.tcpPort, c.tlsPort, c.httpPort, c.httpsPort, c.enrollPort}) {
            add(tcp, p);
        }
        tcp.addAll(federationPorts(data));
        List<Integer> udp = new ArrayList<>();
        add(udp, c.udpPort);
        if (Json.bool(c.video, "enabled", true)) {
            add(tcp, Json.num(c.video, "rtspPort", LiveVideo.DEFAULT_RTSP_PORT));
            add(tcp, Json.num(c.video, "rtmpPort", LiveVideo.DEFAULT_RTMP_PORT));
            long rtp = Json.num(c.video, "rtpPort", LiveVideo.DEFAULT_RTP_PORT);
            if (rtp > 0 && rtp < Ports.MAX_PORT) {
                add(udp, rtp);
                add(udp, rtp + 1);
            }
        }
        addVoiceAndCallPorts(c, tcp, udp);
        if (Json.bool(c.acme, "enabled", false)) {
            add(tcp, Json.num(c.acme, "challengePort", LetsEncrypt.DEFAULT_CHALLENGE_PORT));
        }
        return new int[][] {once(tcp), once(udp)};
    }

    private static void addVoiceAndCallPorts(Config c, List<Integer> tcp, List<Integer> udp) {
        if (Json.bool(c.voice, "enabled", true)) {
            long voice = Json.num(c.voice, "port", Voice.DEFAULT_PORT);
            add(tcp, voice);
            add(udp, voice);
        }
        int turn = Calls.turnPort(c.calls);
        if (!Json.bool(c.calls, "disabled", false) && turn > 0) {
            add(udp, turn);
            int[] range = Calls.relayRange(Json.str(c.calls, "relayPorts", ""));
            for (int p = range[0]; p <= range[1]; p++) {
                add(udp, p);
            }
        }
        if (Json.bool(c.meshtastic, "enabled", false)) {
            add(tcp, Json.num(c.meshtastic, "brokerPort", Config.DEFAULT_MQTT_PORT));
        }
    }

    /** The federation ports that are turned on in federation.json, read without writing anything. */
    public static List<Integer> federationPorts(Path data) {
        List<Integer> out = new ArrayList<>();
        Path f = data.resolve("federation.json");
        if (!Files.isRegularFile(f)) {
            return out;
        }
        Map<String, Object> m;
        try {
            m = Json.parseObject(Files.readString(f));
        } catch (IOException | RuntimeException e) {
            // A settings file that cannot be read has no federation ports to open.
            return out;
        }
        if (!Json.bool(m, "enabled", false)) {
            return out;
        }
        Map<String, Object> tok = Json.obj(m, "tokenAuth");
        long[] ports = {
            Json.num(m, "v1Port", FedConfig.DEFAULT_V1_PORT),
            Json.num(m, "v2Port", FedConfig.DEFAULT_V2_PORT),
            Json.bool(tok, "enabled", false)
                    ? Json.num(tok, "port", FedConfig.DEFAULT_TOKEN_PORT)
                    : 0
        };
        for (long p : ports) {
            add(out, p);
        }
        return out;
    }

    /** The ports of the configuration in this layout's data folder, read without writing anything. */
    int[][] ports() throws IOException {
        return ports(Config.load(layout.data.resolve("config.json")), layout.data);
    }

    public Manager detect() {
        switch (layout.os) {
            case "windows":
                return Manager.WINDOWS;
            case "macos":
                return Manager.LAUNCHD;
            case "freebsd", "dragonfly":
                return Manager.RCD;
            case "openbsd":
                return Manager.OPENBSD_RC;
            case "netbsd":
                return Manager.NETBSD_RC;
            default:
                break;
        }
        String pid1 = output("cat", "/proc/1/comm").strip();
        if (computer.exists("/run/systemd/system") || pid1.equals("systemd")) {
            return Manager.SYSTEMD;
        }
        if (computer.have("openrc-run") && (computer.exists("/run/openrc") || pid1.equals("init") && computer.exists("/sbin/openrc"))) {
            return Manager.OPENRC;
        }
        if (pid1.equals("runit") || pid1.equals("runsvdir") || computer.exists("/run/runit")) {
            return Manager.RUNIT;
        }
        if (pid1.equals("init") && computer.exists("/etc/init.d") && (computer.have("update-rc.d") || computer.have("chkconfig")
                || computer.exists("/etc/rc.d/rc3.d") || computer.exists("/etc/rc3.d"))) {
            return Manager.SYSVINIT;
        }
        return Manager.NONE;
    }

    String command() {
        return quote(layout.launcher.toString()) + " run --data " + quote(layout.data.toString());
    }

    /** A word as a shell reads it back unchanged. */
    public static String quote(String s) {
        if (s.matches("[A-Za-z0-9_./:=@-]+")) {
            return s;
        }
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** A path written with forward slashes, as Unix service files need even when generated on Windows. */
    private static String u(Path p) {
        return p.toString().replace('\\', '/');
    }

    public static String systemdUnit(Layout l) {
        return """
                [Unit]
                Description=JTAK Server
                After=network-online.target
                Wants=network-online.target
                StartLimitIntervalSec=0

                [Service]
                Type=simple
                User=jtak
                Group=jtak
                ExecStartPre=-+%s firewall --data %s
                ExecStart=%s run --data %s
                Restart=always
                SuccessExitStatus=143
                RestartSec=5
                LimitNOFILE=65536
                NoNewPrivileges=true
                ProtectSystem=full
                ProtectHome=true
                PrivateTmp=true
                ReadWritePaths=%s

                [Install]
                WantedBy=multi-user.target
                """.formatted(u(l.launcher), u(l.data), u(l.launcher), u(l.data), u(l.data));
    }

    /** The systemd unit for the root agent that restarts, updates and joins VPNs for the server. */
    public static String agentSystemdUnit(Layout l) {
        return """
                [Unit]
                Description=JTAK Server control
                After=network-online.target
                StartLimitIntervalSec=0

                [Service]
                Type=simple
                ExecStart=%s agent --data %s
                Restart=always
                RestartSec=5

                [Install]
                WantedBy=multi-user.target
                """.formatted(u(l.launcher), u(l.data));
    }

    public static String agentOpenrcScript(Layout l) {
        return """
                #!/sbin/openrc-run
                name="JTAK Server control"
                supervisor=supervise-daemon
                respawn_delay=5
                respawn_max=0
                command="%s"
                command_args="agent --data %s"
                pidfile="/run/jtak-agent.pid"
                output_log="%s"
                error_log="%s"

                depend() {
                	need net
                }
                """.formatted(u(l.launcher), u(l.data), u(l.log), u(l.log));
    }

    public static String agentRunitScript(Layout l) {
        return """
                #!/bin/sh
                exec 2>&1
                exec %s agent --data %s
                """.formatted(u(l.launcher), u(l.data));
    }

    public static String agentRcdScript(Layout l) {
        return """
                #!/bin/sh
                # PROVIDE: jtak_agent
                # REQUIRE: NETWORKING
                # KEYWORD: shutdown
                . /etc/rc.subr
                name=jtak_agent
                rcvar=jtak_agent_enable
                pidfile=/var/run/jtak_agent.pid
                command=/usr/sbin/daemon
                command_args="-r -R 5 -P ${pidfile} -o %s %s agent --data %s"
                load_rc_config $name
                : ${jtak_agent_enable:=NO}
                run_rc_command "$1"
                """.formatted(u(l.log), u(l.launcher), u(l.data));
    }

    /** Whether Windows runs server control as a task of its own, which goes on while the server is stopped. */
    public static boolean hasWindowsControl() throws IOException, InterruptedException {
        return os().equals("windows") && Proc.run(QUERY_TIMEOUT_SECONDS, Proc.windowsTool("schtasks"), "/Query", "/TN", WINDOWS_CONTROL_TASK).ok();
    }

    /** A Windows scheduled task that starts at boot as SYSTEM and restarts the server after a crash. */
    public static String windowsTaskXml(Layout l) {
        return windowsTaskXml(l, "run");
    }

    /** A Windows startup task for one JTAK command, run as SYSTEM. */
    public static String windowsTaskXml(Layout l, String command) {
        Path log = command.equals("run") ? l.log : l.data.resolve("jtak-agent.log");
        String args = (command + " --data \"" + l.data + "\" --log \"" + log + "\"").replace("&", "&amp;")
                .replace("<", "&lt;").replace("\"", "&quot;");
        String cmd = ("\"" + l.launcher.normalize() + "\"").replace("&", "&amp;").replace("<", "&lt;");
        return """
        <?xml version="1.0" encoding="UTF-16"?>
        <Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
          <RegistrationInfo><Description>JTAK Server</Description></RegistrationInfo>
          <Triggers><BootTrigger><Enabled>true</Enabled></BootTrigger></Triggers>
          <Principals>
            <Principal id="Author"><UserId>S-1-5-18</UserId><RunLevel>HighestAvailable</RunLevel></Principal>
          </Principals>
          <Settings>
            <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
            <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
            <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
            <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
            <RestartOnFailure><Interval>PT1M</Interval><Count>999</Count></RestartOnFailure>
            <StartWhenAvailable>true</StartWhenAvailable>
            <Enabled>true</Enabled>
          </Settings>
          <Actions Context="Author"><Exec><Command>%s</Command><Arguments>%s</Arguments></Exec></Actions>
        </Task>
        """
                .formatted(cmd, args);
    }

    /** Encodes task XML as UTF-16 little endian with a byte order mark, the form schtasks reads. */
    public static byte[] taskXmlBytes(String xml) {
        byte[] body = xml.getBytes(StandardCharsets.UTF_16LE);
        byte[] out = new byte[body.length + 2];
        out[0] = (byte) 0xFF;
        out[1] = (byte) 0xFE;
        System.arraycopy(body, 0, out, 2, body.length);
        return out;
    }

    public static String openrcScript(Layout l) {
        return """
                #!/sbin/openrc-run
                name="JTAK Server"
                supervisor=supervise-daemon
                respawn_delay=5
                respawn_max=0
                command="%s"
                command_args="run --data %s"
                command_user="jtak:jtak"
                pidfile="/run/jtak.pid"
                output_log="%s"
                error_log="%s"

                depend() {
                \tneed net
                \tafter firewall
                }

                start_pre() {
                \t"%s" firewall --data "%s" >/dev/null 2>&1 || true
                }
                """.formatted(u(l.launcher), u(l.data), u(l.log), u(l.log), u(l.launcher), u(l.data));
    }

    public static String runitScript(Layout l) {
        return """
                #!/bin/sh
                exec 2>&1
                %s firewall --data %s >/dev/null 2>&1 || true
                exec chpst -u jtak:jtak %s run --data %s
                """.formatted(u(l.launcher), u(l.data), u(l.launcher), u(l.data));
    }

    /** The runit log service that keeps a service's output in /var/log with rotation. */
    public static String runitLogScript(String svc) {
        return """
                #!/bin/sh
                mkdir -p /var/log/%s
                exec svlogd -tt /var/log/%s
                """.formatted(svc, svc);
    }

    public static String rcdScript(Layout l) {
        return """
                #!/bin/sh
                # PROVIDE: jtak
                # REQUIRE: NETWORKING
                # KEYWORD: shutdown
                . /etc/rc.subr
                name=jtak
                rcvar=jtak_enable
                pidfile=/var/run/jtak.pid
                command=/usr/sbin/daemon
                command_args="-r -R 5 -u jtak -P ${pidfile} -o %s %s run --data %s"
                start_precmd=jtak_precmd
                jtak_precmd() {
                	%s firewall --data %s >/dev/null 2>&1 || true
                }
                load_rc_config $name
                : ${jtak_enable:=NO}
                run_rc_command "$1"
                """.formatted(u(l.log), u(l.launcher), u(l.data), u(l.launcher), u(l.data));
    }

    /** A shell loop that runs one JTAK command and starts it again five seconds after it stops. */
    public static String superviseScript(Layout l, String command) {
        return """
                #!/bin/sh
                # Keeps a JTAK service running for init systems that do not restart services themselves.
                child=""
                stopping=0
                trap 'stopping=1; [ -n "$child" ] && kill "$child" 2>/dev/null; wait "$child" 2>/dev/null; exit 0' TERM INT HUP
                while [ "$stopping" = 0 ]; do
                	%s %s --data %s >>%s 2>&1 &
                	child=$!
                	wait "$child"
                	[ "$stopping" = 0 ] && sleep 5
                done
                """.formatted(quote(u(l.launcher)), command, quote(u(l.data)), quote(u(l.log)));
    }

    /** Where the supervise loop for a command is installed. */
    static Path supervisePath(Layout l, String command) {
        return l.home.resolve("bin").resolve(command.equals("run") ? "jtak-supervise" : "jtak-agent-supervise");
    }

    /** Start, stop and status functions for plain init scripts, which run as root. */
    static String plainInitFunctions(Layout l, String command, String su) {
        String sup = quote(u(supervisePath(l, command)));
        String pid = command.equals("run") ? "jtak.pid" : "jtak-agent.pid";
        String launch = command.equals("run")
                ? "\t%s firewall --data %s >/dev/null 2>&1 || true\n\t%s \"nohup /bin/sh %s >/dev/null 2>&1 & echo \\$!\" >\"$PIDFILE\""
                        .formatted(quote(u(l.launcher)), quote(u(l.data)), su, sup)
                : "\tnohup /bin/sh %s >/dev/null 2>&1 &\n\techo $! >\"$PIDFILE\"".formatted(sup);
        return """
                # Only root can write to this folder, so the server cannot choose what the script stops.
                if [ -d /run ]; then RUN_DIR=/run; else RUN_DIR=/var/run; fi
                PIDFILE=$RUN_DIR/%s
                do_start() {
                	if [ -f "$PIDFILE" ] && kill -0 "$(cat "$PIDFILE")" 2>/dev/null; then
                		return 0
                	fi
                %s
                }
                do_stop() {
                	if [ -f "$PIDFILE" ]; then
                		kill "$(cat "$PIDFILE")" 2>/dev/null || true
                		rm -f "$PIDFILE"
                	fi
                }
                do_status() {
                	if [ -f "$PIDFILE" ] && kill -0 "$(cat "$PIDFILE")" 2>/dev/null; then
                		echo "running"
                		return 0
                	fi
                	echo "not running"
                	return 3
                }
                """.formatted(pid, launch);
    }

    public static String sysvinitScript(Layout l, String command) {
        String name = command.equals("run") ? "jtak" : "jtak-agent";
        return """
                #!/bin/sh
                ### BEGIN INIT INFO
                # Provides:          %s
                # Required-Start:    $network $remote_fs
                # Required-Stop:     $network $remote_fs
                # Default-Start:     2 3 4 5
                # Default-Stop:      0 1 6
                # Short-Description: JTAK Server%s
                ### END INIT INFO
                # chkconfig: 2345 90 10
                # description: JTAK Server%s
                %s
                case "$1" in
                	start) do_start ;;
                	stop) do_stop ;;
                	restart|force-reload) do_stop; sleep 2; do_start ;;
                	status) do_status ;;
                	*) echo "usage: $0 {start|stop|restart|status}"; exit 2 ;;
                esac
                """.formatted(name, command.equals("run") ? "" : " control", command.equals("run") ? "" : " control",
                plainInitFunctions(l, command, "su -s /bin/sh jtak -c"));
    }

    public static String netbsdRcScript(Layout l, String command) {
        String name = command.equals("run") ? "jtak" : "jtak_agent";
        return """
                #!/bin/sh
                # PROVIDE: %s
                # REQUIRE: NETWORKING DAEMON
                # KEYWORD: shutdown
                $_rc_subr_loaded . /etc/rc.subr
                name="%s"
                rcvar=$name
                %s
                start_cmd="do_start"
                stop_cmd="do_stop"
                status_cmd="do_status"
                extra_commands="status"
                load_rc_config $name
                run_rc_command "$1"
                """.formatted(name, name, plainInitFunctions(l, command, "su -m jtak -c"));
    }

    public static String openbsdRcScript(Layout l, String command) {
        String sup = u(supervisePath(l, command));
        return """
                #!/bin/ksh
                daemon="/bin/sh %s"
                %s
                . /etc/rc.d/rc.subr
                pexp="/bin/sh %s"
                rc_bg=YES
                rc_reload=NO
                rc_cmd $1
                """.formatted(sup, command.equals("run") ? "daemon_user=\"jtak\"" : "", sup);
    }

    public static String launchdPlist(Layout l) {
        return launchdPlist(l, "run");
    }

    /** A launchd job for one JTAK command, run as root at boot and kept alive. */
    public static String launchdPlist(Layout l, String command) {
        String label = command.equals("run") ? "org.jtak.server" : "org.jtak.agent";
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0">
                <dict>
                  <key>Label</key><string>%s</string>
                  <key>ProgramArguments</key>
                  <array><string>%s</string><string>%s</string><string>--data</string><string>%s</string></array>
                  <key>RunAtLoad</key><true/>
                  <key>KeepAlive</key><true/>
                  <key>StandardOutPath</key><string>%s</string>
                  <key>StandardErrorPath</key><string>%s</string>
                </dict>
                </plist>
                """.formatted(label, u(l.launcher), command, u(l.data), u(l.log), u(l.log));
    }

    private void ensureUser() throws IOException, InterruptedException {
        if (output("id", "jtak").contains("uid=")) {
            return;
        }
        if (layout.os.equals("freebsd") || layout.os.equals("dragonfly")) {
            run("pw", "useradd", "jtak", "-d", layout.data.toString(), "-s", "/usr/sbin/nologin", "-c", "JTAK Server");
            return;
        }
        if (layout.os.equals("openbsd") || layout.os.equals("netbsd")) {
            run("useradd", "-g", "=uid", "-d", layout.data.toString(), "-s", "/sbin/nologin", "-c", "JTAK Server", "jtak");
            return;
        }
        String nologin = computer.exists("/usr/sbin/nologin") ? "/usr/sbin/nologin" : "/sbin/nologin";
        if (computer.have("useradd")) {
            run("useradd", "--system", "--home-dir", layout.data.toString(), "--no-create-home", "--shell", nologin,
                    "--user-group", "jtak");
        } else if (computer.have("adduser")) {
            run("addgroup", "-S", "jtak");
            run("adduser", "-S", "-D", "-H", "-h", layout.data.toString(), "-s", nologin, "-G", "jtak", "jtak");
        } else {
            addUserByHand(nologin);
        }
    }

    /** Creates the jtak system user and group in the account files when no account tool is installed. */
    private void addUserByHand(String nologin) throws IOException {
        Path passwd = computer.at("/etc/passwd");
        Path group = computer.at("/etc/group");
        actions.add("add the jtak user to /etc/passwd and /etc/group");
        if (dryRun) {
            return;
        }
        java.util.Set<String> used = new java.util.HashSet<>();
        for (Path f : List.of(passwd, group)) {
            for (String line : SystemFile.lines(f)) {
                String[] p = line.split(":");
                if (p.length > 2) {
                    used.add(p[2]);
                }
            }
        }
        int id = 999;
        while (id >= 100 && used.contains(String.valueOf(id))) {
            id--;
        }
        if (id < 100) {
            throw new IOException("no free system user id for the jtak user");
        }
        SystemFile.append(group, "jtak:x:" + id + ":");
        SystemFile.append(passwd, "jtak:x:" + id + ":" + id + ":JTAK Server:" + layout.data + ":" + nologin);
        Path shadow = computer.at("/etc/shadow");
        if (Files.exists(shadow)) {
            SystemFile.append(shadow, "jtak:!:" + java.time.LocalDate.now(java.time.ZoneOffset.UTC).toEpochDay() + "::::::");
        }
    }

    private void prepareData(boolean ownedByService) throws IOException, InterruptedException {
        actions.add("mkdir " + layout.data);
        if (!dryRun) {
            Files.createDirectories(layout.data);
        }
        if (ownedByService) {
            run("chown", "-R", "jtak:jtak", layout.data.toString());
            run("chmod", "750", layout.data.toString());
            actions.add("touch " + layout.log);
            if (!dryRun && !Files.exists(layout.log)) {
                Files.createFile(layout.log);
            }
            run("chown", "jtak:jtak", layout.log.toString());
        }
    }

    /** A step the administrator still has to take by hand after installing, or null. */
    public String followUp;

    /** Installs and starts the service and returns the manager used. */
    public Manager install(int[] tcpPorts, int[] udpPorts) throws IOException, InterruptedException {
        Manager m = detect();
        boolean ownUser = m != Manager.WINDOWS && m != Manager.LAUNCHD && m != Manager.NONE;
        if (ownUser) {
            ensureUser();
        }
        prepareData(ownUser);
        switch (m) {
            case SYSTEMD -> {
                write(computer.at("/etc/systemd/system/jtak.service"), systemdUnit(layout), "rw-r--r--");
                write(computer.at("/etc/systemd/system/jtak-agent.service"), agentSystemdUnit(layout), "rw-r--r--");
                run("systemctl", "daemon-reload");
                run("systemctl", "enable", "jtak", "jtak-agent");
                run("systemctl", "restart", "jtak-agent");
                run("systemctl", "restart", "jtak");
            }
            case OPENRC -> {
                write(computer.at("/etc/init.d/jtak"), openrcScript(layout), "rwxr-xr-x");
                write(computer.at("/etc/init.d/jtak-agent"), agentOpenrcScript(layout), "rwxr-xr-x");
                run("rc-update", "add", "jtak", "default");
                run("rc-update", "add", "jtak-agent", "default");
                run("rc-service", "jtak-agent", "restart");
                run("rc-service", "jtak", "restart");
            }
            case RUNIT -> installRunit();
            case RCD -> {
                write(computer.at("/usr/local/etc/rc.d/jtak"), rcdScript(layout), "rwxr-xr-x");
                write(computer.at("/usr/local/etc/rc.d/jtak_agent"), agentRcdScript(layout), "rwxr-xr-x");
                rcConf(true, "jtak_enable");
                rcConf(true, "jtak_agent_enable");
                run("service", "jtak_agent", "restart");
                run("service", "jtak", "restart");
            }
            case SYSVINIT -> installSysvinit();
            case OPENBSD_RC -> {
                for (String cmd : List.of("agent", "run")) {
                    String svc = cmd.equals("run") ? "jtak" : "jtak_agent";
                    write(supervisePath(layout, cmd), superviseScript(layout, cmd), "rwxr-xr-x");
                    stopWithOldScript(computer.at("/etc/rc.d/" + svc), cmd);
                    write(computer.at("/etc/rc.d/" + svc), openbsdRcScript(layout, cmd), "rwxr-xr-x");
                    run("rcctl", "enable", svc);
                    run("rcctl", "restart", svc);
                }
            }
            case NETBSD_RC -> {
                for (String cmd : List.of("agent", "run")) {
                    String svc = cmd.equals("run") ? "jtak" : "jtak_agent";
                    write(supervisePath(layout, cmd), superviseScript(layout, cmd), "rwxr-xr-x");
                    stopWithOldScript(computer.at("/etc/rc.d/" + svc), cmd);
                    write(computer.at("/etc/rc.d/" + svc), netbsdRcScript(layout, cmd), "rwxr-xr-x");
                    enableInRcConf(computer.at("/etc/rc.conf"), svc + "=YES");
                    run("/etc/rc.d/" + svc, "restart");
                }
            }
            case LAUNCHD -> {
                for (String cmd : List.of("agent", "run")) {
                    String label = cmd.equals("run") ? "org.jtak.server" : "org.jtak.agent";
                    Path plist = computer.at("/Library/LaunchDaemons/" + label + ".plist");
                    write(plist, launchdPlist(layout, cmd), "rw-r--r--");
                    run("launchctl", "bootout", "system/" + label);
                    run("launchctl", "bootstrap", "system", plist.toString());
                }
            }
            case WINDOWS -> installWindows();
            default -> {
                actions.add("start in background: " + command());
                if (!dryRun) {
                    new ProcessBuilder(layout.launcher.toString(), "run", "--data", layout.data.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(ProcessBuilder.Redirect.appendTo(layout.log.toFile()))
                            .start();
                }
            }
        }
        followUp = Firewall.open(this, layout.os, tcpPorts, udpPorts);
        return m;
    }

    private void installRunit() throws IOException, InterruptedException {
        Path svRoot = computer.exists("/etc/runit/sv") ? computer.at("/etc/runit/sv") : computer.at("/etc/sv");
        Path enabledRoot = computer.exists("/var/service") ? computer.at("/var/service")
                : computer.at("/etc/runit/runsvdir/default");
        write(svRoot.resolve("jtak-agent").resolve("run"), agentRunitScript(layout), "rwxr-xr-x");
        write(svRoot.resolve("jtak").resolve("run"), runitScript(layout), "rwxr-xr-x");
        for (String svc : List.of("jtak-agent", "jtak")) {
            write(svRoot.resolve(svc).resolve("log").resolve("run"), runitLogScript(svc), "rwxr-xr-x");
        }
        for (String svc : List.of("jtak-agent", "jtak")) {
            Path enabled = enabledRoot.resolve(svc);
            if (!Files.exists(enabled)) {
                run("ln", "-s", svRoot.resolve(svc).toString(), enabled.toString());
            } else {
                run("sv", "restart", svc);
            }
        }
    }

    // Older scripts kept the process id in the data folder, where the new script does not look for it.
    private void stopWithOldScript(Path script, String command) throws IOException, InterruptedException {
        Path oldPid = layout.data.resolve(command.equals("run") ? "jtak.pid" : "jtak-agent.pid");
        if (Files.isRegularFile(script) && Files.readString(script).contains("PIDFILE=" + quote(u(oldPid)))) {
            run(script.toString(), "stop");
        }
    }

    private void installSysvinit() throws IOException, InterruptedException {
        for (String cmd : List.of("agent", "run")) {
            String svc = cmd.equals("run") ? "jtak" : "jtak-agent";
            write(supervisePath(layout, cmd), superviseScript(layout, cmd), "rwxr-xr-x");
            stopWithOldScript(computer.at("/etc/init.d/" + svc), cmd);
            write(computer.at("/etc/init.d/" + svc), sysvinitScript(layout, cmd), "rwxr-xr-x");
            if (computer.have("update-rc.d")) {
                run("update-rc.d", svc, "defaults");
            } else if (computer.have("chkconfig")) {
                run("chkconfig", "--add", svc);
                run("chkconfig", svc, "on");
            } else {
                for (String lvl : List.of("2", "3", "4", "5")) {
                    Path dir = computer.exists("/etc/rc.d/rc" + lvl + ".d") ? computer.at("/etc/rc.d/rc" + lvl + ".d")
                            : computer.at("/etc/rc" + lvl + ".d");
                    run("ln", "-sf", "/etc/init.d/" + svc, dir.resolve("S90" + svc).toString());
                }
            }
            run("/etc/init.d/" + svc, "restart");
        }
    }

    private void installWindows() throws IOException, InterruptedException {
        for (String cmd : List.of("agent", "run")) {
            String task = cmd.equals("run") ? "JTAK Server" : WINDOWS_CONTROL_TASK;
            quiet(Proc.windowsTool("schtasks"), "/End", "/TN", task);
            Path xml = layout.data.resolve(cmd.equals("run") ? "jtak-task.xml" : "jtak-agent-task.xml");
            actions.add("write " + xml);
            if (!dryRun) {
                Files.createDirectories(layout.data);
                Files.write(xml, taskXmlBytes(windowsTaskXml(layout, cmd)));
            }
            if (run(Proc.windowsTool("schtasks"), "/Create", "/F", "/TN", task, "/XML", xml.toString()) != 0) {
                throw new IOException("could not create the startup task " + task);
            }
            run(Proc.windowsTool("schtasks"), "/Run", "/TN", task);
        }
    }

    /** Sets or clears an rc.conf switch with sysrc, or by editing rc.conf where sysrc is missing. */
    private void rcConf(boolean on, String key) throws IOException, InterruptedException {
        if (computer.have("sysrc")) {
            if (on) {
                run("sysrc", key + "=YES");
            } else {
                run("sysrc", "-x", key);
            }
        } else if (on) {
            enableInRcConf(computer.at("/etc/rc.conf"), key + "=\"YES\"");
        } else {
            disableInRcConf(computer.at("/etc/rc.conf"), key + "=\"YES\"");
            disableInRcConf(computer.at("/etc/rc.conf"), key + "=YES");
        }
    }

    /** Adds a line to an rc.conf style file once. */
    private void enableInRcConf(Path conf, String line) throws IOException {
        actions.add("add " + line + " to " + conf);
        if (dryRun) {
            return;
        }
        if (!Files.exists(conf)) {
            Files.writeString(conf, line + "\n");
            return;
        }
        if (SystemFile.lines(conf).stream().noneMatch(x -> x.strip().equals(line))) {
            SystemFile.append(conf, line);
        }
    }

    /** Removes a line from an rc.conf style file. */
    private void disableInRcConf(Path conf, String line) throws IOException {
        actions.add("remove " + line + " from " + conf);
        if (dryRun || !Files.exists(conf)) {
            return;
        }
        SystemFile.removeLines(conf, x -> x.strip().equals(line));
    }

    /** Stops and removes the service, keeping the data folder. */
    public void uninstall() throws IOException, InterruptedException {
        switch (detect()) {
            case SYSTEMD -> {
                run("systemctl", "disable", "--now", "jtak", "jtak-agent");
                actions.add("delete /etc/systemd/system/jtak.service and jtak-agent.service");
                if (!dryRun) {
                    Files.deleteIfExists(computer.at("/etc/systemd/system/jtak.service"));
                    Files.deleteIfExists(computer.at("/etc/systemd/system/jtak-agent.service"));
                }
                run("systemctl", "daemon-reload");
            }
            case OPENRC -> {
                for (String svc : List.of("jtak", "jtak-agent")) {
                    run("rc-service", svc, "stop");
                    run("rc-update", "del", svc, "default");
                    if (!dryRun) {
                        Files.deleteIfExists(computer.at("/etc/init.d/" + svc));
                    }
                }
            }
            case RUNIT -> uninstallRunit();
            case RCD -> {
                run("service", "jtak", "stop");
                run("service", "jtak_agent", "stop");
                rcConf(false, "jtak_enable");
                rcConf(false, "jtak_agent_enable");
                if (!dryRun) {
                    Files.deleteIfExists(computer.at("/usr/local/etc/rc.d/jtak"));
                    Files.deleteIfExists(computer.at("/usr/local/etc/rc.d/jtak_agent"));
                }
            }
            case SYSVINIT -> uninstallSysvinit();
            case OPENBSD_RC, NETBSD_RC -> uninstallBsd(detect() == Manager.OPENBSD_RC);
            case LAUNCHD -> {
                for (String label : List.of("org.jtak.server", "org.jtak.agent")) {
                    run("launchctl", "bootout", "system/" + label);
                    if (!dryRun) {
                        Files.deleteIfExists(computer.at("/Library/LaunchDaemons/" + label + ".plist"));
                    }
                }
            }
            case WINDOWS -> {
                for (String task : List.of("JTAK Server", WINDOWS_CONTROL_TASK)) {
                    quiet(Proc.windowsTool("schtasks"), "/End", "/TN", task);
                    quiet(Proc.windowsTool("schtasks"), "/Delete", "/F", "/TN", task);
                }
            }
            default -> actions.add("no service manager, stop the background process by hand");
        }
        Firewall.close(this, layout.os);
    }

    private void uninstallRunit() throws IOException, InterruptedException {
        run("sv", "stop", "jtak");
        run("sv", "stop", "jtak-agent");
        for (String p : List.of("/var/service/jtak", "/etc/runit/runsvdir/default/jtak",
                "/var/service/jtak-agent", "/etc/runit/runsvdir/default/jtak-agent")) {
            if (!dryRun) {
                Files.deleteIfExists(computer.at(p));
            }
        }
        for (String root : List.of("/etc/sv", "/etc/runit/sv")) {
            for (String svc : List.of("jtak", "jtak-agent")) {
                Path dir = computer.at(root).resolve(svc);
                if (Files.isDirectory(dir)) {
                    run("rm", "-rf", dir.toString());
                }
            }
        }
    }

    private void uninstallSysvinit() throws IOException, InterruptedException {
        for (String cmd : List.of("run", "agent")) {
            String svc = cmd.equals("run") ? "jtak" : "jtak-agent";
            run("/etc/init.d/" + svc, "stop");
            if (computer.have("update-rc.d")) {
                run("update-rc.d", "-f", svc, "remove");
            } else if (computer.have("chkconfig")) {
                run("chkconfig", "--del", svc);
            }
            if (!dryRun) {
                for (String lvl : List.of("2", "3", "4", "5")) {
                    Files.deleteIfExists(computer.at("/etc/rc.d/rc" + lvl + ".d").resolve("S90" + svc));
                    Files.deleteIfExists(computer.at("/etc/rc" + lvl + ".d").resolve("S90" + svc));
                }
                Files.deleteIfExists(computer.at("/etc/init.d/" + svc));
                Files.deleteIfExists(supervisePath(layout, cmd));
            }
        }
    }

    private void uninstallBsd(boolean open) throws IOException, InterruptedException {
        for (String cmd : List.of("run", "agent")) {
            String svc = cmd.equals("run") ? "jtak" : "jtak_agent";
            if (open) {
                run("rcctl", "stop", svc);
                run("rcctl", "disable", svc);
            } else {
                run("/etc/rc.d/" + svc, "stop");
                disableInRcConf(computer.at("/etc/rc.conf"), svc + "=YES");
            }
            if (!dryRun) {
                Files.deleteIfExists(computer.at("/etc/rc.d/" + svc));
                Files.deleteIfExists(supervisePath(layout, cmd));
            }
        }
    }
}
