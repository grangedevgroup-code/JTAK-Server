package org.jtak;

import java.util.List;
import org.jtak.auth.Bcrypt;
import org.jtak.auth.Directory;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Users moved between servers in the official UserAuthenticationFile.xml. */
class UserFileTest {
    private static String user(String name, String password, String role, String groups) {
        return "<User identifier=\"" + name + "\" password=\"" + password + "\" role=\"" + role + "\">" + groups + "</User>";
    }

    @Test
    void oneUserWhoCannotBeImportedDoesNotStopTheOthers() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            Directory users = live.server.directory;
            String file = "<UserAuthenticationFile>"
                    + user("short", "1234567", "ROLE_ANONYMOUS", "")
                    + user("bad name", "long-enough-1", "ROLE_ANONYMOUS", "")
                    + user("long", "x".repeat(Bcrypt.MAX_PASSWORD_BYTES + 1), "ROLE_ANONYMOUS", "")
                    + user("sasha", "long-enough-1", "ROLE_ADMIN", "<groupList>Both</groupList><groupListIN>Sends</groupListIN><groupListOUT>Sees</groupListOUT><note>x</note>")
                    + user("robin", Bcrypt.hash("moved-here-1"), "ROLE_ANONYMOUS", "<groupList>Both</groupList>")
                    + user("casey", "", "ROLE_ANONYMOUS", "<groupList>Both</groupList>")
                    + "</UserAuthenticationFile>";
            live.expect(200, ADMIN, "POST", "/api/users/import", file, "{\"imported\":3}");
            for (String refused : List.of("short", "bad name", "long")) {
                assertNull(users.user(refused), refused);
            }
            Directory.User sasha = users.user("sasha");
            assertTrue(sasha.admin());
            assertEquals(List.of("Both", "Sends"), sasha.inGroups());
            assertEquals(List.of("Both", "Sees"), sasha.outGroups());
            assertNotNull(users.authenticate("robin", "moved-here-1"));
            assertFalse(Bcrypt.verify("", users.user("casey").hash()), "a user without a password can sign in with none");

            String exported = users.exportUserFile();
            assertTrue(exported.contains("<groupListIN>Sends</groupListIN>") && exported.contains("<groupListOUT>Sees</groupListOUT>"), exported);
            String before = users.user("robin").hash();
            users.deleteUser("sasha");
            assertEquals(users.userCount() + 1, users.importUserFile(exported));
            assertEquals(sasha.inGroups(), users.user("sasha").inGroups());
            assertEquals(sasha.outGroups(), users.user("sasha").outGroups());
            assertEquals(before, users.user("robin").hash());
        }
    }
}
