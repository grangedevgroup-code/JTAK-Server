package org.jtak.core;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.jtak.cot.CotEvent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a data feed remembers about the events that came through it. */
class FeedStatsTest {
    private static final int EVENT_BYTES = 100;
    private final Inputs.Stats stats = new Inputs.Stats();

    private void event(String uid, double lat, double lon, Instant stale) {
        CotEvent e = CotEvent.create(uid, "a-f-G", 60);
        e.lat = lat;
        e.lon = lon;
        e.stale = stale;
        stats.record(new Message(e, null, Set.of()), EVENT_BYTES, true);
    }

    private static Instant later() {
        return Instant.now().plus(Duration.ofHours(1));
    }

    @Test
    void theAreaCoversOnlyEventsWithAPosition() {
        event("chat", 0, 0, later());
        event("a", 47, -122, later());
        event("b", 48, -123, later());
        event("chat", 0, 0, later());
        assertEquals(Map.of("minLat", 47.0, "maxLat", 48.0, "minLon", -123.0, "maxLon", -122.0), stats.json("feed").get("bbox"));
        assertEquals(4L, stats.json("feed").get("dataFeedMsgCount"));
        assertEquals(4L * EVENT_BYTES, stats.json("feed").get("dataFeedBytes"));
    }

    @Test
    void anUnusedFeedHasNoTimesOrArea() {
        Map<String, Object> none = stats.json("feed");
        assertFalse(none.containsKey("bbox") || none.containsKey("dataFeedMsgMillis"));
    }

    @Test
    void onlyEventsThatAreStillGoodAreSentToNewDevices() {
        event("old", 1, 1, Instant.now().minusSeconds(1));
        event("new", 1, 1, later());
        assertEquals("new", stats.cached().getFirst().event.uid);
        assertEquals(1, stats.cached().size());
    }

    @Test
    void aFullFeedMakesRoomByDroppingOldEvents() {
        for (int i = 0; i < Inputs.SYNC_LIMIT; i++) {
            event("old-" + i, 1, 1, Instant.now().minusSeconds(1));
        }
        event("new", 1, 1, later());
        assertEquals(1, stats.cached().size());
        for (int i = 0; i < Inputs.SYNC_LIMIT; i++) {
            event("next-" + i, 1, 1, later());
        }
        assertEquals(Inputs.SYNC_LIMIT, stats.cached().size());
        assertTrue(stats.cached().stream().anyMatch(m -> m.event.uid.equals("new")), "an event that is still good was dropped for a newer one");
    }
}
