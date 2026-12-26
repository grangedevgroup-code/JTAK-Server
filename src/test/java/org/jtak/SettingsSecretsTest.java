package org.jtak;

import java.util.List;
import java.util.Map;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Secrets in the settings that administrators see and send back. */
class SettingsSecretsTest {
    private static Map<String, Object> mesh(Object... fields) {
        return Json.map("meshtastic", Json.map(fields));
    }

    private static String shown(String upstream) {
        return Json.str(Json.obj(SettingsSecrets.hide(mesh("upstream", upstream)), "meshtastic"), "upstream", "");
    }

    @Test
    void aBrokerPasswordIsNeverShown() {
        assertEquals("mqtt://gate:********@broker.example.org:1883", shown("mqtt://gate:open-sesame@broker.example.org:1883"));
        for (String mistyped : List.of("gate:open-sesame@broker.example.org", "mqtt://gate:open-/sesame@broker.example.org", "mqtt://gate:open-@sesame@broker.example.org", "gate:open-//sesame@x")) {
            assertFalse(shown(mistyped).contains("sesame"), shown(mistyped));
        }
        for (String open : List.of("", "broker.example.org:1883", "mqtt://broker.example.org", "mqtt://broker.example.org:1883", "mqtt://gate@broker.example.org:1883")) {
            assertEquals(open, shown(open));
        }
    }

    @Test
    void aHiddenPasswordComesBackOnlyForTheSameBroker() {
        Map<String, Object> saved = mesh("upstream", "mqtt://gate:open-sesame@broker.example.org");
        Map<String, Object> sent = SettingsSecrets.hide(saved);
        SettingsSecrets.restore(sent, saved);
        assertEquals(saved, sent);
        Map<String, Object> moved = mesh("upstream", "mqtt://gate:********@elsewhere.example.org");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SettingsSecrets.restore(moved, saved)).getMessage().contains("enter its password again"));
    }

    @Test
    void aCopiedChannelKeepsItsKey() {
        Map<String, Object> saved = mesh("channels", List.of(Json.map("name", "Team", "key", "AAECAwQFBgcICQoLDA0ODw==")));
        Map<String, Object> sent = mesh("channels", List.of(Json.map("name", "Team", "key", SettingsSecrets.MASK), Json.map("name", "Team", "key", SettingsSecrets.MASK), Json.map("name", "Open", "key", "AQ==")));
        SettingsSecrets.restore(sent, saved);
        assertEquals(List.of("AAECAwQFBgcICQoLDA0ODw==", "AAECAwQFBgcICQoLDA0ODw==", "AQ=="),
                Json.objects(Json.obj(sent, "meshtastic"), "channels").stream().map(c -> c.get("key")).toList());
        Map<String, Object> renamed = mesh("channels", List.of(Json.map("name", "Other", "key", SettingsSecrets.MASK)));
        assertThrows(IllegalArgumentException.class, () -> SettingsSecrets.restore(renamed, saved));
    }
}
