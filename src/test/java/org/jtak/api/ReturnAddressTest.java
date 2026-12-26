package org.jtak.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Where a browser may be sent after someone signs in. */
class ReturnAddressTest {
    @Test
    void onlyPagesOfThisServerAreReturnedTo() {
        for (String good : new String[] {"/", "/map?at=1,2", "/" + "a".repeat(500)}) {
            assertEquals(good, AuthVideoRoutes.localPath(good));
        }
        for (String bad : new String[] {null, "", "map", "https://example.org/", "//example.org/", "/\\example.org/", "/a\nb", "/" + "a".repeat(5000)}) {
            assertEquals("/", AuthVideoRoutes.localPath(bad));
        }
    }
}
