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
import java.util.concurrent.TimeUnit;

/** Installs JTAK as a system service with firewall rules on Linux, macOS, FreeBSD and Windows. */
public final class Installer {
    static final String NAME = "jtak";
    private static final PrintStream OUT = System.out;

    /** Where things go on this machine. */
    public record Layout(Path home, Path launcher, Path data, Path log, String os) {
    }

    private final Layout layout;
    private final boolean dryRun;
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
        if (n.contains("freebsd")) {
            return "freebsd";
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
            case "freebsd" -> Path.of("/var/db/jtak");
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
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IOException("timed out: " + String.join(" ", cmd));
        }
        if (p.exitValue() != 0 && !out.isBlank()) {
            OUT.println("  " + out.strip().replace("\n", "\n  "));
        }
        return p.exitValue();
    }

    String output(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor(30, TimeUnit.SECONDS);
            return p.exitValue() == 0 ? out : "";
        } catch (IOException e) {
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
    public enum Manager { SYSTEMD, OPENRC, RUNIT, LAUNCHD, RCD, WINDOWS, NONE }

    public Manager detect() {
        switch (layout.os) {
            case "windows":
                return Manager.WINDOWS;
            case "macos":
                return Manager.LAUNCHD;
            case "freebsd":
                return Manager.RCD;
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
                """.formatted(u(l.launcher), u(l.data), u(l.data));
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
        String args = ("run --data \"" + l.data + "\" --log \"" + l.log + "\"").replace("&", "&amp;")
                .replace("<", "&lt;").replace("\"", "&quot;");
        String cmd = ("\"" + l.launcher.normalize() + "\"").replace("&", "&amp;").replace("<", "&lt;");
        return """
                <?xml version="1.0" encoding="UTF-16"?>
                <Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
                  <RegistrationInfo><Description>JTAK Server</Description></RegistrationInfo>
                  <Triggers><BootTrigger><Enabled>true</Enabled></BootTrigger></Triggers>
                  <Principals><Principal id="Author"><UserId>S-1-5-18</UserId><RunLevel>HighestAvailable</RunLevel></Principal></Principals>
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
                """.formatted(cmd, args);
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
                """.formatted(u(l.launcher), u(l.data), u(l.log), u(l.log));
    }

    public static String runitScript(Layout l) {
        return """
                #!/bin/sh
                exec 2>&1
                exec chpst -u jtak:jtak %s run --data %s
                """.formatted(u(l.launcher), u(l.data));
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
                load_rc_config $name
                : ${jtak_enable:=NO}
                run_rc_command "$1"
                """.formatted(u(l.log), u(l.launcher), u(l.data));
    }

    public static String launchdPlist(Layout l) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0">
                <dict>
                  <key>Label</key><string>org.jtak.server</string>
                  <key>ProgramArguments</key>
                  <array><string>%s</string><string>run</string><string>--data</string><string>%s</string></array>
                  <key>RunAtLoad</key><true/>
                  <key>KeepAlive</key><true/>
                  <key>StandardOutPath</key><string>%s</string>
                  <key>StandardErrorPath</key><string>%s</string>
                </dict>
                </plist>
                """.formatted(u(l.launcher), u(l.data), u(l.log), u(l.log));
    }

    private void ensureUser() throws IOException, InterruptedException {
        if (output("id", "jtak").contains("uid=")) {
            return;
        }
        if (layout.os.equals("freebsd")) {
            run("pw", "useradd", "jtak", "-d", layout.data.toString(), "-s", "/usr/sbin/nologin", "-c", "JTAK Server");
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
            throw new IOException("no useradd or adduser command to create the jtak user");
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
            case RUNIT -> {
                Path svRoot = exists("/etc/runit/sv") ? Path.of("/etc/runit/sv") : Path.of("/etc/sv");
                Path enabledRoot = exists("/var/service") ? Path.of("/var/service")
                        : Path.of("/etc/runit/runsvdir/default");
                write(svRoot.resolve("jtak-agent").resolve("run"), agentRunitScript(layout), "rwxr-xr-x");
                write(svRoot.resolve("jtak").resolve("run"), runitScript(layout), "rwxr-xr-x");
                for (String svc : List.of("jtak-agent", "jtak")) {
                    Path enabled = enabledRoot.resolve(svc);
                    if (!Files.exists(enabled)) {
                        run("ln", "-s", svRoot.resolve(svc).toString(), enabled.toString());
                    } else {
                        run("sv", "restart", svc);
                    }
                }
            }
            case RCD -> {
                write(Path.of("/usr/local/etc/rc.d/jtak"), rcdScript(layout), "rwxr-xr-x");
                write(Path.of("/usr/local/etc/rc.d/jtak_agent"), agentRcdScript(layout), "rwxr-xr-x");
                run("sysrc", "jtak_enable=YES");
                run("sysrc", "jtak_agent_enable=YES");
                run("service", "jtak_agent", "restart");
                run("service", "jtak", "restart");
            }
            case LAUNCHD -> {
                Path plist = Path.of("/Library/LaunchDaemons/org.jtak.server.plist");
                write(plist, launchdPlist(layout), "rw-r--r--");
                run("launchctl", "bootout", "system/org.jtak.server");
                run("launchctl", "bootstrap", "system", plist.toString());
            }
            case WINDOWS -> {
                run("schtasks", "/End", "/TN", "JTAK Server");
                Path xml = layout.data.resolve("jtak-task.xml");
                actions.add("write " + xml);
                if (!dryRun) {
                    Files.createDirectories(layout.data);
                    Files.write(xml, taskXmlBytes(windowsTaskXml(layout)));
                }
                if (run("schtasks", "/Create", "/F", "/TN", "JTAK Server", "/XML", xml.toString()) != 0) {
                    throw new IOException("could not create the startup task");
                }
                run("schtasks", "/Run", "/TN", "JTAK Server");
            }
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
        Firewall.open(this, layout.os, tcpPorts, udpPorts);
        return m;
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
            case RUNIT -> {
                run("sv", "stop", "jtak");
                run("sv", "stop", "jtak-agent");
                for (String p : List.of("/var/service/jtak", "/etc/runit/runsvdir/default/jtak",
                        "/var/service/jtak-agent", "/etc/runit/runsvdir/default/jtak-agent")) {
                    if (!dryRun) {
                        Files.deleteIfExists(Path.of(p));
                    }
                }
            }
            case RCD -> {
                run("service", "jtak", "stop");
                run("service", "jtak_agent", "stop");
                run("sysrc", "-x", "jtak_enable");
                run("sysrc", "-x", "jtak_agent_enable");
                if (!dryRun) {
                    Files.deleteIfExists(Path.of("/usr/local/etc/rc.d/jtak"));
                    Files.deleteIfExists(Path.of("/usr/local/etc/rc.d/jtak_agent"));
                }
            }
            case LAUNCHD -> {
                run("launchctl", "bootout", "system/org.jtak.server");
                if (!dryRun) {
                    Files.deleteIfExists(Path.of("/Library/LaunchDaemons/org.jtak.server.plist"));
                }
            }
            case WINDOWS -> {
                run("schtasks", "/End", "/TN", "JTAK Server");
                run("schtasks", "/Delete", "/F", "/TN", "JTAK Server");
            }
            case NONE -> actions.add("no service manager, stop the background process by hand");
            default -> throw new IllegalStateException();
        }
        Firewall.close(this, layout.os);
    }
}
