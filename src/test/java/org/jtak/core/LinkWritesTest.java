package org.jtak.core;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import org.jtak.Server;
import org.jtak.auth.Identity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Links to other servers whose connection fails while it is written to. */
class LinkWritesTest {
    @Test
    @Timeout(30)
    void aLinkThatCannotBeWrittenToIsClosed(@TempDir Path dir) throws Exception {
        try (Server server = new Server(dir, "test")) {
            Client link = new Client("link", "tls://10.0.0.9:8089", Identity.anonymous("Blue"), Client.NOWHERE, 1);
            OutputStream broken = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    throw new IOException("the cable is out");
                }
            };
            assertFalse(link.isClosed());
            new Links(server).keepAlive(link, broken, new Object(), true);
            assertTrue(link.isClosed(), "the link stayed open");
            java.io.ByteArrayOutputStream after = new java.io.ByteArrayOutputStream();
            new Links(server).keepAlive(link, after, new Object(), true);
            assertEquals(0, after.size(), "a closed link was written to");
        }
    }
}
