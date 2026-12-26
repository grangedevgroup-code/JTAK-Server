package org.jtak.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;

import org.jtak.Config;
import org.jtak.pki.CertAuthority;
import org.jtak.store.Collection;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** The rules for accounts, groups and certificates, without a server around them. */
@Timeout(60)
class DirectoryTest {
    private static final String NAME = "sasha";
    private static final String PASSWORD = "Sasha-pass-2026";
    private static final int CONNECTIONS_AT_ONCE = 8;

    @TempDir
    private Path dir;
    private final Config config = new Config();
    private Directory directory;

    @BeforeEach
    void open() throws Exception {
        config.defaultGroups = List.of("Standard");
        directory = new Directory(dir, () -> config);
    }

    @AfterEach
    void close() throws Exception {
        directory.close();
    }

    @Test
    void namesOfPeopleAndGroups() {
        for (String bad : Arrays.asList(null, "", "a b", "a/b", "x".repeat(65))) {
            assertFalse(Directory.validName(bad), bad);
        }
        for (String bad : Arrays.asList(null, "", "  ", "a\nb", "x".repeat(5000))) {
            assertFalse(Directory.validGroup(bad), bad);
            directory.ensureGroup(bad);
        }
        assertNull(directory.user(null));
        assertNull(directory.change(null, u -> u));
        assertThrows(IllegalArgumentException.class, () -> directory.putGroup(" ", "empty"));
        List<String> before = directory.groupNames();
        directory.putGroup("Rescue", "first");
        Object created = directory.group("Rescue").get("created");
        directory.putGroup("Rescue", "second");
        assertEquals(List.of("second", created), List.of(directory.group("Rescue").get("description"), directory.group("Rescue").get("created")));
        assertEquals(before.size() + 1, directory.groupNames().size());
    }

    @Test
    void aNewUserWithoutUsableGroupsGetsTheStandardOnes() {
        assertThrows(IllegalArgumentException.class, () -> directory.putUser(NAME, "", false, List.of(), List.of()));
        assertThrows(IllegalArgumentException.class, () -> directory.putUser(NAME, null, false, List.of(), List.of()));
        assertEquals(List.of("Standard"), directory.putUser(NAME, PASSWORD, false, null, List.of(" ")).inGroups());
        Directory.User sees = directory.putUser("sees", PASSWORD, false, List.of(), List.of("Blue"));
        assertEquals(List.of(List.of(), List.of("Blue")), List.of(sees.inGroups(), sees.outGroups()));
        Directory.User sends = directory.putUser("sends", PASSWORD, false, List.of("Blue"), List.of());
        assertEquals(List.of(List.of("Blue"), List.of()), List.of(sends.inGroups(), sends.outGroups()));
        List<String> told = new ArrayList<>();
        directory.onUserChanged(told::add);
        assertTrue(directory.deleteGroup("Blue"));
        assertEquals(Set.of("sees", "sends"), Set.copyOf(told), "open connections of the members keep the group");
        assertEquals(List.of(List.of(), List.of()), List.of(directory.user("sees").outGroups(), directory.user("sends").inGroups()));
        assertFalse(directory.deleteGroup("Blue"));
    }

    @Test
    void importingAKnownUserWithoutAPasswordKeepsTheirs() {
        directory.putUser(NAME, PASSWORD, false, List.of("Blue"), List.of("Blue"));
        assertEquals(1, directory.importUserFile("<a><User identifier=\"sasha\" role=\"ROLE_ADMIN\"><groupList>Red</groupList></User></a>"));
        assertTrue(directory.user(NAME).admin());
        assertEquals(List.of("Red"), directory.user(NAME).inGroups());
        assertNotNull(directory.authenticate(NAME, PASSWORD));
    }

    @Test
    void incompleteSignInsAreRefused() {
        directory.putUser(NAME, PASSWORD, false, List.of("Blue"), List.of("Blue"));
        for (String[] each : new String[][] {{null, PASSWORD}, {NAME, null}, {"", PASSWORD}, {NAME, ""}, {"x".repeat(5000), PASSWORD}, {NAME, "wrong"}}) {
            assertNull(directory.authenticate(each[0], each[1]));
        }
        assertEquals(NAME, directory.authenticate("SASHA", PASSWORD).name());
    }

    // Runs a change while the password of the account is being checked, and returns who was signed in.
    private Identity signInDuring(Runnable change) throws Exception {
        directory.putUser(NAME, PASSWORD, false, List.of("Blue"), List.of("Blue"));
        directory.setDisabled(NAME, false);
        FutureTask<Identity> signIn = new FutureTask<>(() -> directory.authenticate(NAME, PASSWORD));
        Thread checking = new Thread(signIn);
        checking.start();
        while (!signIn.isDone() && Arrays.stream(checking.getStackTrace()).noneMatch(s -> s.getClassName().equals(Bcrypt.class.getName()))) {
            Thread.onSpinWait();
        }
        change.run();
        return signIn.get();
    }

    @Test
    void anAccountThatChangesDuringTheCheckIsNotLetIn() throws Exception {
        String other = Bcrypt.hash("Other-pass-2026");
        assertNull(signInDuring(() -> directory.deleteUser(NAME)), "a deleted account");
        assertNull(signInDuring(() -> directory.setDisabled(NAME, true)), "a disabled account");
        assertNull(signInDuring(() -> directory.setPassword(NAME, other)), "an old password");
        directory.deleteUser(NAME);
        assertNotNull(signInDuring(() -> { }));
    }

    @Test
    void onlyGroupsSomeoneHasAreSwitchedOff() {
        directory.putUser(NAME, PASSWORD, false, List.of("Blue"), List.of("Blue"));
        directory.setActive(NAME, Map.of("Blue|IN", false, "Red|OUT", false, "|IN", false, "Blue", false));
        Identity now = directory.identity(directory.user(NAME), "password");
        assertEquals(List.of(Set.of(), Set.of("Blue"), Set.of("Blue|IN")), List.of(now.inGroups(), now.outGroups(), now.switchedOff()));
        assertNull(directory.effective(null));
    }

    @Test
    void changesOfAnotherNodeReachTheRightListeners() {
        List<String> heard = new ArrayList<>();
        directory.onUserChanged(n -> heard.add("user " + n));
        directory.onOutsideUserSwitched(n -> heard.add("outside " + n));
        directory.onPasswordChanged(n -> heard.add("password " + n));
        directory.onCertificateRevoked(n -> heard.add("revoked " + n));
        directory.putUser("Sasha", PASSWORD, false, List.of("Blue"), List.of("Blue"));
        heard.clear();
        directory.changedElsewhere("inactive-groups.jsonl", NAME, null);
        directory.changedElsewhere("inactive-groups.jsonl", "visitor", null);
        directory.changedElsewhere("users.jsonl", "never-here", null);
        directory.changedElsewhere("users.jsonl", NAME, Json.map("name", "Sasha", "hash", "older"));
        directory.changedElsewhere("users.jsonl", "leaver", Json.map("name", "Leaver", "hash", "x"));
        directory.changedElsewhere("certificates.jsonl", "12ab", null);
        directory.changedElsewhere("groups.jsonl", "Blue", null);
        assertEquals(List.of("user sasha", "outside visitor", "user never-here", "user Sasha", "password Sasha", "user Leaver"), heard);
    }

    @Test
    void certificatesWithoutARecord() throws Exception {
        CertAuthority authority = CertAuthority.loadOrCreate(dir.resolve("ca"), "Org", "Unit", 2048);
        X509Certificate cert = authority.issueClient(NAME, Duration.ofDays(1)).cert();
        String serial = cert.getSerialNumber().toString(16);
        assertFalse(directory.issued(cert));
        assertFalse(directory.isRevoked(cert));
        assertFalse(directory.revoke(serial));
        assertFalse(directory.deleteCert(serial));
        assertEquals("", directory.certificateUser(serial));
        directory.markPasswordOnly(cert);
        List<String> ended = new ArrayList<>();
        directory.onCertificateRevoked(ended::add);
        directory.recordCert(cert, NAME, "", "test");
        assertTrue(directory.issued(cert));
        directory.changedElsewhere("certificates.jsonl", serial, null);
        assertEquals(List.of(), ended, "a certificate that is still valid was ended");
        Collection.find(dir, "certificates.jsonl").update(serial, rec -> {
            rec.put("fingerprint", "00ff");
            return rec;
        });
        assertFalse(directory.issued(cert), "another certificate with the same number counts as this one");
        assertEquals("unknown", directory.identityFor(authority.issueClient("", Duration.ofDays(1)).cert()).name());
        directory.putUser(NAME, PASSWORD, true, List.of("Blue"), List.of("Blue"));
        assertTrue(directory.certificateIdentity(directory.user(NAME), "no such serial").admin());

        CountDownLatch together = new CountDownLatch(CONNECTIONS_AT_ONCE);
        List<FutureTask<Identity>> connections = new ArrayList<>();
        X509Certificate shared = authority.issueClient("visitor", Duration.ofDays(1)).cert();
        for (int i = 0; i < CONNECTIONS_AT_ONCE; i++) {
            FutureTask<Identity> connection = new FutureTask<>(() -> {
                together.countDown();
                together.await();
                return directory.identityFor(shared);
            });
            connections.add(connection);
            Thread.ofPlatform().start(connection);
        }
        for (FutureTask<Identity> connection : connections) {
            assertEquals(Set.of("Standard"), connection.get().inGroups());
        }
        assertEquals(1, directory.certificates().stream().filter(c -> "visitor".equals(c.get("user"))).count());
        assertEquals(1, directory.revokeAll("VISITOR"));
        assertNull(directory.identityFor(shared));
    }

    @Test
    void aBlockedAccountKeepsNoRightsThroughItsCertificate() {
        directory.putUser(NAME, PASSWORD, false, List.of("Blue"), List.of("Blue"));
        Identity connected = directory.certificateIdentity(directory.user(NAME), "ab");
        assertEquals(connected, directory.refreshed(connected, "ab"));
        directory.setDisabled(NAME, true);
        assertNull(directory.refreshed(connected, "ab"));
        assertNull(directory.refreshed(connected, ""));
    }

    /** The record that another connection wrote a moment earlier stays as it is. */
    @Test
    void aCertificateFoundTwiceAtOnceIsListedOnce() throws Exception {
        CertAuthority authority = CertAuthority.loadOrCreate(dir.resolve("ca"), "Org", "Unit", 2048);
        X509Certificate cert = authority.issueClient("visitor", Duration.ofDays(1)).cert();
        directory.usesSecondStep = name -> {
            directory.recordCert(cert, name, "D-1", "other connection");
            return false;
        };
        assertNotNull(directory.identityFor(cert));
        assertEquals(List.of("other connection"), directory.certificates().stream().map(record -> record.get("how")).toList());
    }
}
