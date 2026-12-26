package org.jtak.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class MemoryShareTest {
    private static final int MOST_PERCENT = 85;
    // A document is held within the share for requests.
    private static final List<String> PARTS_OF_ANOTHER_SHARE = List.of("ONE_DOCUMENT_PERCENT");

    private static int percent(Field share) {
        try {
            return share.getInt(null);
        } catch (IllegalAccessException e) {
            throw new AssertionError(share + " cannot be read", e);
        }
    }

    @Test
    void allSharesTogetherLeaveMemoryForTheWorkItself() {
        int all = Stream.of(MemoryShare.class.getFields())
                .filter(share -> share.getName().endsWith("_PERCENT") && !PARTS_OF_ANOTHER_SHARE.contains(share.getName()))
                .mapToInt(MemoryShareTest::percent).sum();
        assertTrue(all > 0 && all <= MOST_PERCENT, "the shares add up to " + all + " percent");
    }

    @Test
    void aShareIsAPartOfTheMemory() {
        assertEquals(20, MemoryShare.of(200, 10));
        assertEquals(MemoryShare.of(Runtime.getRuntime().maxMemory(), 5), MemoryShare.bytes(5));
    }
}
