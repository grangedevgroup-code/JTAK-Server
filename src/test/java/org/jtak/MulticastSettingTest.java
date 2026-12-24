package org.jtak;

import org.junit.jupiter.api.Test;

/** A multicast setting that cannot work must not keep the server from starting. */
class MulticastSettingTest {
    @Test
    void theServerStartsWithoutAnUnusableGroup() throws Exception {
        try (LiveServer live = new LiveServer(c -> {
            c.multicastEnabled = true;
            c.multicastGroup = "10.1.2.3";
        })) {
            live.get(LiveServer.ADMIN, "/api/me", LiveServer.ADMIN);
        }
    }
}
