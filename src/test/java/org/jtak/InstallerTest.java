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
        assertTrue(Installer.rcdScript(L).contains("command_args=\"-u jtak"));
        assertTrue(Installer.launchdPlist(L).contains("<string>/var/lib/jtak</string>"));
    }
}
