package org.jtak.util;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Closing things that fail to close, and connections whose other side stopped reading. */
class ClosingTest {
    private static final Duration SOON = Duration.ofSeconds(3);
    private static final int STUCK_CONNECTIONS = 12;

    @Test
    void aPeerThatStoppedReadingCannotKeepItsConnection() throws Exception {
        try (TlsPair pair = new TlsPair()) {
            Thread writer = TlsPair.fill(pair.near.getOutputStream());
            assertTrue(writer.isAlive(), "the test did not fill the connection");
            assertTimeoutPreemptively(SOON, () -> Closing.quietly(pair.near));
            assertTrue(pair.near.isClosed());
            assertTrue(writer.join(SOON), "a write to the closed connection still waits");
        }
    }

    @Test
    void manyOfThemEndTogether() throws Exception {
        List<TlsPair> pairs = new ArrayList<>();
        try {
            for (int i = 0; i < STUCK_CONNECTIONS; i++) {
                pairs.add(new TlsPair());
            }
            Closing.all(pairs, pair -> Interruptible.finished(() -> TlsPair.fill(outputOf(pair))));
            assertTimeoutPreemptively(SOON, () -> Closing.all(pairs, pair -> Closing.quietly(pair.near)));
            assertTrue(pairs.stream().allMatch(pair -> pair.near.isClosed()));
        } finally {
            Closing.all(pairs, Closing::quietly);
        }
    }

    private static OutputStream outputOf(TlsPair pair) {
        try {
            return pair.near.getOutputStream();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aPeerThatReadsIsToldTheConnectionEnds() throws Exception {
        try (TlsPair pair = new TlsPair()) {
            pair.near.getOutputStream().write(new byte[100]);
            Closing.quietly(pair.near);
            assertTrue(pair.endsInOrder(), "the last bytes were lost");
        }
    }

    @Test
    void anInterruptedThreadStillClosesAndStaysInterrupted() throws Exception {
        try (TlsPair pair = new TlsPair()) {
            Thread.currentThread().interrupt();
            Closing.quietly(pair.near);
            assertTrue(Thread.interrupted());
            assertTrue(pair.near.isClosed());
        }
    }

    @Test
    void aFailureIsLoggedByHowMuchItMatters() {
        AutoCloseable broken = () -> {
            throw new IOException("no space left");
        };
        int[] closed = new int[1];
        try (KeptLog kept = new KeptLog(Closing.class)) {
            Closing.quietly(null);
            Closing.quietly(() -> closed[0]++);
            Closing.orWarn(() -> closed[0]++, "not lost");
            Closing.quietly(broken);
            Closing.orWarn(broken, "could not save the notes");
            assertEquals(2, closed[0]);
            assertEquals(List.of("FINE could not close a connection no space left", "WARNING could not save the notes no space left"), kept.lines);
        }
    }
}
