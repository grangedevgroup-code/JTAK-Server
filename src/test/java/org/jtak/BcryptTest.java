package org.jtak;

import org.jtak.auth.Bcrypt;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BcryptTest {
    @Test
    void matchesReferenceVectors() {
        assertEquals("$2a$05$CCCCCCCCCCCCCCCCCCCCC.E5YPO9kmyuRGyh0XouQYb4YMJKvyOeW",
                Bcrypt.hash("U*U", "$2a$05$CCCCCCCCCCCCCCCCCCCCC."));
        assertEquals("$2a$10$abcdefghijklmnopqrstuuQCvNdvElRwDAD0.1CRZE4Uzcq6gBt2W",
                Bcrypt.hash("atakatak", "$2a$10$abcdefghijklmnopqrstuu"));
        assertEquals("$2b$06$DCq7YPn5Rq63x1Lad4cll.TV4S6ytwfsfvkgY8jIucDrjc8deX1s.",
                Bcrypt.hash("", "$2b$06$DCq7YPn5Rq63x1Lad4cll."));
    }

    @Test
    void verifiesOnlyTheRightPassword() {
        String h = Bcrypt.hash("secret pass", 4);
        assertTrue(Bcrypt.verify("secret pass", h));
        assertFalse(Bcrypt.verify("secret pas", h));
        assertFalse(Bcrypt.verify("x", "plain"));
    }

    @Test
    void settingsThatAreNotBcryptAreRefused() {
        String salt = "CCCCCCCCCCCCCCCCCCCCC.";
        for (String[] bad : new String[][] {{"short", "not a bcrypt hash"}, {"$1a$05$" + salt, "not a bcrypt hash"}, {"$2a-05$" + salt, "not a bcrypt hash"},
            {"-2a$05$" + salt, "not a bcrypt hash"}, {"$2a$05-" + salt, "not a bcrypt hash"},
            {"$2x$05$" + salt, "unsupported bcrypt version"}, {"$2a$03$" + salt, "bcrypt cost out of range"}, {"$2a$99$" + salt, "bcrypt cost out of range"},
            {"$2a$05$CCCCCCCCCCCCCCCCCCCC!.", "bad bcrypt character"}, {"$2a$05$CCCCCCCCCCCCCCCCCCCC\u00e9.", "bad bcrypt character"}}) {
            assertEquals(bad[1], assertThrows(IllegalArgumentException.class, () -> Bcrypt.hash("x", bad[0])).getMessage(), bad[0]);
        }
        assertFalse(Bcrypt.verify("x", "$2a$05$" + salt + "!".repeat(31)));
        assertFalse(Bcrypt.verify("x", "$2x$05$" + salt + "C".repeat(31)));
        String hash = Bcrypt.hash("x", 4);
        assertTrue(Bcrypt.isHash(hash));
        for (String other : new String[] {null, hash + "C", "$1" + hash.substring(2), hash.substring(0, 3) + "-" + hash.substring(4), hash.substring(0, 6) + "-" + hash.substring(7)}) {
            assertFalse(Bcrypt.isHash(other) || Bcrypt.verify("x", other), other);
        }
        assertEquals("$2y$05$", Bcrypt.hash("x", "$2y$05$" + salt).substring(0, 7));
    }

    @Test
    void onlyTheFirst72BytesOfAPasswordCount() {
        String h = Bcrypt.hash("a".repeat(72) + "b", 4);
        assertTrue(Bcrypt.verify("a".repeat(72) + "c", h));
        assertFalse(Bcrypt.verify("a".repeat(71), h));
    }
}
