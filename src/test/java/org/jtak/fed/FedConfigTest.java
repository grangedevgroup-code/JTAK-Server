package org.jtak.fed;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The lists inside the federation settings. */
class FedConfigTest {
    @Test
    void aMissingListIsMadeInTheSettings() {
        Map<String, Object> settings = Json.map("groups", "not a list");
        for (String key : List.of("trustedCAs", "groups")) {
            FedConfig.list(settings, key).add("added");
            assertEquals(List.of("added"), settings.get(key));
            assertEquals(List.of("added"), FedConfig.list(settings, key));
        }
    }

    @Test
    void settingsOutliveARestart(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("federation.json");
        FedConfig first = new FedConfig(file, 9001);
        assertEquals(9001L, Json.num(first.snapshot(), "v2Port", 0));
        first.update(c -> c.put("v2Port", 9100));
        Map<String, Object> again = new FedConfig(file, 9001).snapshot();
        assertEquals(List.of(9100L, 4L), List.of(Json.num(again, "v2Port", 0), Json.num(again, "maxHops", 0)));
        Files.writeString(file, "{");
        assertThrows(Json.ParseException.class, () -> new FedConfig(file, 9001), "damaged settings were replaced");
    }

    @Test
    void aPartnerIsFoundByFingerprintIdOrName() {
        Map<String, Object> byPrint = Json.map("id", "AB:CD", "name", "First");
        Map<String, Object> byId = Json.map("id", "second", "name", "Second server");
        Map<String, Object> settings = Json.map("federates", List.of(byPrint, byId));
        assertEquals("", FedConfig.norm(null));
        assertEquals(byPrint, FedConfig.federate(settings, "ab-cd", ""));
        assertEquals(byPrint, FedConfig.federate(settings, "", "FIRST"));
        assertEquals(byId, FedConfig.federate(settings, "", "second"));
        assertEquals(null, FedConfig.federate(settings, "", ""));
        assertEquals(null, FedConfig.federate(settings, "ef", "third"));
    }
}
