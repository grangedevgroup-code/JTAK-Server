package org.jtak.auth;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jtak.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How failed tries are counted, and secrets that cannot be read. */
class AccountsLimitsTest {
    private static final int LIMIT = 20;
    private static final int MANY = 100_000;
    private final Accounts accounts = new Accounts(null, null);

    private void fail(String ip) {
        for (int i = 0; i < LIMIT; i++) {
            accounts.fail(ip);
        }
    }

    @Test
    void addressesOfOneNetworkCountTogether() {
        fail("192.0.2.1");
        assertTrue(accounts.blocked("192.0.2.1"));
        assertFalse(accounts.blocked("192.0.2.2"));
        for (int i = 0; i < LIMIT; i++) {
            accounts.fail("2001:db8:0:7:0:0:0:" + i);
        }
        assertTrue(accounts.blocked("2001:db8:0:7:ffff:1:2:3"));
        assertFalse(accounts.blocked("2001:db8:0:8:0:0:0:1"));
        assertFalse(accounts.blocked("not:an:address"));
    }

    @Test
    void aFloodOfAddressesFreesNobody() {
        fail("192.0.2.1");
        for (int i = 0; i <= MANY; i++) {
            accounts.fail("flood-" + i);
        }
        assertTrue(accounts.blocked("192.0.2.1"));
    }

    @Test
    void codesAreCountedPerAccount() {
        for (int i = 0; i < LIMIT; i++) {
            assertFalse(accounts.codesBlocked("ann"));
            accounts.wrongCode("Ann");
        }
        assertTrue(accounts.codesBlocked("ann"));
        assertFalse(accounts.codesBlocked("bo"));
        assertFalse(accounts.blocked("ann"));
    }

    @Test
    void aSecretThatCannotBeReadMatchesNoCode() {
        assertEquals("invalid", Accounts.totp("not base32!", 1));
        assertFalse(accounts.checkTotp("ann", "not base32!", "000000"));
        assertFalse(accounts.checkTotp("ann", null, "000000"));
        assertFalse(accounts.checkTotp("ann", "", "000000"));
        assertFalse(accounts.checkTotp("ann", "AAAA", null));
        assertEquals(List.of("MY", "MZXQ", "MZXW6", "MZXW6YQ", "MZXW6YTB"),
                List.of("f", "fo", "foo", "foob", "fooba").stream().map(t -> Accounts.base32Encode(t.getBytes(java.nio.charset.StandardCharsets.US_ASCII))).toList());
    }

    @Test
    void whatSomeoneWithoutGroupsStoresGoesToTheFallback() {
        assertEquals(List.of("Everyone"), new Identity("ann", false, Set.of(), Set.of(), "password").storageGroups("Everyone"));
        assertEquals(List.of("Out"), new Identity("ann", false, Set.of(), Set.of("Out"), "password").storageGroups("Everyone"));
    }

    @Test
    void hostsAreComparedInOneSpelling() {
        assertEquals(org.jtak.util.Hosts.comparable("::1"), org.jtak.util.Hosts.comparable(" 0:0:0:0:0:0:0:1"));
        assertEquals("tak.example.org", org.jtak.util.Hosts.comparable("TAK.example.org"));
        assertEquals("not:an:address", org.jtak.util.Hosts.comparable("not:an:address"));
    }

    @Test
    void aSignInThatWaitsTooLongForItsCodeIsForgotten() {
        String waiting = accounts.startChallenge("ann", "totp", "", "mark");
        assertEquals("ann", accounts.challenge(waiting).user);
        String late = accounts.startChallenge("bo", "totp", "", "mark", Duration.ofSeconds(-1));
        assertNull(accounts.challenge(late));
        assertNull(accounts.tryChallenge(late));
        assertNull(accounts.challenge(null));
        assertEquals("ann", accounts.tryChallenge(waiting).user);
    }

    @Test
    void nobodyAndUnknownCertificatesAreAnsweredWithNothing(@TempDir Path dir) throws Exception {
        try (Directory directory = new Directory(dir, Config::new)) {
            assertNull(directory.user(null));
            assertFalse(directory.revoke("unknown"));
            assertFalse(directory.deleteCert("unknown"));
        }
    }

    @Test
    void waitingPeopleAreOnlyForgottenWhenTheirTimeIsOver() {
        String first = accounts.startChallenge("ann", "totp", "", "mark");
        accounts.startChallenge("bo", "totp", "", "mark");
        assertEquals("ann", accounts.challenge(first).user);
        accounts.clock = () -> java.time.Instant.now().plus(Duration.ofMinutes(6));
        String late = accounts.startChallenge("cy", "totp", "", "mark");
        assertNull(accounts.challenge(first));
        assertEquals("cy", accounts.challenge(late).user);
    }

    @Test
    void anAddressMayTryAgainAfterAWhile() {
        fail("192.0.2.1");
        assertTrue(accounts.blocked("192.0.2.1"));
        accounts.clock = () -> java.time.Instant.now().plus(Duration.ofHours(2));
        assertFalse(accounts.blocked("192.0.2.1"));
        accounts.fail("192.0.2.1");
        assertFalse(accounts.blocked("192.0.2.1"), "old failures were counted again");
        for (int i = 0; i <= MANY; i++) {
            accounts.fail("flood-" + i);
        }
        accounts.clock = () -> java.time.Instant.now().plus(Duration.ofHours(4));
        for (int i = 0; i < LIMIT; i++) {
            accounts.fail("192.0.2.9");
        }
        assertTrue(accounts.blocked("192.0.2.9"));
        accounts.clock = () -> java.time.Instant.now().plus(Duration.ofHours(6));
        for (int i = 0; i <= MANY; i++) {
            accounts.fail("second-flood-" + i);
        }
        assertFalse(accounts.blocked("192.0.2.9"));
    }

    @Test
    void twoLastTriesAtOnceCountAsOne() throws Exception {
        String waiting = accounts.startChallenge("ann", "totp", "", "mark");
        Accounts.Challenge c = accounts.challenge(waiting);
        c.tries = Accounts.MAX_CODE_TRIES - 1;
        java.util.concurrent.atomic.AtomicInteger let = new java.util.concurrent.atomic.AtomicInteger();
        List<Thread> guesses;
        synchronized (c) {
            guesses = java.util.stream.Stream.generate(() -> Thread.ofPlatform().start(() -> {
                if (accounts.tryChallenge(waiting) != null) {
                    let.incrementAndGet();
                }
            })).limit(2).toList();
            org.jtak.util.Interruptible.pauseUntil(Duration.ofSeconds(10), () -> guesses.stream().allMatch(t -> t.getState() == Thread.State.BLOCKED));
        }
        for (Thread guess : guesses) {
            guess.join();
        }
        assertEquals(1, let.get());
        assertNull(accounts.tryChallenge(waiting));
    }

    @Test
    void linksAndAddressesBelongToOnePerson(@TempDir Path dir) throws Exception {
        org.jtak.store.Collection extras = new org.jtak.store.Collection(dir.resolve("extras.jsonl"));
        org.jtak.store.Collection links = new org.jtak.store.Collection(dir.resolve("links.jsonl"));
        try {
            Accounts kept = new Accounts(extras, links);
            assertTrue(kept.claimEmail("Ann", "ann@example.org"));
            assertTrue(kept.claimEmail("ann", " ann@example.org"), "an address was taken by the person who has it");
            assertFalse(kept.claimEmail("bo", "ANN@example.org"));
            assertEquals("ann", kept.userByEmail("Ann@Example.org "));
            assertNull(kept.userByEmail("nobody@example.org"));

            String old = kept.issue("reset", "ann", Duration.ofHours(1));
            String verify = kept.issue("verify", "ann", Duration.ofHours(1));
            String bo = kept.issue("reset", "bo", Duration.ofHours(1));
            String current = kept.issue("reset", "ann", Duration.ofHours(1));
            String over = kept.issue("reset", "cy", Duration.ofSeconds(-1));
            for (String none : new String[] {null, " ", "unknown", old, over}) {
                assertNull(kept.redeem("reset", none), none);
            }
            assertNull(kept.redeem("verify", current), "a reset link confirmed an address");
            assertEquals("ann", kept.redeem("reset", current));
            assertNull(kept.redeem("reset", current), "a link worked twice");
            kept.endResets("ANN");
            assertEquals("ann", kept.redeem("verify", verify));
            kept.endResets("bo");
            assertNull(kept.redeem("reset", bo));
            kept.issue("reset", "di", Duration.ofMinutes(1));
            kept.clock = () -> java.time.Instant.now().plus(Duration.ofHours(1));
            kept.issue("reset", "ed", Duration.ofMinutes(1));
            assertEquals(1, links.keys().size(), "links that ran out were kept");

            kept.update("ann", a -> {
                a.put("email", null);
                a.put("totp", "");
                a.put("recovery", List.of());
                return a;
            });
            assertNull(extras.get("ann"));
            kept.update("ann", a -> {
                a.put("recovery", List.of("code"));
                return a;
            });
            assertEquals(List.of("code"), kept.get("ann").recovery());
            kept.update("ann", a -> {
                a.put("pending", false);
                a.remove("recovery");
                return a;
            });
            assertEquals(1, extras.keys().size());
        } finally {
            extras.close();
            links.close();
        }
    }

    @Test
    void aLinkUsedTwiceAtTheSameTimeWorksOnce(@TempDir Path dir) throws Exception {
        org.jtak.store.Collection extras = new org.jtak.store.Collection(dir.resolve("extras.jsonl"));
        org.jtak.store.Collection links = new org.jtak.store.Collection(dir.resolve("links.jsonl"));
        try (java.util.concurrent.ExecutorService people = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            Accounts kept = new Accounts(extras, links);
            String token = kept.issue("reset", "ann", Duration.ofHours(1));
            java.util.concurrent.CyclicBarrier bothHaveFoundIt = new java.util.concurrent.CyclicBarrier(2);
            kept.clock = () -> {
                try {
                    bothHaveFoundIt.await(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException("the other one did not look", e);
                }
                return java.time.Instant.now();
            };
            java.util.concurrent.Callable<String> use = () -> kept.redeem("reset", token);
            int worked = 0;
            for (java.util.concurrent.Future<String> each : people.invokeAll(List.of(use, use))) {
                worked += each.get() == null ? 0 : 1;
            }
            assertEquals(1, worked);
        } finally {
            extras.close();
            links.close();
        }
    }

    @Test
    void twoChangesOfOneAccountAreBothKept(@TempDir Path dir) throws Exception {
        org.jtak.store.Collection extras = new org.jtak.store.Collection(dir.resolve("extras.jsonl"));
        org.jtak.store.Collection links = new org.jtak.store.Collection(dir.resolve("links.jsonl"));
        try {
            Accounts kept = new Accounts(extras, links);
            Thread second = new Thread(() -> kept.update("ann", now -> with(now, "twoFactor", "email")));
            kept.update("ann", now -> {
                second.start();
                long end = System.currentTimeMillis() + 10_000;
                while (second.getState() != Thread.State.BLOCKED && second.isAlive() && System.currentTimeMillis() < end) {
                    Thread.onSpinWait();
                }
                return with(now, "email", "ann@example.org");
            });
            second.join(10_000);
            assertEquals("ann@example.org email", kept.get("ann").email() + " " + kept.get("ann").twoFactor());
        } finally {
            extras.close();
            links.close();
        }
    }

    private static Map<String, Object> with(Map<String, Object> account, String field, String value) {
        account.put(field, value);
        return account;
    }
}
