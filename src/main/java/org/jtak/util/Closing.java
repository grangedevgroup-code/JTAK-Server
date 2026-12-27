package org.jtak.util;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLSocket;

/** Closes what is no longer needed and goes on when that fails. */
public final class Closing {
    /** How long the last message of a connection may take before the connection is cut. */
    private static final Duration GOODBYE_LIMIT = Duration.ofMillis(500);
    private static final Logger LOG = Logger.getLogger(Closing.class.getName());

    private Closing() {
    }

    /** Closes a connection or a listener, where a failure changes nothing because nobody uses it again. */
    public static void quietly(AutoCloseable unused) {
        close(unused, Level.FINE, "could not close a connection");
    }

    /** Closes something that may still hold unsaved data, and tells the administrator when that is lost. */
    public static void orWarn(AutoCloseable store, String loss) {
        close(store, Level.WARNING, loss);
    }

    /** Closes many connections at the same time, so one that ends slowly does not keep the others open. */
    public static <T> void all(Iterable<T> open, Consumer<T> close) {
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (T one : open) {
                threads.execute(() -> close.accept(one));
            }
        }
    }

    /** Runs the last step of a connection to its end, also on a thread that was told to stop, and says whether it ended in time. */
    public static boolean farewell(Runnable step) {
        CompletableFuture<Boolean> isOver = new CompletableFuture<Boolean>().completeOnTimeout(false, GOODBYE_LIMIT.toMillis(), TimeUnit.MILLISECONDS);
        Thread.ofVirtual().name("farewell").start(() -> {
            try {
                step.run();
            } finally {
                isOver.complete(true);
            }
        });
        return isOver.join();
    }

    /** Closes a TLS connection, whose own close waits without end for a write that the other side never reads. */
    private static void end(SSLSocket s) throws IOException {
        AutoCloseable inOrder = s::close;
        if (!farewell(() -> quietly(inOrder))) {
            s.setSoLinger(true, 0);
            s.close();
        }
    }

    private static void close(AutoCloseable it, Level level, String problem) {
        if (it == null) {
            return;
        }
        try {
            if (it instanceof SSLSocket tls) {
                end(tls);
            } else {
                it.close();
            }
        } catch (Exception e) {
            LOG.log(level, problem, e);
        }
    }
}
