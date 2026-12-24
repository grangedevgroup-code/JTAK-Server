package org.jtak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class MeshTextTest {
    @Test
    void textIsCutBetweenCharacters() {
        assertEquals("abc", MeshBridge.fit("abc", 3));
        assertEquals("a", MeshBridge.fit("aé", 2));
        assertEquals("日", MeshBridge.fit("日本", 5));
        assertEquals("x", MeshBridge.fit("x😀", 4));
        assertEquals("", MeshBridge.fit("日本", 0));
    }
}
