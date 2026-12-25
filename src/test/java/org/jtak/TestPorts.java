package org.jtak;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;

/** Port numbers for tests that start real listeners, below the range the system uses for outgoing connections. */
public final class TestPorts {
    private static final int FIRST = 10_200;
    private static final int PORTS_PER_RUN = 1_200;
    private static final int PARALLEL_RUNS = 8;

    // Held open for the life of the test run so another run on this computer takes a different block.
    private static ServerSocket block;
    private static int next;

    private TestPorts() {
    }

    /** A port number nothing listens on for TCP or UDP. */
    public static synchronized int free() throws IOException {
        if (block == null) {
            block = claim();
        }
        for (int tried = 1; tried < PORTS_PER_RUN; tried++) {
            next = next % (PORTS_PER_RUN - 1) + 1;
            int port = block.getLocalPort() + next;
            if (isFree(port)) {
                return port;
            }
        }
        throw new IOException("every test port is in use");
    }

    private static ServerSocket claim() throws IOException {
        for (int run = 0; run < PARALLEL_RUNS; run++) {
            try {
                return new ServerSocket(FIRST + run * PORTS_PER_RUN, 1, InetAddress.getLoopbackAddress());
            } catch (IOException e) {
                continue;
            }
        }
        throw new IOException("every block of test ports is in use");
    }

    private static boolean isFree(int port) {
        try (ServerSocket tcp = new ServerSocket(port); DatagramSocket udp = new DatagramSocket(port)) {
            return tcp.isBound() && udp.isBound();
        } catch (IOException e) {
            return false;
        }
    }
}
