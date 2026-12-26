package org.jtak.core;

import java.util.List;
import java.util.Set;
import org.jtak.auth.Identity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReadersTest {
    @Test
    void onlyTheOnesNamedMayRead() {
        Identity ann = new Identity("Ann", false, Set.of("Blue"), Set.of("Blue"), "password");
        assertTrue(Readers.include(List.of(Readers.account(ann)), ann));
        assertTrue(Readers.include(List.of(Readers.device(ann.webUid())), ann), "a chat to someone's web address was hidden from them");
        assertFalse(Readers.include(List.of("account:bob", Readers.device("PHONE-1")), ann));
        assertFalse(Readers.include(List.of("", Readers.device(Identity.anonymous("Blue").webUid())), Identity.anonymous("Blue")), "someone not signed in read a direct message");
        assertEquals(List.of("", "", "account:ann"), List.of(Readers.account(null), Readers.account(Identity.anonymous("Blue")), Readers.account(ann)));
        assertEquals("", Readers.device(""));
    }
}
