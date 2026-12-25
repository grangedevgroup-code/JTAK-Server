package org.jtak.net;

import java.io.Closeable;
import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

/** An outgoing connection that another thread can stop at any time, even before its socket exists. */
public class Stoppable {
    private static final Logger LOG = Logger.getLogger(Stoppable.class.getName());

    private volatile boolean stopped;
    private volatile Closeable socket;

    public final boolean isStopped() {
        return stopped;
    }

    /** Hands over the socket of the next attempt, which is closed at once when the connection was stopped meanwhile. */
    public final void use(Closeable next) throws IOException {
        socket = next;
        if (stopped) {
            next.close();
            throw new IOException("the connection was turned off");
        }
    }

    public final void stop() {
        stopped = true;
        closeSocket();
    }

    public final void closeSocket() {
        Closeable open = socket;
        if (open != null) {
            try {
                open.close();
            } catch (IOException e) {
                LOG.log(Level.FINE, "socket close failed", e);
            }
        }
    }
}
