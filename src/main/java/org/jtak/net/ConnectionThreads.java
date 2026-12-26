package org.jtak.net;

import java.util.Locale;

/** The main thread of a connection, for connections that one thread reads while another one writes. */
public final class ConnectionThreads {
    private ConnectionThreads() {
    }

    /** A thread with this name that suits the system the server runs on. */
    public static Thread.Builder named(String name) {
        return named(name, System.getProperty("os.name", ""));
    }

    // Java on Windows can forget to wake a virtual thread that writes while another virtual thread reads from the same connection.
    static Thread.Builder named(String name, String system) {
        if (system.toLowerCase(Locale.ROOT).startsWith("windows")) {
            return Thread.ofPlatform().daemon().name(name);
        }
        return Thread.ofVirtual().name(name);
    }
}
