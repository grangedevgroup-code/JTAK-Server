package org.jtak.media;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/** The values RTMP programs send in their commands, whole and damaged. */
class AmfTest {
    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    private static byte[] number(double v) {
        return ByteBuffer.allocate(8).putDouble(v).array();
    }

    @Test
    void valuesComeBackAsSent() {
        List<Object> got = Amf.decode(Amf.encode("play", 2.5, true, false, null, Amf.UNDEFINED, Map.of("app", "live", "id", 3), new Object()));
        assertEquals(java.util.Arrays.asList("play", 2.5, true, false, null), got.subList(0, 5));
        assertSame(Amf.UNDEFINED, got.get(5));
        assertEquals(Map.of("app", "live", "id", 3.0), got.get(6));
        assertEquals(null, got.get(7), "a value the format has no form for is sent as null");
    }

    @Test
    void formsOnlyOtherProgramsSendAreRead() {
        byte[] longText = join(new byte[] {12}, ByteBuffer.allocate(4).putInt(2).array(), "hi".getBytes(StandardCharsets.UTF_8));
        byte[] list = join(new byte[] {10, 0, 0, 0, 2}, Amf.encode(1, "two"));
        byte[] date = join(new byte[] {11}, number(1000), new byte[2]);
        byte[] named = join(new byte[] {8, 0, 0, 0, 1, 0, 1, 'k'}, Amf.encode(true), new byte[] {0, 0, 9});
        assertEquals(List.of("hi", List.of(1.0, "two"), 1000.0, Map.of("k", true)), Amf.decode(join(longText, list, date, named)));
    }

    @Test
    void longListsAndObjectsAreCutOff() {
        int limit = 1024;
        byte[] list = join(new byte[] {10}, ByteBuffer.allocate(4).putInt(limit + 1).array(), new byte[] {5}.clone(), new byte[limit * 9]);
        java.util.Map<String, Object> many = new java.util.HashMap<>();
        java.util.stream.IntStream.rangeClosed(0, limit).forEach(i -> many.put("k" + i, i));
        assertEquals(limit, ((Map<?, ?>) Amf.decode(Amf.encode(many)).getFirst()).size());
        assertEquals(limit, ((List<?>) Amf.decode(list).getFirst()).size());
    }

    @Test
    void readingStopsAtTheFirstDamagedValue() {
        byte[] deep = new byte[200];
        for (int i = 0; i < deep.length; i += 5) {
            deep[i] = 10;
            deep[Math.min(i + 4, deep.length - 1)] = 1;
        }
        List<byte[]> damaged = List.of(new byte[] {99}, new byte[] {0, 1}, new byte[] {2, 0, 9, 'x'}, new byte[] {1}, new byte[] {12, -1, 0, 0, 0},
                new byte[] {10, 127, 0, 0, 0}, new byte[] {10, -1, 0, 0, 0}, new byte[] {3, 0, 1, 'k'}, new byte[] {11, 0}, deep);
        for (byte[] b : damaged) {
            assertEquals(List.of("ok"), Amf.decode(join(Amf.encode("ok"), b, Amf.encode("never read"))).subList(0, 1));
            assertEquals(1, Amf.decode(join(Amf.encode("ok"), b)).size());
        }
    }
}
