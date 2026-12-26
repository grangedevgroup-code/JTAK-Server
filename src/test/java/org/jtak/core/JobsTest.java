package org.jtak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jtak.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Repeated background work, and the measurements it takes. */
class JobsTest {
    private final Jobs jobs = new Jobs();

    private Map<String, Object> state(String id) {
        return jobs.views().stream().filter(j -> id.equals(j.get("id"))).findFirst().orElseThrow();
    }

    @Test
    void aJobThatFailsSaysWhyAndRunsAgain() {
        AtomicInteger runs = new AtomicInteger();
        jobs.register("copy", "Copy", "hourly", () -> {
            if (runs.incrementAndGet() == 1) {
                throw new IOException("the disk is full");
            }
        });
        jobs.run("copy");
        assertTrue(state("copy").toString().contains("the disk is full"), state("copy").toString());
        jobs.run("copy");
        assertFalse(state("copy").toString().contains("the disk is full"));
        assertTrue(jobs.act("copy", "pause"));
        jobs.run("copy");
        jobs.run("nothing");
        assertEquals(2, runs.get(), "a paused job ran");
        assertFalse(jobs.act("nothing", "run"));
        assertThrows(IllegalArgumentException.class, () -> jobs.act("copy", "dance"));
    }

    @Test
    void aJobNeverRunsBesideItself() {
        AtomicInteger runs = new AtomicInteger();
        jobs.register("again", "Again", "hourly", () -> {
            runs.incrementAndGet();
            jobs.run("again");
        });
        jobs.run("again");
        assertEquals(1, runs.get());
    }

    @Test
    void onlyTheLatestMeasurementsAreKept(@TempDir Path dir) {
        Config config = new Config();
        Broker broker = new Broker(() -> config);
        try {
            Metrics metrics = new Metrics(broker, dir);
            for (int i = 0; i < 400; i++) {
                metrics.sample();
            }
            List<Map<String, Object>> kept = metrics.series();
            assertEquals(360, kept.size());
        } finally {
            broker.shutdown();
        }
    }
    @Test
    void repeatedWorkGoesOnAfterAnyFailure() {
        AtomicInteger runs = new AtomicInteger();
        Runnable work = Jobs.repeatable("counting", () -> {
            if (runs.incrementAndGet() == 1) {
                throw new IllegalStateException("not yet");
            }
            throw new OutOfMemoryError("no room for now");
        });
        work.run();
        work.run();
        assertEquals(2, runs.get());
    }
}
