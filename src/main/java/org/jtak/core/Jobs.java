package org.jtak.core;

import org.jtak.util.Json;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Named background jobs that administrators can see, pause, resume and run now. */
public final class Jobs {
    private static final Logger LOG = Logger.getLogger(Jobs.class.getName());

    /** The work a job does. */
    public interface Task {
        void run() throws Exception;
    }

    private static final class Job {
        final String id;
        final String name;
        final String every;
        final Task task;
        Instant last;
        double millis;
        String error = "";
        boolean paused;
        boolean running;
        long runs;

        Job(String id, String name, String every, Task task) {
            this.id = id;
            this.name = name;
            this.every = every;
            this.task = task;
        }
    }

    private final Map<String, Job> jobs = new LinkedHashMap<>();

    /** Wraps repeated work so that a failed run is logged and the next runs still happen. */
    public static Runnable repeatable(String name, Runnable work) {
        return () -> {
            try {
                work.run();
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "repeated work failed and will be tried again: " + name, e);
            }
        };
    }

    public synchronized void register(String id, String name, String every, Task task) {
        jobs.put(id, new Job(id, name, every, task));
    }

    /** Runs a job unless it is paused or already running, recording how it went. */
    public void run(String id) {
        run(id, false);
    }

    private void run(String id, boolean force) {
        Job j;
        synchronized (this) {
            j = jobs.get(id);
            if (j == null || j.running || (j.paused && !force)) {
                return;
            }
            j.running = true;
        }
        Instant start = Instant.now();
        long t0 = System.nanoTime();
        String err = "";
        try {
            j.task.run();
        } catch (Exception | Error e) {
            err = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            LOG.log(Level.WARNING, "background job " + id + " failed", e);
        }
        synchronized (this) {
            j.running = false;
            j.last = start;
            j.millis = (System.nanoTime() - t0) / 1e6;
            j.runs++;
            j.error = err;
        }
    }

    /** Applies run, pause or resume, returning false for an unknown job and throwing for an unknown action. */
    public boolean act(String id, String action) {
        Job j;
        synchronized (this) {
            j = jobs.get(id);
            if (j == null) {
                return false;
            }
            switch (action) {
                case "pause" -> j.paused = true;
                case "resume" -> j.paused = false;
                case "run" -> {
                }
                default -> throw new IllegalArgumentException("action must be run, pause or resume");
            }
        }
        if (action.equals("run")) {
            Thread.ofVirtual().name("job-" + id).start(() -> run(id, true));
        }
        return true;
    }

    public synchronized List<Map<String, Object>> views() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Job j : jobs.values()) {
            out.add(Json.map("id", j.id, "name", j.name, "every", j.every,
                    "lastRun", j.last == null ? "" : j.last.toString(), "durationMs", org.jtak.util.Numbers.round(j.millis, 1),
                    "error", j.error, "paused", j.paused, "running", j.running, "runs", j.runs));
        }
        return out;
    }
}
