package org.jtak;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;

class MainTest {
    @Test
    void loggingSetupKeepsStandardErrorOpen() throws Exception {
        PrintStream saved = System.err;
        AtomicBoolean closed = new AtomicBoolean();
        PrintStream err = new PrintStream(new ByteArrayOutputStream() {
            @Override
            public void close() {
                closed.set(true);
            }
        }, true);
        System.setErr(err);
        try {
            Main.setupLogging(null);
        } finally {
            System.setErr(saved);
        }
        assertFalse(closed.get(), "setting up logging closed standard error");
    }
}
