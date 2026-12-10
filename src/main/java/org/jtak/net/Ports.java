package org.jtak.net;

import java.io.IOException;
import java.net.BindException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

/** Opens listening sockets and explains in plain words why a port could not be opened. */
public final class Ports {
    // How many connections may wait to be accepted on a busy listening socket.
    public static final int BACKLOG = 512;
    public static final int MAX_PORT = 65535;
    // How long an outgoing connection may take to open.
    public static final int CONNECT_TIMEOUT_MS = 15_000;

    private Ports() {
    }

    /** Binds a listening socket, naming the port and what to do when it cannot be opened. */
    public static void bind(ServerSocket s, InetSocketAddress at, int backlog, String what) throws IOException {
        try {
            s.bind(at, backlog);
        } catch (BindException e) {
            throw explain(e, at, what);
        }
    }

    /** Binds a UDP socket, naming the port and what to do when it cannot be opened. */
    public static void bind(DatagramSocket s, InetSocketAddress at, String what) throws IOException {
        try {
            s.bind(at);
        } catch (BindException e) {
            throw explain(e, at, what);
        }
    }

    /** The address to listen on, or every interface when the host is empty. */
    public static InetSocketAddress address(String host, int port) throws java.net.UnknownHostException {
        if (host == null || host.isEmpty()) {
            return new InetSocketAddress(port);
        }
        return new InetSocketAddress(java.net.InetAddress.getByName(host), port);
    }

    static BindException explain(BindException e, InetSocketAddress at, String what) {
        String reason = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
        String port = "port " + at.getPort() + " (" + what + ")";
        String text;
        if (reason.contains("in use")) {
            text = port + " is already in use by another program. Stop that program, or choose another port"
                    + " on the Settings page or in config.json, then start JTAK again.";
        } else if (reason.contains("assign")) {
            text = "cannot listen on " + at.getHostString() + " for " + port + " because this computer does not have"
                    + " that address. Set bind to 0.0.0.0 or to one of this computer's addresses in config.json.";
        } else if (reason.contains("permission") || reason.contains("access")) {
            text = port + " needs administrator rights on this system. Run JTAK as a service, or choose a port"
                    + " above 1024 on the Settings page or in config.json.";
        } else {
            text = "could not open " + port + ": " + e.getMessage();
        }
        BindException out = new BindException(text);
        out.initCause(e);
        return out;
    }
}
