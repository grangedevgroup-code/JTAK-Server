package org.jtak.net;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.time.Duration;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jtak.util.Interruptible;

/** Reads the packets of a UDP port for as long as it is open. */
public final class Datagrams {
    private static final long RETRY_MS = 100;
    private static final Duration STOP_WAIT = Duration.ofSeconds(5);
    private static final Logger LOG = Logger.getLogger(Datagrams.class.getName());

    private Datagrams() {
    }

    /** Closes a port and waits until its reader, or null when it has none, has let go of it, so that it is free to open again. */
    public static void stop(DatagramSocket socket, Thread reader) {
        int port = socket.getLocalPort();
        socket.close();
        if (reader != null && !Interruptible.succeeded(() -> reader.join(STOP_WAIT))) {
            LOG.warning("UDP port " + port + " is still closing");
        }
    }

    /** Hands over every packet until the socket is closed, and goes on after one that could not be handled. */
    public static void serve(DatagramSocket socket, int largestBytes, String reader, Consumer<DatagramPacket> handler) {
        DatagramPacket packet = new DatagramPacket(new byte[largestBytes], largestBytes);
        while (receive(socket, packet, reader)) {
            try {
                handler.accept(packet);
            } catch (RuntimeException e) {
                LOG.log(Level.FINE, reader + " dropped a packet it could not handle", e);
            } catch (Error e) {
                LOG.log(Level.WARNING, reader + " dropped a packet and goes on", e);
            }
        }
    }

    /** Waits for the next packet and returns false once the socket is closed. */
    static boolean receive(DatagramSocket socket, DatagramPacket packet, String reader) {
        while (!socket.isClosed()) {
            try {
                packet.setLength(packet.getData().length);
                socket.receive(packet);
                return true;
            } catch (IOException e) {
                if (!socket.isClosed()) {
                    LOG.log(Level.WARNING, reader + " could not receive and tries again", e);
                    Interruptible.pause(RETRY_MS);
                }
            }
        }
        return false;
    }
}
