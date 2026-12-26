package org.jtak.media;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Live streams by path, the readers of each one and the metadata they carry. */
class RegistryTest {
    private static final int DATA_TRACK = 1;
    private final Registry registry = new Registry();

    private static Sdp.Description description(String... codecs) {
        Sdp.Description d = new Sdp.Description();
        for (String codec : codecs) {
            Sdp.Track t = new Sdp.Track();
            t.codec = codec;
            d.tracks.add(t);
        }
        return d;
    }

    private static Packet packet(int track, boolean marker, byte... payload) {
        return new Packet(track, false, Rtp.marshal(new Rtp.Header(marker, 96, 1, 1, 1), payload));
    }

    @Test
    void aPathHoldsOneStreamAtATime() {
        registry.maxStreams = 2;
        Registry.Stream first = registry.publish("/a/", description("H264"), "", "test");
        assertThrows(IllegalStateException.class, () -> registry.publish("a", description(), "", "test"));
        assertThrows(IllegalArgumentException.class, () -> registry.publish("a b", description(), "", "test"));
        registry.publish("b", null, "", "test");
        assertThrows(IllegalStateException.class, () -> registry.publish("c", description(), "", "test"));
        registry.unpublish(first);
        Registry.Stream second = registry.publish("a", description("H264"), "", "test");
        registry.unpublish(first);
        assertEquals(second, registry.get("a"), "ending the old stream removed the new one");
        for (String path : List.of("../a", "b/../a", "./a", "b//a", "a/..")) {
            assertNull(registry.get(path), path);
        }
        assertNull(registry.get(null));
        registry.closeAll();
        assertEquals(List.of(), registry.list());
        assertTrue(second.isClosed());
    }

    @Test
    void aSlowReaderMissesPacketsAndTheStreamGoesOn() {
        Registry.Stream s = registry.publish("a", description("H264"), "", "test");
        Registry.Subscriber slow = s.subscribe(1);
        Registry.Subscriber fast = s.subscribe(5);
        for (int i = 0; i < 3; i++) {
            s.write(packet(0, true, (byte) i));
        }
        assertEquals(List.of(1, 3), List.of(slow.waiting(), fast.waiting()));
        assertEquals(2, slow.dropped.get());
        s.unsubscribe(slow);
        assertEquals(1, s.readers());
        registry.unpublish(s);
        assertTrue(fast.isDone());
        assertNull(s.subscribe(1), "a stream that ended takes no readers");
    }

    @Test
    void metadataIsJoinedFromItsPackets() {
        List<byte[]> seen = new ArrayList<>();
        registry.onMetadata = (stream, data) -> seen.add(data);
        Registry.Stream s = registry.publish("drone", description("H264", "smpte336m"), "", "test");
        s.write(packet(0, true, (byte) 9));
        s.write(new Packet(DATA_TRACK, false, new byte[3]));
        s.write(new Packet(DATA_TRACK, true, new byte[40]));
        s.write(packet(DATA_TRACK, true));
        assertEquals(0, seen.size());
        s.write(packet(DATA_TRACK, false, (byte) 1));
        s.write(packet(DATA_TRACK, true, (byte) 2));
        assertArrayEquals(new byte[] {1, 2}, seen.getFirst());
        for (int i = 0; seen.size() < 2; i++) {
            assertTrue(i < 100, "metadata without an end is kept forever");
            s.write(packet(DATA_TRACK, false, new byte[1000]));
        }
    }
}
