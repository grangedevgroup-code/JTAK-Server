package org.jtak.core;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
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

    @Test
    void theRateIsMeasuredFromTheFirstEventToTheLast() throws Exception {
        event("a", 1, 1, later());
        assertFalse(stats.json("feed").containsKey("dataFeedMsgAvgRatePerSec"));
        Thread.sleep(20);
        event("b", 1, 1, later());
        double rate = (Double) stats.json("feed").get("dataFeedMsgAvgRatePerSec");
        assertTrue(rate > 0 && rate <= 100, rate + " events a second");
        assertEquals(rate * EVENT_BYTES, (Double) stats.json("feed").get("dataFeedMsgAvgBytesPerSec"), 0.001);
    }

    @Test
    void aFullFeedOfCurrentEventsTakesNoNewOnes() {
        for (int i = 0; i < Inputs.SYNC_LIMIT; i++) {
            event("current-" + i, 1, 1, later());
        }
        event("one-too-many", 1, 1, later());
        event("current-1", 2, 2, later());
        assertEquals(Inputs.SYNC_LIMIT, stats.cached().size());
        assertTrue(stats.cached().stream().noneMatch(m -> m.event.uid.equals("one-too-many")));
        assertTrue(stats.cached().stream().anyMatch(m -> m.event.uid.equals("current-1") && m.event.lat == 2));
    }

    @Test
    void aFeedThatIsNotSyncedKeepsNoEvents() {
        stats.record(new Message(CotEvent.create("a", "a-f-G", 60), null, Set.of()), EVENT_BYTES, false);
        assertEquals(1L, stats.json("feed").get("dataFeedMsgCount"));
        assertEquals(List.of(), List.copyOf(stats.cached()));
    }

    @Test
    void placesOnTheEquatorAndAtGreenwichCount() {
        event("a", 0, 5, later());
        event("b", 6, 0, later());
        assertEquals(Map.of("minLat", 0.0, "maxLat", 6.0, "minLon", 0.0, "maxLon", 5.0), stats.json("feed").get("bbox"));
    }

    @Test
    void eventsAreKeptForAnHourAndTypesUpToALimit() {
        Instant start = Instant.now();
        stats.clock = java.time.InstantSource.fixed(start);
        event("a", 1, 1, start.plus(Duration.ofDays(1)));
        stats.clock = java.time.InstantSource.fixed(start.plus(Duration.ofHours(1)));
        assertEquals(1, stats.cached().size());
        stats.clock = java.time.InstantSource.fixed(start.plus(Duration.ofHours(1)).plusMillis(1));
        assertEquals(0, stats.cached().size());
        for (int i = 0; i <= Inputs.MAX_TYPES; i++) {
            stats.record(new Message(CotEvent.create("t", "a-f-" + i, 60), null, Set.of()), EVENT_BYTES, false);
        }
        assertEquals(Inputs.MAX_TYPES, ((List<?>) stats.json("feed").get("dataFeedCotTypes")).size());
    }
}
