package org.jtak.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Access tokens and enrollment codes that ran out. */
class TokensTest {
    private static final Duration PAST = Duration.ofSeconds(-5);
    private static final Duration LATER = Duration.ofHours(1);
    @TempDir
    Path dir;

    @Test
    void nobodyCanGuessATokenFromAnotherOne() throws Exception {
        try (Tokens tokens = new Tokens(dir)) {
            List<String> all = IntStream.range(0, 20).mapToObj(number -> tokens.create("ann", "phone", 1).token()).toList();
            assertEquals(all.size(), all.stream().map(token -> token.substring(token.length() - 12)).distinct().count(), "tokens end alike");
        }
    }

    @Test
    void usedUpEnrollmentCodesAreForgotten() throws Exception {
        try (Tokens tokens = new Tokens(dir)) {
            String old = tokens.createEnrollment("ann", PAST).token();
            assertNull(tokens.enrollmentUser(old));
            String current = tokens.createEnrollment("ann", LATER).token();
            assertEquals("ann", tokens.enrollmentUser(current));
            assertNull(tokens.userFor(current), "an enrollment code is not an access token");
            assertNull(tokens.userFor("something else"));
            assertNull(tokens.userFor(null));
            assertEquals(1, tokens.list("ann").size(), "the code that ran out is still stored");
        }
    }

    @Test
    void theLastUseIsSavedOnceInAWhile() throws Exception {
        try (Tokens tokens = new Tokens(dir)) {
            Tokens.Created made = tokens.create("ann", "script", 0);
            String id = made.info().get("id").toString();
            assertEquals("ann", tokens.userFor(made.token()));
            Object first = tokens.get(id).get("lastUsed");
            assertEquals("ann", tokens.userFor(made.token()));
            assertEquals(first, tokens.get(id).get("lastUsed"), "every use is written to the disk");
            org.jtak.store.Collection.find(dir, "tokens.jsonl").update(id, rec -> {
                rec.put("lastUsed", "2020-01-01T00:00:00Z");
                return rec;
            });
            assertEquals("ann", tokens.userFor(made.token()));
            assertTrue(tokens.get(id).get("lastUsed").toString().compareTo(first.toString()) >= 0);
        }
    }

    /** With many tokens stored, looking one up takes long enough for the other request to come in between. */
    @Test
    void aTokenDeletedWhileItIsUsedStaysDeleted() throws Exception {
        try (Tokens tokens = new Tokens(dir); java.util.concurrent.ExecutorService others = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 300; i++) {
                tokens.create("bob", "filler " + i, 0);
            }
            for (int i = 0; i < 100; i++) {
                Tokens.Created made = tokens.create("ann", "script", 0);
                String id = made.info().get("id").toString();
                java.util.concurrent.Future<?> use = others.submit(() -> tokens.userFor(made.token()));
                java.util.concurrent.Future<?> removal = others.submit(() -> tokens.delete(id));
                use.get();
                removal.get();
                assertNull(tokens.get(id), "a deleted token came back in round " + i);
            }
        }
    }

    @Test
    void expiredSignInsAreClearedOnceThereAreMany() throws Exception {
        Files.createDirectories(dir.resolve("certs"));
        try (OAuth oauth = new OAuth(dir.resolve("certs"), dir)) {
            for (int i = 0; i < 4999; i++) {
                oauth.issue("ann", "access", PAST);
            }
            assertEquals(4999, oauth.list().size());
            OAuth.Issued fresh = oauth.issue("ann", "access", LATER);
            assertEquals(1, oauth.list().size());
            assertNotNull(oauth.check(fresh.token(), "access"));
            assertNull(oauth.check(fresh.token(), "refresh"));
            assertTrue(oauth.revoke(fresh.jti()));
            assertNull(oauth.check(fresh.token(), "access"));
        }
    }

    @Test
    void oneUserCannotFillTheListOfSignIns() throws Exception {
        Files.createDirectories(dir.resolve("certs"));
        try (OAuth oauth = new OAuth(dir.resolve("certs"), dir)) {
            OAuth.Issued other = oauth.issue("bo", "access", LATER);
            OAuth.Issued first = oauth.issue("ann", "access", LATER);
            OAuth.Issued last = first;
            for (int i = 0; i < 6000; i++) {
                last = oauth.issue("ann", "access", LATER);
            }
            assertTrue(oauth.list().size() < 5000, "the list grew to " + oauth.list().size());
            assertNotNull(oauth.check(other.token(), "access"), "someone else was signed out");
            assertNotNull(oauth.check(last.token(), "access"));
            assertNull(oauth.check(first.token(), "access"));
        }
    }

    @Test
    void textsThatAreNotTokensSignNobodyIn() throws Exception {
        Files.createDirectories(dir.resolve("certs"));
        try (OAuth oauth = new OAuth(dir.resolve("certs"), dir)) {
            String token = oauth.issue("ann", "access", LATER).token();
            assertEquals("ann", oauth.check(" " + token + " ", "access").get("sub"));
            String[] parts = token.split("\\.");
            for (String wrong : new String[] {null, "", "a.b.c", parts[0] + ".e30." + parts[2], parts[0] + "." + parts[1] + ".not base64!", parts[0] + "." + parts[1]}) {
                assertNull(oauth.check(wrong, "access"), () -> wrong + " was taken as a token");
            }
            assertNull(oauth.check(token, "refresh"));
            assertNull(oauth.refresh(token), "an access token was refreshed");
            assertNull(oauth.check(oauth.issue("ann", "access", PAST).token(), "access"), "an expired token still works");
        }
    }
}
