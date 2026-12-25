package org.jtak.api;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import org.jtak.Server;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.WebSocket;

/** The open web connections of signed-in users, which end when a user's rights, password or token change. */
final class UserSockets {
    private static final Set<String> SIGN_INS_WITHOUT_PASSWORD = Set.of("token", "certificate");
    private static final Set<String> LOCAL_ACCOUNT_SIGN_INS = Set.of("password", "token");

    /** An open connection, the user who opened it and how they signed in. */
    private record Open(Identity user, String signIn, WebSocket socket) {
    }

    private final Server server;
    private final Set<Open> sockets = ConcurrentHashMap.newKeySet();

    UserSockets(Server server) {
        this.server = server;
        server.directory.onUserChanged(name -> Thread.ofVirtual().name("sockets-" + name).start(() -> endChanged(name)));
        server.directory.onOutsideUserSwitched(name -> end(name, open -> true));
        server.directory.onPasswordChanged(this::endPasswordSignIns);
    }

    /** Accepts a web connection for the signed-in user of a request. */
    Response accept(Request q, int maxMessageBytes, WebSocket.Session session) {
        Identity user = Api.who(q);
        String signIn = String.valueOf(q.attrs.get("via"));
        return WebSocket.accept(q, null, maxMessageBytes, ws -> {
            Open socket = new Open(user, signIn, ws);
            sockets.add(socket);
            try {
                if (hasOtherRights(user)) {
                    ws.close(WebSocket.CLOSE_POLICY_VIOLATION);
                }
                session.run(ws);
            } finally {
                sockets.remove(socket);
            }
        });
    }

    private boolean hasOtherRights(Identity before) {
        if (server.directory.user(before.name()) == null) {
            return LOCAL_ACCOUNT_SIGN_INS.contains(before.via());
        }
        Identity now = server.directory.refreshed(before);
        return now == null || now.admin() != before.admin()
                || !now.inGroups().equals(before.inGroups()) || !now.outGroups().equals(before.outGroups());
    }

    private void end(String name, Predicate<Open> matches) {
        for (Open open : sockets) {
            if (open.user.name().equalsIgnoreCase(name) && matches.test(open)) {
                open.socket.close(WebSocket.CLOSE_POLICY_VIOLATION);
            }
        }
    }

    private void endChanged(String name) {
        boolean isDeleted = server.directory.user(name) == null;
        end(name, open -> isDeleted || hasOtherRights(open.user));
    }

    private void endPasswordSignIns(String name) {
        end(name, open -> !SIGN_INS_WITHOUT_PASSWORD.contains(open.signIn));
        endClients(name, "password");
    }

    /** Ends the connections a user opened with an API token, after one of the tokens is deleted. */
    void endTokenSignIns(String name) {
        end(name, open -> open.signIn.equals("token"));
        endClients(name, "token");
    }

    private void endClients(String name, String via) {
        for (Client c : server.broker.clients()) {
            Identity id = c.identity();
            if (id.name().equalsIgnoreCase(name) && id.via().equals(via) && c.certSerial.isEmpty()) {
                c.close();
            }
        }
    }
}
