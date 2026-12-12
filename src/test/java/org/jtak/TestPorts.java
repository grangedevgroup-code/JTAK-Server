package org.jtak;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.ServerSocket;
import java.net.SocketException;

// Port numbers for tests that start real listeners.
public final class TestPorts {
    private static final int ATTEMPTS = 50;

    private TestPorts() {
    }

    // A port number free for both TCP and UDP, for listeners that bind UDP or use both on one number.
    public static int freeTcpAndUdpPort() throws IOException {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            try (ServerSocket tcp = new ServerSocket(0)) {
                int port = tcp.getLocalPort();
                DatagramSocket udp;
                try {
                    udp = new DatagramSocket(port);
                } catch (SocketException e) {
                    continue;
                }
                udp.close();
                return port;
            }
        }
        throw new IOException("found no port free for both TCP and UDP");
    }
}
