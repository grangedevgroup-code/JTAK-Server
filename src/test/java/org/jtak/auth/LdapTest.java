package org.jtak.auth;

import org.jtak.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LdapTest {
    private static final String PASSWORD = DirectoryServer.PASSWORD;

    @TempDir
    private Path dir;
    private final Config config = new Config();
    private DirectoryServer server;
    private Ldap ldap;

    @BeforeEach
    void start() throws IOException {
        server = new DirectoryServer();
        server.add("alice", "cn=TAK_Red,ou=g,dc=example,dc=org", "cn=Mail,ou=g,dc=example,dc=org", "ou=NoName,dc=example,dc=org", "broken");
        server.add("boss", "cn=TAK_ROLE_ADMIN,dc=example,dc=org");
        server.add("plain");
        config.ldapUrls = List.of("ldap://127.0.0.1:" + server.port());
        config.ldapBindDn = DirectoryServer.SERVICE;
        config.ldapBindPassword = PASSWORD;
        config.ldapUserBase = "dc=example,dc=org";
        config.ldapGroupPrefix = "TAK_";
        config.defaultGroups = List.of("Everyone");
        ldap = new Ldap(() -> config);
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
    }

    @Test
    void peopleSignInWithTheirDirectoryPasswordAndGroups() {
        Identity alice = ldap.authenticate("alice", PASSWORD);
        assertEquals(Set.of("Red"), alice.inGroups());
        assertFalse(alice.admin());
        assertEquals("ldap", alice.via());
        assertTrue(ldap.authenticate("boss", PASSWORD).admin());
        assertEquals(Set.of("Everyone"), ldap.authenticate("plain", PASSWORD).inGroups());
        assertNull(ldap.authenticate("alice", "wrong"));
        assertNull(ldap.authenticate("nobody", PASSWORD));
        assertTrue(ldap.enabled());
        config.ldapUserBase = "";
        assertFalse(ldap.enabled(), "a directory without a place to look for people was used");
        config.ldapUserBase = "dc=example,dc=org";
        config.ldapGroupPrefix = "";
        assertEquals(Set.of("TAK_Red", "Mail"), ldap.authenticate("alice", PASSWORD).inGroups());
    }

    @Test
    void namesCannotChangeTheSearch() {
        for (String name : List.of("*", "al*", "alice)(uid=*", "(alice)", "a\\6cice", "alice\0")) {
            assertNull(ldap.authenticate(name, PASSWORD), name + " signed in");
        }
        assertEquals("\\2a\\28\\29\\5c\\00", Ldap.filterEscape("*()\\\0"));
        server.twins = true;
        assertNull(ldap.authenticate("alice", PASSWORD), "two matching accounts were taken for one");
    }

    @Test
    void referralsFromActiveDirectoryAreSkipped() {
        server.referral = true;
        assertNotNull(ldap.authenticate("alice", PASSWORD));
        assertNull(ldap.lookup("nobody"));
        assertEquals("", ldap.problem());
    }

    @Test
    void lookupsAreRememberedWhileTheDirectoryIsDown() throws Exception {
        assertEquals("certificate", ldap.lookup("alice").via());
        int asked = server.searches.get();
        assertNotNull(ldap.lookup("ALICE"));
        assertEquals(asked, server.searches.get(), "the answer was not remembered");
        assertNull(ldap.lookup(""));
        server.close();
        assertNotNull(ldap.lookup("alice"));
        assertThrows(Ldap.UnavailableException.class, () -> ldap.lookup("boss"));
        assertNull(ldap.authenticate("alice", PASSWORD));
        assertFalse(ldap.problem().isEmpty());
        ldap.forget();
        assertThrows(Ldap.UnavailableException.class, () -> ldap.lookup("alice"));
        config.ldapUrls = List.of();
        assertNull(ldap.lookup("alice"));
        assertNull(ldap.authenticate("alice", PASSWORD));
    }

    @Test
    void aWrongServiceAccountIsReported() {
        config.ldapBindPassword = "wrong";
        assertTrue(ldap.problem().contains("49"), ldap.problem());
        assertNull(ldap.authenticate("alice", PASSWORD));
    }

    @Test
    void theUserDirectoryAsksLdapSafely() throws Exception {
        try (Directory users = new Directory(dir, () -> config)) {
            users.putUser("plain", "Local-pass-2026", false, List.of("Local"), List.of("Local"));
            assertEquals(Set.of("Local"), users.authenticate("plain", "Local-pass-2026").inGroups());
            assertNull(users.authenticate("plain", PASSWORD), "a local account was opened with the directory password");
            assertNotNull(users.authenticate("alice", PASSWORD));
            server.anonymousBinds = true;
            assertNull(users.authenticate("alice", ""), "an empty password signed in");
            assertTrue(users.isTaken("alice"));
            assertFalse(users.isTaken("nobody"));
            assertEquals(Set.of("Red"), users.signedIn("alice", "session").inGroups());
            server.remove("alice");
            ldap.forget();
            users.ldap().forget();
            assertNull(users.signedIn("alice", "session"), "a removed account stayed signed in");
            server.close();
            assertTrue(users.isTaken("somebody"), "an unknown name was free while the directory was down");
            assertNull(users.signedIn("somebody", "session"));
        }
    }

    @Test
    void theLastAnswerIsKeptWhileTheDirectoryIsDown() throws Exception {
        Ldap few = new Ldap(() -> config, java.time.Duration.ZERO, 2);
        assertEquals(Set.of("Red"), few.lookup("alice").inGroups());
        server.close();
        assertEquals(Set.of("Red"), few.lookup("ALICE").inGroups());
        assertThrows(Ldap.UnavailableException.class, () -> few.lookup("boss"));
    }

    @Test
    void onlySoManyAnswersAreRemembered() throws Exception {
        Ldap few = new Ldap(() -> config, java.time.Duration.ZERO, 2);
        for (String name : new String[] {"alice", "boss", "plain"}) {
            few.lookup(name);
        }
        server.close();
        assertThrows(Ldap.UnavailableException.class, () -> few.lookup("alice"), "more answers were kept than allowed");
        assertEquals(Set.of("Everyone"), few.lookup("plain").inGroups());
    }
}
