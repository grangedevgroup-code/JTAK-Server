package org.jtak.api;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;

import org.jtak.Server;
import org.jtak.auth.Identity;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.WebSocket;
import org.jtak.util.Closing;

/** The open web connections of signed-in users, which end when a user's rights, password or token change. */
final class UserSockets {
    private static final Set<String> SIGN_INS_WITHOUT_PASSWORD = Set.of("token", "certificate");
    private static final Set<String> LOCAL_ACCOUNT_SIGN_INS = Set.of("password", "token");

    /** An open connection, the user who opened it, how they signed in and the serial number of their certificate or nothing. */
    private record Open(Identity user, String signIn, String certSerial, WebSocket socket, boolean isDevice) {
    }

    private final Server server;
    private final Set<Open> sockets = ConcurrentHashMap.newKeySet();
    private final Function<Request, Identity> signInOf;

    UserSockets(Server server, Function<Request, Identity> signInOf) {
        this.server = server;
        this.signInOf = signInOf;
        server.directory.onUserChanged(name -> Thread.ofVirtual().name("sockets-" + name).start(() -> endChanged(name)));
        server.directory.onOutsideUserSwitched(name -> end(name, open -> !open.isDevice));
        server.directory.onPasswordChanged(this::endPasswordSignIns);
        server.directory.onCertificateRevoked(this::endCertificate);
    }

    /** Accepts a web connection for the signed-in user of a request, which ends when the rights of the user change. */
    Response accept(Request q, int maxMessageBytes, WebSocket.Session session) {
        return accept(q, maxMessageBytes, false, session);
    }

    /** Accepts the connection of a TAK device, which stays open while its groups change because the server gives it the new ones. */
    Response acceptDevice(Request q, int maxMessageBytes, WebSocket.Session session) {
        return accept(q, maxMessageBytes, true, session);
    }

    private Response accept(Request q, int maxMessageBytes, boolean isDevice, WebSocket.Session session) {
        Identity user = Api.who(q);
        String signIn = String.valueOf(q.attrs.get("via"));
        String serial = q.clientCert == null ? "" : q.clientCert.getSerialNumber().toString(16);
        return WebSocket.accept(q, null, maxMessageBytes, ws -> {
            Open socket = new Open(user, signIn, serial, ws, isDevice);
            sockets.add(socket);
            try {
                // The password, token or certificate may have been taken away before the connection was in the list.
                if (signInOf.apply(q) == null || hasOtherRights(user, serial)) {
                    ws.close(WebSocket.CLOSE_POLICY_VIOLATION);
                }
                session.run(ws);
            } finally {
                sockets.remove(socket);
            }
        });
    }

    /** True when the user of a new connection lost or got rights since signing in. */
    boolean hasOtherRights(Identity before, String certSerial) {
        if (server.directory.user(before.name()) == null) {
            return LOCAL_ACCOUNT_SIGN_INS.contains(before.via());
        }
        Identity now = server.directory.refreshed(before, certSerial);
        return now == null || now.admin() != before.admin()
                || !now.inGroups().equals(before.inGroups()) || !now.outGroups().equals(before.outGroups());
    }

    private void end(Predicate<Open> matches) {
        Closing.all(sockets.stream().filter(matches).toList(), open -> open.socket.close(WebSocket.CLOSE_POLICY_VIOLATION));
    }

    private void end(String name, Predicate<Open> matches) {
        end(open -> open.user.name().equalsIgnoreCase(name) && matches.test(open));
    }

    private void endChanged(String name) {
        boolean isDeleted = server.directory.user(name) == null;
        end(name, open -> isDeleted || !open.isDevice && hasOtherRights(open.user, open.certSerial));
    }

    private void endCertificate(String serial) {
        end(open -> open.certSerial.equalsIgnoreCase(serial));
    }

    private void endPasswordSignIns(String name) {
        end(name, open -> !SIGN_INS_WITHOUT_PASSWORD.contains(open.signIn));
    }

    /** Ends the connections a user opened with an API token, after one of the tokens is deleted. */
    void endTokenSignIns(String name) {
        end(name, open -> open.signIn.equals("token"));
    }
}
