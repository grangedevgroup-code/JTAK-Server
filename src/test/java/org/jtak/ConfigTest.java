package org.jtak;

import java.util.List;
import java.util.Map;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Settings read from a file that a person may have written. */
class ConfigTest {
    private final Config config = new Config();

    private String history(Object... retention) {
        Config fresh = new Config();
        fresh.apply(Json.map("retention", Json.map(retention)));
        return fresh.saveHistory + " " + fresh.historyDays;
    }

    @Test
    void theSavedFileIsOnlyForItsOwner(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Path file = dir.resolve("config.json");
        config.save(file);
        java.nio.file.attribute.PosixFileAttributeView view = java.nio.file.Files.getFileAttributeView(file, java.nio.file.attribute.PosixFileAttributeView.class);
        String rights = view == null ? "rw-------" : java.nio.file.attribute.PosixFilePermissions.toString(view.readAttributes().permissions());
        assertEquals("rw-------", rights, "the settings hold passwords");
    }

    @Test
    void portsThatCannotExistAreIgnored() {
        config.apply(Json.map("ports", Json.map("tcp", -1, "tls", 65_536, "http", 0, "https", 65_535, "enroll", "none")));
        assertEquals(List.of(new Config().tcpPort, new Config().tlsPort, 0, 65_535, new Config().enrollPort),
                List.of(config.tcpPort, config.tlsPort, config.httpPort, config.httpsPort, config.enrollPort));
    }

    @Test
    void emailIsReadyWithAHostAndASender() {
        assertFalse(config.emailReady());
        config.emailEnabled = true;
        config.emailHost = " ";
        config.emailFrom = "tak@example.org";
        assertFalse(config.emailReady());
        config.emailHost = "mail.example.org";
        config.emailFrom = "";
        assertFalse(config.emailReady());
        config.emailFrom = "tak@example.org";
        assertTrue(config.emailReady());
    }

    /** Older files had no switch, and turned the history off by keeping it for 0 days. */
    @Test
    void anOldFileThatTurnedTheHistoryOffStillDoes() {
        String kept = "true " + new Config().historyDays;
        assertEquals(kept, history());
        assertEquals("false " + new Config().historyDays, history("historyDays", 0));
        assertEquals("true 0", history("historyDays", 0, "saveHistory", true));
        assertEquals("true 9", history("historyDays", 9));
        assertEquals("false " + new Config().historyDays, history("saveHistory", false));
    }

    @Test
    void emailSettingsThatMakeNoSenseChangeNothing() {
        String before = config.emailSecurity;
        config.apply(Json.map("email", Json.map("security", "rot13", "whitelist", List.of("not a rule", Map.of("domain", "example.org")))));
        assertEquals(before, config.emailSecurity);
        assertEquals(List.of(Map.of("domain", "example.org")), config.registrationWhitelist);
        config.apply(Json.map("email", Json.map("security", "none")));
        assertEquals("none", config.emailSecurity);
    }
}
