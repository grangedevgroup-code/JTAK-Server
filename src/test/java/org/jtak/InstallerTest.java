package org.jtak;

import org.jtak.install.Installer;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

class InstallerTest {
    static final Installer.Layout L = new Installer.Layout(Path.of("/opt/jtak"), Path.of("/opt/jtak/bin/jtak"),
            Path.of("/var/lib/jtak"), Path.of("/var/log/jtak.log"), "linux");

    @Test
    void serviceFilesRunAsTheServiceUser() {
        String unit = Installer.systemdUnit(L);
        assertTrue(unit.contains("User=jtak"));
        assertTrue(unit.contains("ExecStart=/opt/jtak/bin/jtak run --data /var/lib/jtak"));
        assertTrue(unit.contains("ReadWritePaths=/var/lib/jtak"));
        assertTrue(unit.contains("SuccessExitStatus=143"));
        assertTrue(Installer.openrcScript(L).contains("command_user=\"jtak:jtak\""));
        assertTrue(Installer.runitScript(L).contains("chpst -u jtak:jtak"));
        assertTrue(Installer.rcdScript(L).contains("command_args=\"-r -R 5 -u jtak"));
        assertTrue(Installer.launchdPlist(L).contains("<string>/var/lib/jtak</string>"));
    }

    @Test
    void servicesComeBackAfterCrashesAndReboots() {
        assertTrue(Installer.systemdUnit(L).contains("Restart=always"));
        assertTrue(Installer.systemdUnit(L).contains("StartLimitIntervalSec=0"));
        assertTrue(Installer.openrcScript(L).contains("supervisor=supervise-daemon"));
        assertTrue(Installer.launchdPlist(L).contains("<key>KeepAlive</key><true/>"));
        String agent = Installer.agentSystemdUnit(L);
        assertTrue(agent.contains("ExecStart=/opt/jtak/bin/jtak agent --data /var/lib/jtak"));
        assertTrue(agent.contains("Restart=always"));
        assertTrue(!agent.contains("User="), "the agent runs as root");
        assertTrue(Installer.agentOpenrcScript(L).contains("respawn_max=0"));
        assertTrue(Installer.agentRcdScript(L).contains("-r -R 5"));
        String task = Installer.windowsTaskXml(L);
        assertTrue(task.contains("<RestartOnFailure>"));
        assertTrue(task.contains("<BootTrigger>"));
        assertTrue(task.contains("S-1-5-18"));
    }

    @Test
    void windowsTaskXmlIsLittleEndianUtf16() {
        byte[] b = Installer.taskXmlBytes("<?xml");
        org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[] {(byte) 0xFF, (byte) 0xFE, '<', 0, '?', 0}, java.util.Arrays.copyOf(b, 6));
    }

    @Test
    void windowsTaskQuotesTheLauncherPath() {
        Installer.Layout w = new Installer.Layout(Path.of("C:/Program Files/JTAK"), Path.of("C:/Program Files/JTAK/bin/../bin/jtak.cmd"),
                Path.of("C:/ProgramData/JTAK"), Path.of("C:/ProgramData/JTAK/jtak.log"), "windows");
        String xml = Installer.windowsTaskXml(w);
        assertTrue(xml.contains("<Command>\"" + Path.of("C:/Program Files/JTAK/bin/jtak.cmd") + "\"</Command>"), xml);
    }
}
