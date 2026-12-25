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
import org.jtak.util.PrivateFiles;
import org.jtak.util.Proc;

/** Installs JTAK as a system service with firewall rules on Linux, macOS, FreeBSD and Windows. */
public final class Installer {
    static final String NAME = "jtak";
    private static final PrintStream OUT = System.out;
    // Install steps such as package installs may take minutes, while status queries should answer quickly.
    private static final int COMMAND_TIMEOUT_SECONDS = 600;
    private static final int QUERY_TIMEOUT_SECONDS = 30;

    /** Where things go on this machine. */
    public record Layout(Path home, Path launcher, Path data, Path log, String os) {
    }

    private final Layout layout;
    final boolean dryRun;
    private final List<String> actions = new ArrayList<>();

    public Installer(Layout layout, boolean dryRun) {
        this.layout = layout;
        this.dryRun = dryRun;
    }

    public List<String> actions() {
        return actions;
    }

    public static String os() {
        String n = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (n.contains("win")) {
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
            case "windows" -> Path.of(env("ProgramData", "C:\\ProgramData"), "JTAK");
            case "macos" -> Path.of("/Library/Application Support/JTAK");
            case "freebsd", "openbsd", "netbsd", "dragonfly" -> Path.of("/var/db/jtak");
            default -> Path.of("/var/lib/jtak");
        };
        Path log = win ? data.resolve("jtak.log") : Path.of("/var/log/jtak.log");
        return new Layout(home, launcher, data, log, os);
    }

    private static String env(String k, String def) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? def : v;
    }

    static boolean exists(String p) {
        return Files.exists(Path.of(p));
    }

    static boolean have(String cmd) {
        String path = System.getenv("PATH");
        if (path == null) {
            return false;
        }
        for (String dir : path.split(java.io.File.pathSeparator)) {
            if (Files.isExecutable(Path.of(dir, cmd)) || Files.isExecutable(Path.of(dir, cmd + ".exe"))) {
                return true;
            }
        }
        return false;
    }

    /** Runs a command and returns its exit code, recording it in dry runs instead. */
    int run(String... cmd) throws IOException, InterruptedException {
        actions.add(String.join(" ", cmd));
        if (dryRun) {
            return 0;
        }
        Proc.Result r = Proc.run(COMMAND_TIMEOUT_SECONDS, cmd);
        if (r.code() == -1) {
            throw new IOException("timed out: " + String.join(" ", cmd));
        }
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
        Proc.Result r = Proc.run(COMMAND_TIMEOUT_SECONDS, cmd);
        if (r.code() == -1) {
            throw new IOException("timed out: " + String.join(" ", cmd));
        }
        return r.code();
    }

    String output(String... cmd) {
        try {
            Proc.Result r = Proc.run(QUERY_TIMEOUT_SECONDS, cmd);
            return r.ok() ? r.output() : "";
        } catch (IOException e) {
            // A query that cannot run is treated as finding nothing.
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    void write(Path p, String content, String perms) throws IOException {
        actions.add("write " + p);
        if (dryRun) {
            return;
        }
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
        if (perms != null) {
            try {
                Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(perms));
            } catch (UnsupportedOperationException e) {
                actions.add("no POSIX permissions for " + p);
            }
        }
    }

    /** The service managers this installer knows. */
    public enum Manager { SYSTEMD, OPENRC, RUNIT, SYSVINIT, LAUNCHD, RCD, OPENBSD_RC, NETBSD_RC, WINDOWS, NONE }

    /** The TCP and UDP ports the saved configuration and federation settings listen on, for the firewall. */
    public static int[][] ports(org.jtak.Config c, Path data) {
        List<Integer> tcp = new ArrayList<>();
        for (int p : new int[] {c.tcpPort, c.tlsPort, c.httpPort, c.httpsPort, c.enrollPort}) {
            if (p > 0 && !tcp.contains(p)) {
                tcp.add(p);
            }
        }
        for (int p : federationPorts(data)) {
            if (!tcp.contains(p)) {
                tcp.add(p);
            }
        }
        List<Integer> udp = new ArrayList<>();
        if (c.udpPort > 0) {
            udp.add(c.udpPort);
        }
        if (org.jtak.util.Json.bool(c.video, "enabled", true)) {
            long rtsp = org.jtak.util.Json.num(c.video, "rtspPort", org.jtak.core.LiveVideo.DEFAULT_RTSP_PORT);
            long rtp = org.jtak.util.Json.num(c.video, "rtpPort", org.jtak.core.LiveVideo.DEFAULT_RTP_PORT);
            if (rtsp > 0 && rtsp <= org.jtak.net.Ports.MAX_PORT && !tcp.contains((int) rtsp)) {
                tcp.add((int) rtsp);
            }
            long rtmp = org.jtak.util.Json.num(c.video, "rtmpPort", org.jtak.core.LiveVideo.DEFAULT_RTMP_PORT);
            if (rtmp > 0 && rtmp <= org.jtak.net.Ports.MAX_PORT && !tcp.contains((int) rtmp)) {
                tcp.add((int) rtmp);
            }
            if (rtp > 0 && rtp < org.jtak.net.Ports.MAX_PORT) {
                udp.add((int) rtp);
                udp.add((int) rtp + 1);
            }
        }
        addVoiceAndCallPorts(c, tcp, udp);
        if (org.jtak.util.Json.bool(c.acme, "enabled", false)) {
            long acme = org.jtak.util.Json.num(c.acme, "challengePort", org.jtak.core.LetsEncrypt.DEFAULT_CHALLENGE_PORT);
            if (acme > 0 && acme <= org.jtak.net.Ports.MAX_PORT && !tcp.contains((int) acme)) {
                tcp.add((int) acme);
            }
        }
        return new int[][] {
            tcp.stream().distinct().mapToInt(Integer::intValue).toArray(),
            udp.stream().distinct().mapToInt(Integer::intValue).toArray()
        };
    }

    private static void addVoiceAndCallPorts(org.jtak.Config c, List<Integer> tcp, List<Integer> udp) {
        if (org.jtak.util.Json.bool(c.voice, "enabled", true)) {
            long voice = org.jtak.util.Json.num(c.voice, "port", org.jtak.core.Voice.DEFAULT_PORT);
            if (voice > 0 && voice <= org.jtak.net.Ports.MAX_PORT) {
                tcp.add((int) voice);
                udp.add((int) voice);
            }
        }
        int turn = org.jtak.core.Calls.turnPort(c.calls);
        if (!org.jtak.util.Json.bool(c.calls, "disabled", false) && turn > 0) {
            udp.add(turn);
            int[] range = org.jtak.core.Calls.relayRange(org.jtak.util.Json.str(c.calls, "relayPorts", ""));
            for (int p = range[0]; p <= range[1]; p++) {
                udp.add(p);
            }
        }
        if (org.jtak.util.Json.bool(c.meshtastic, "enabled", false)) {
            long mqtt = org.jtak.util.Json.num(c.meshtastic, "brokerPort", org.jtak.Config.DEFAULT_MQTT_PORT);
            if (mqtt > 0 && mqtt <= org.jtak.net.Ports.MAX_PORT) {
                tcp.add((int) mqtt);
            }
        }
    }

    /** The federation ports that are turned on in federation.json, read without writing anything. */
    public static List<Integer> federationPorts(Path data) {
        List<Integer> out = new ArrayList<>();
        Path f = data.resolve("federation.json");
        if (!Files.isRegularFile(f)) {
            return out;
        }
        java.util.Map<String, Object> m;
        try {
            m = org.jtak.util.Json.parseObject(Files.readString(f));
        } catch (IOException | RuntimeException e) {
            // A settings file that cannot be read has no federation ports to open.
            return out;
        }
        if (!org.jtak.util.Json.bool(m, "enabled", false)) {
            return out;
        }
        java.util.Map<String, Object> tok = org.jtak.util.Json.obj(m, "tokenAuth");
        long[] ports = {
            org.jtak.util.Json.num(m, "v1Port", org.jtak.fed.FedConfig.DEFAULT_V1_PORT),
            org.jtak.util.Json.num(m, "v2Port", org.jtak.fed.FedConfig.DEFAULT_V2_PORT),
            org.jtak.util.Json.bool(tok, "enabled", false)
                    ? org.jtak.util.Json.num(tok, "port", org.jtak.fed.FedConfig.DEFAULT_TOKEN_PORT)
                    : 0
        };
        for (long p : ports) {
            if (p > 0 && p <= org.jtak.net.Ports.MAX_PORT) {
                out.add((int) p);
            }
        }
        return out;
    }

    /** The ports of the configuration in this layout's data folder, read without writing anything. */
    int[][] ports() throws IOException {
        return ports(org.jtak.Config.load(layout.data.resolve("config.json")), layout.data);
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
        if (exists("/run/systemd/system") || pid1.equals("systemd")) {
            return Manager.SYSTEMD;
        }
        if (have("openrc-run") && (exists("/run/openrc") || pid1.equals("init") && exists("/sbin/openrc"))) {
            return Manager.OPENRC;
        }
        if (pid1.equals("runit") || pid1.equals("runsvdir") || exists("/run/runit")) {
            return Manager.RUNIT;
        }
        if (pid1.equals("init") && exists("/etc/init.d") && (have("update-rc.d") || have("chkconfig")
                || exists("/etc/rc.d/rc3.d") || exists("/etc/rc3.d"))) {
            return Manager.SYSVINIT;
        }
        return Manager.NONE;
    }

    String command() {
        return quote(layout.launcher.toString()) + " run --data " + quote(layout.data.toString());
    }

    static String quote(String s) {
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
        String nologin = exists("/usr/sbin/nologin") ? "/usr/sbin/nologin" : "/sbin/nologin";
        if (have("useradd")) {
            run("useradd", "--system", "--home-dir", layout.data.toString(), "--no-create-home", "--shell", nologin,
                    "--user-group", "jtak");
        } else if (have("adduser")) {
            run("addgroup", "-S", "jtak");
            run("adduser", "-S", "-D", "-H", "-h", layout.data.toString(), "-s", nologin, "-G", "jtak", "jtak");
        } else {
            addUserByHand(nologin);
        }
    }

    /** Creates the jtak system user and group in the account files when no account tool is installed. */
    private void addUserByHand(String nologin) throws IOException {
        Path passwd = Path.of("/etc/passwd");
        Path group = Path.of("/etc/group");
        actions.add("add the jtak user to /etc/passwd and /etc/group");
        if (dryRun) {
            return;
        }
        java.util.Set<Integer> used = new java.util.HashSet<>();
        for (Path f : List.of(passwd, group)) {
            if (Files.exists(f)) {
                for (String line : Files.readAllLines(f)) {
                    String[] p = line.split(":");
                    if (p.length > 2) {
                        try {
                            used.add(Integer.parseInt(p[2]));
                        } catch (NumberFormatException e) {
                            continue;
                        }
                    }
                }
            }
        }
        int id = 999;
        while (id >= 100 && used.contains(id)) {
            id--;
        }
        if (id < 100) {
            throw new IOException("no free system user id for the jtak user");
        }
        Files.writeString(group, "jtak:x:" + id + ":\n", java.nio.file.StandardOpenOption.APPEND);
        Files.writeString(passwd, "jtak:x:" + id + ":" + id + ":JTAK Server:" + layout.data + ":" + nologin + "\n",
                java.nio.file.StandardOpenOption.APPEND);
        Path shadow = Path.of("/etc/shadow");
        if (Files.exists(shadow)) {
            Files.writeString(shadow, "jtak:!:" + (System.currentTimeMillis() / 86_400_000L) + "::::::\n",
                    java.nio.file.StandardOpenOption.APPEND);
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
            if (!layout.os.equals("windows")) {
                actions.add("touch " + layout.log);
                if (!dryRun && !Files.exists(layout.log)) {
                    Files.createFile(layout.log);
                }
                run("chown", "jtak:jtak", layout.log.toString());
            }
        }
    }

    /** A step the administrator still has to take by hand after installing, or null. */
    public String followUp;

    /** Installs and starts the service and returns the manager used. */
    public Manager install(int[] tcpPorts, int[] udpPorts) throws IOException, InterruptedException {
        Manager m = detect();
        boolean unix = !layout.os.equals("windows");
        boolean ownUser = unix && !layout.os.equals("macos") && m != Manager.NONE;
        if (ownUser) {
            ensureUser();
        }
        prepareData(ownUser);
        switch (m) {
            case SYSTEMD -> {
                write(Path.of("/etc/systemd/system/jtak.service"), systemdUnit(layout), "rw-r--r--");
                write(Path.of("/etc/systemd/system/jtak-agent.service"), agentSystemdUnit(layout), "rw-r--r--");
                run("systemctl", "daemon-reload");
                run("systemctl", "enable", "jtak", "jtak-agent");
                run("systemctl", "restart", "jtak-agent");
                run("systemctl", "restart", "jtak");
            }
            case OPENRC -> {
                write(Path.of("/etc/init.d/jtak"), openrcScript(layout), "rwxr-xr-x");
                write(Path.of("/etc/init.d/jtak-agent"), agentOpenrcScript(layout), "rwxr-xr-x");
                run("rc-update", "add", "jtak", "default");
                run("rc-update", "add", "jtak-agent", "default");
                run("rc-service", "jtak-agent", "restart");
                run("rc-service", "jtak", "restart");
            }
            case RUNIT -> installRunit();
            case RCD -> {
                write(Path.of("/usr/local/etc/rc.d/jtak"), rcdScript(layout), "rwxr-xr-x");
                write(Path.of("/usr/local/etc/rc.d/jtak_agent"), agentRcdScript(layout), "rwxr-xr-x");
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
                    stopWithOldScript(Path.of("/etc/rc.d/" + svc), cmd);
                    write(Path.of("/etc/rc.d/" + svc), openbsdRcScript(layout, cmd), "rwxr-xr-x");
                    run("rcctl", "enable", svc);
                    run("rcctl", "restart", svc);
                }
            }
            case NETBSD_RC -> {
                for (String cmd : List.of("agent", "run")) {
                    String svc = cmd.equals("run") ? "jtak" : "jtak_agent";
                    write(supervisePath(layout, cmd), superviseScript(layout, cmd), "rwxr-xr-x");
                    write(Path.of("/etc/rc.d/" + svc), netbsdRcScript(layout, cmd), "rwxr-xr-x");
                    enableInRcConf(Path.of("/etc/rc.conf"), svc + "=YES");
                    run("/etc/rc.d/" + svc, "restart");
                }
            }
            case LAUNCHD -> {
                for (String cmd : List.of("agent", "run")) {
                    String label = cmd.equals("run") ? "org.jtak.server" : "org.jtak.agent";
                    Path plist = Path.of("/Library/LaunchDaemons/" + label + ".plist");
                    write(plist, launchdPlist(layout, cmd), "rw-r--r--");
                    run("launchctl", "bootout", "system/" + label);
                    run("launchctl", "bootstrap", "system", plist.toString());
                }
            }
            case WINDOWS -> installWindows();
            case NONE -> {
                actions.add("start in background: " + command());
                if (!dryRun) {
                    new ProcessBuilder(layout.launcher.toString(), "run", "--data", layout.data.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(ProcessBuilder.Redirect.appendTo(layout.log.toFile()))
                            .start();
                }
            }
            default -> throw new IllegalStateException();
        }
        followUp = Firewall.open(this, layout.os, tcpPorts, udpPorts);
        return m;
    }

    private void installRunit() throws IOException, InterruptedException {
        Path svRoot = exists("/etc/runit/sv") ? Path.of("/etc/runit/sv") : Path.of("/etc/sv");
        Path enabledRoot = exists("/var/service") ? Path.of("/var/service")
                : Path.of("/etc/runit/runsvdir/default");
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
            stopWithOldScript(Path.of("/etc/init.d/" + svc), cmd);
            write(Path.of("/etc/init.d/" + svc), sysvinitScript(layout, cmd), "rwxr-xr-x");
            if (have("update-rc.d")) {
                run("update-rc.d", svc, "defaults");
            } else if (have("chkconfig")) {
                run("chkconfig", "--add", svc);
                run("chkconfig", svc, "on");
            } else {
                for (String lvl : List.of("2", "3", "4", "5")) {
                    Path dir = exists("/etc/rc.d/rc" + lvl + ".d") ? Path.of("/etc/rc.d/rc" + lvl + ".d")
                            : Path.of("/etc/rc" + lvl + ".d");
                    run("ln", "-sf", "/etc/init.d/" + svc, dir.resolve("S90" + svc).toString());
                }
            }
            run("/etc/init.d/" + svc, "restart");
        }
    }

    private void installWindows() throws IOException, InterruptedException {
        for (String cmd : List.of("agent", "run")) {
            String task = cmd.equals("run") ? "JTAK Server" : "JTAK Server Control";
            quiet(org.jtak.util.Proc.windowsTool("schtasks"), "/End", "/TN", task);
            Path xml = layout.data.resolve(cmd.equals("run") ? "jtak-task.xml" : "jtak-agent-task.xml");
            actions.add("write " + xml);
            if (!dryRun) {
                Files.createDirectories(layout.data);
                Files.write(xml, taskXmlBytes(windowsTaskXml(layout, cmd)));
            }
            if (run(org.jtak.util.Proc.windowsTool("schtasks"), "/Create", "/F", "/TN", task, "/XML", xml.toString()) != 0) {
                throw new IOException("could not create the startup task " + task);
            }
            run(org.jtak.util.Proc.windowsTool("schtasks"), "/Run", "/TN", task);
        }
    }

    /** Sets or clears an rc.conf switch with sysrc, or by editing rc.conf where sysrc is missing. */
    private void rcConf(boolean on, String key) throws IOException, InterruptedException {
        if (have("sysrc")) {
            if (on) {
                run("sysrc", key + "=YES");
            } else {
                run("sysrc", "-x", key);
            }
        } else if (on) {
            enableInRcConf(Path.of("/etc/rc.conf"), key + "=\"YES\"");
        } else {
            disableInRcConf(Path.of("/etc/rc.conf"), key + "=\"YES\"");
            disableInRcConf(Path.of("/etc/rc.conf"), key + "=YES");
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
        String s = Files.readString(conf);
        if (!s.lines().anyMatch(x -> x.strip().equals(line))) {
            PrivateFiles.update(conf, s + (s.isEmpty() || s.endsWith("\n") ? "" : "\n") + line + "\n");
        }
    }

    /** Removes a line from an rc.conf style file. */
    private void disableInRcConf(Path conf, String line) throws IOException {
        actions.add("remove " + line + " from " + conf);
        if (dryRun || !Files.exists(conf)) {
            return;
        }
        StringBuilder b = new StringBuilder();
        for (String x : Files.readAllLines(conf)) {
            if (!x.strip().equals(line)) {
                b.append(x).append('\n');
            }
        }
        PrivateFiles.update(conf, b.toString());
    }

    /** Stops and removes the service, keeping the data folder. */
    public void uninstall() throws IOException, InterruptedException {
        switch (detect()) {
            case SYSTEMD -> {
                run("systemctl", "disable", "--now", "jtak", "jtak-agent");
                actions.add("delete /etc/systemd/system/jtak.service and jtak-agent.service");
                if (!dryRun) {
                    Files.deleteIfExists(Path.of("/etc/systemd/system/jtak.service"));
                    Files.deleteIfExists(Path.of("/etc/systemd/system/jtak-agent.service"));
                }
                run("systemctl", "daemon-reload");
            }
            case OPENRC -> {
                for (String svc : List.of("jtak", "jtak-agent")) {
                    run("rc-service", svc, "stop");
                    run("rc-update", "del", svc, "default");
                    if (!dryRun) {
                        Files.deleteIfExists(Path.of("/etc/init.d/" + svc));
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
                    Files.deleteIfExists(Path.of("/usr/local/etc/rc.d/jtak"));
                    Files.deleteIfExists(Path.of("/usr/local/etc/rc.d/jtak_agent"));
                }
            }
            case SYSVINIT -> uninstallSysvinit();
            case OPENBSD_RC, NETBSD_RC -> uninstallBsd(detect() == Manager.OPENBSD_RC);
            case LAUNCHD -> {
                for (String label : List.of("org.jtak.server", "org.jtak.agent")) {
                    run("launchctl", "bootout", "system/" + label);
                    if (!dryRun) {
                        Files.deleteIfExists(Path.of("/Library/LaunchDaemons/" + label + ".plist"));
                    }
                }
            }
            case WINDOWS -> {
                for (String task : List.of("JTAK Server", "JTAK Server Control")) {
                    quiet(org.jtak.util.Proc.windowsTool("schtasks"), "/End", "/TN", task);
                    quiet(org.jtak.util.Proc.windowsTool("schtasks"), "/Delete", "/F", "/TN", task);
                }
            }
            case NONE -> actions.add("no service manager, stop the background process by hand");
            default -> throw new IllegalStateException();
        }
        Firewall.close(this, layout.os);
    }

    private void uninstallRunit() throws IOException, InterruptedException {
        run("sv", "stop", "jtak");
        run("sv", "stop", "jtak-agent");
        for (String p : List.of("/var/service/jtak", "/etc/runit/runsvdir/default/jtak",
                "/var/service/jtak-agent", "/etc/runit/runsvdir/default/jtak-agent")) {
            if (!dryRun) {
                Files.deleteIfExists(Path.of(p));
            }
        }
        for (String root : List.of("/etc/sv", "/etc/runit/sv")) {
            for (String svc : List.of("jtak", "jtak-agent")) {
                Path dir = Path.of(root, svc);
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
            if (have("update-rc.d")) {
                run("update-rc.d", "-f", svc, "remove");
            } else if (have("chkconfig")) {
                run("chkconfig", "--del", svc);
            }
            if (!dryRun) {
                for (String lvl : List.of("2", "3", "4", "5")) {
                    Files.deleteIfExists(Path.of("/etc/rc.d/rc" + lvl + ".d", "S90" + svc));
                    Files.deleteIfExists(Path.of("/etc/rc" + lvl + ".d", "S90" + svc));
                }
                Files.deleteIfExists(Path.of("/etc/init.d/" + svc));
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
                disableInRcConf(Path.of("/etc/rc.conf"), svc + "=YES");
            }
            if (!dryRun) {
                Files.deleteIfExists(Path.of("/etc/rc.d/" + svc));
                Files.deleteIfExists(supervisePath(layout, cmd));
            }
        }
    }
}
