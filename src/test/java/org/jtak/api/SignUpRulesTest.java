package org.jtak.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.jtak.Config;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import java.util.List;

/** Which email addresses may sign up, and which groups they join. */
class SignUpRulesTest {
    private static List<String> groups(Config c, String address, String token) {
        return RegistrationRoutes.signUpGroups(c, address, token);
    }

    @Test
    void domainsAreAllowedAndBlocked() {
        Config c = new Config();
        c.registrationGroups = List.of("New");
        assertNull(groups(c, "no address", ""));
        assertEquals(List.of("New"), groups(c, "a@any.test", ""));
        assertNull(groups(c, "a@any.test", "unexpected token"));
        c.blockedDomains = List.of(" ", "@Evil.test", ".bad.test");
        assertNull(groups(c, "a@evil.test", ""));
        assertNull(groups(c, "a@mail.EVIL.test", ""));
        assertNull(groups(c, "a@x.bad.test", ""));
        assertEquals(List.of("New"), groups(c, "a@bad.test", ""));
        c.allowedDomains = List.of("good.test");
        assertNull(groups(c, "a@any.test", ""));
        assertEquals(List.of("New"), groups(c, "a@sub.good.test", ""));
    }

    @Test
    void theWhitelistPicksTheGroups() {
        Config c = new Config();
        c.registrationGroups = List.of("New");
        c.registrationWhitelist = List.of(
                Json.map("token", "fire-2026", "group", "Fire", "groups", List.of("Radio")),
                Json.map("domain", "@Police.test", "privateGroup", true),
                Json.map("domain", ".county.test", "privateGroup", false));
        assertEquals(List.of("Fire", "Radio"), groups(c, "a@any.test", "fire-2026"));
        assertNull(groups(c, "a@any.test", "wrong"));
        assertEquals(List.of("police.test"), groups(c, "a@police.test", ""));
        assertEquals(List.of("New"), groups(c, "a@ems.county.test", ""));
        assertNull(groups(c, "a@any.test", ""));
        c.registrationWhitelist = List.of(Json.map("privateGroup", true));
        assertEquals(List.of("New"), groups(c, "a@any.test", ""), "a group cannot be named after every domain");
    }
}
