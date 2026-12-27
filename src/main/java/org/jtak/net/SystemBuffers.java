package org.jtak.net;

import java.net.Socket;
import java.net.SocketException;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jtak.util.ContainerMemory;

/** How much the system keeps for clients that do not read, or that send more than the server reads, which counts as memory of a container. */
record SystemBuffers(boolean isLimited) {
    private static final Logger LOG = Logger.getLogger(SystemBuffers.class.getName());
    private static final int STRANGER_BYTES = 64 << 10;
    private static final int SIGNED_IN_UNREAD_BYTES = 128 << 10;
    private static final int SIGNED_IN_UNSENT_BYTES = 200 << 10;

    /** Limits the buffers only in a container, because everywhere else the system does so itself when memory is short. */
    static SystemBuffers ofThisComputer() {
        return new SystemBuffers(ContainerMemory.isLimited());
    }

    /** Before the sign-in a connection gets little, because there can be many of them. */
    void forStranger(Socket s) {
        limit(s, STRANGER_BYTES, STRANGER_BYTES);
    }

    void forSignedIn(Socket s) {
        limit(s, SIGNED_IN_UNREAD_BYTES, SIGNED_IN_UNSENT_BYTES);
    }

    private void limit(Socket s, int unread, int unsent) {
        if (!isLimited) {
            return;
        }
        try {
            s.setReceiveBufferSize(unread);
            s.setSendBufferSize(unsent);
        } catch (SocketException e) {
            LOG.log(Level.FINE, "a connection keeps the buffer sizes it had", e);
        }
    }
}
