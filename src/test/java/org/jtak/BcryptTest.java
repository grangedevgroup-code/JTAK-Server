package org.jtak;

import org.jtak.auth.Bcrypt;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
}
