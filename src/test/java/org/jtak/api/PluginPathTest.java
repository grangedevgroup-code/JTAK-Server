package org.jtak.api;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Addresses passed on to a plugin cannot climb out of its public folder. */
class PluginPathTest {
    @ParameterizedTest
    @ValueSource(strings = {"public/../admin", "public/%2e%2e/admin", "public/%252e%252e/admin", "public%2f..%2fadmin", "public/..%5cadmin", "./admin"})
    void dotFoldersAreFound(String path) {
        assertTrue(PluginRoutes.leavesFolder(path), path);
    }

    @ParameterizedTest
    @ValueSource(strings = {"public/app.js", "public/a..b.js", "public/50%25.html", "public/.well-known/x", ""})
    void ordinaryAddressesPass(String path) {
        assertFalse(PluginRoutes.leavesFolder(path), path);
    }
}
