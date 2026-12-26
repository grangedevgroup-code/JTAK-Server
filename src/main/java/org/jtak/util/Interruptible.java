package org.jtak.util;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/** Runs steps that wait, so every one of them stops the same way when its thread is interrupted. */
public final class Interruptible {
    private static final long LOOK_EVERY_MS = 100;

    private Interruptible() {
    }

    /** A call that waits for an answer. */
    public interface Call<T> {
        T run() throws IOException, InterruptedException;
    }

    /** A step that waits and gives no answer. */
    public interface Step<X extends Exception> {
        void run() throws X, InterruptedException;
    }

    /** A wait that says whether what it waited for came in time. */
    public interface Check {
        boolean run() throws InterruptedException;
    }

    /** Returns the answer, or throws an IOException and leaves the thread marked as interrupted. */
    public static <T> T call(Call<T> call) throws IOException {
        try {
            return call.run();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    /** The result of a task, or its failure as an IOException. */
    public static <T> T answer(Future<T> task) throws IOException {
        return call(() -> {
            try {
                return task.get();
            } catch (ExecutionException e) {
                throw reason(e);
            }
        });
    }

    /** The result of a task, or its failure as an IOException, or a TimeoutException when it takes longer than this. */
    public static <T> T answer(Future<T> task, long wait, TimeUnit unit) throws IOException, TimeoutException {
        try {
            return task.get(wait, unit);
        } catch (ExecutionException e) {
            throw reason(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    private static IOException reason(ExecutionException failed) {
        return failed.getCause() instanceof IOException io ? io : new IOException(failed.getCause());
    }

    /** True when the step ran to its end, or false with the thread marked when it was interrupted. */
    public static <X extends Exception> boolean finished(Step<X> step) throws X {
        try {
            step.run();
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** What the check says, or false with the thread marked when it was interrupted. */
    public static boolean succeeded(Check check) {
        boolean[] came = new boolean[1];
        return finished(() -> came[0] = check.run()) && came[0];
    }

    /** Runs a step on its own thread, and says whether it ended in time. One that did not goes on by itself. */
    public static boolean inTime(Duration limit, Runnable step) {
        Thread own = Thread.ofVirtual().name("in-time").start(step);
        return succeeded(() -> own.join(limit));
    }

    /** The work of a thread that ends when it is interrupted. */
    public static Runnable loop(Step<RuntimeException> work) {
        return () -> finished(work);
    }

    /** Waits this long and returns true, or returns false when it was interrupted. */
    public static boolean pause(long millis) {
        return finished(() -> Thread.sleep(millis));
    }

    /** Waits this long or until it is over. */
    public static void pauseUntil(Duration wait, BooleanSupplier over) throws InterruptedException {
        for (long waited = 0; waited < wait.toMillis() && !over.getAsBoolean(); waited += LOOK_EVERY_MS) {
            Thread.sleep(LOOK_EVERY_MS);
        }
    }
}
