package org.jtak.http;

import java.io.ByteArrayInputStream;
import java.util.Map;

/** Builds requests for tests that call handlers without a network connection. */
public final class TestRequests {
    private static final int MAX_BODY_BYTES = 1 << 20;
    private static final int LOCAL_PORT = 8080;

    private TestRequests() {
    }

    public static Request of(String method, String target, Map<String, String> headers, byte[] body) {
        return from("127.0.0.1", method, target, headers, body);
    }

    /** A request without TLS that came in on this port. */
    public static Request plain(int port, String target, Map<String, String> headers) {
        return new Request("GET", target, headers, "127.0.0.1", null, port, false, new ByteArrayInputStream(new byte[0]), 0, MAX_BODY_BYTES, org.jtak.util.MemoryBudget.UNLIMITED);
    }

    /** A request over TLS that a client certificate came with. */
    public static Request signed(java.security.cert.X509Certificate certificate, String method, String target) {
        return new Request(method, target, Map.of(), "127.0.0.1", certificate, LOCAL_PORT, true, new ByteArrayInputStream(new byte[0]), 0, MAX_BODY_BYTES, org.jtak.util.MemoryBudget.UNLIMITED);
    }

    /** An upload that gets the memory it needs from here. */
    public static Request upload(byte[] body, org.jtak.util.MemoryBudget.Room room) {
        return new Request("POST", "/", Map.of(), "127.0.0.1", null, LOCAL_PORT, true, new ByteArrayInputStream(body), body.length, MAX_BODY_BYTES, room);
    }

    /** A request that seems to come from another computer. */
    public static Request from(String remote, String method, String target, Map<String, String> headers, byte[] body) {
        return new Request(method, target, headers, remote, null, LOCAL_PORT, true, new ByteArrayInputStream(body), body.length, MAX_BODY_BYTES, org.jtak.util.MemoryBudget.UNLIMITED);
    }
}
