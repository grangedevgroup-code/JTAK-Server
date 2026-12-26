package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Calls;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.WebSocket;
import org.jtak.http.Router;
import org.jtak.util.Json;


import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.SIGNED_IN;

/** Dashboard voice and video calls, and the status of the Mumble voice server. */
final class CallRoutes {

    private final Api api;

    CallRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("GET", "/api/calls", SIGNED_IN, q -> Response.json(api.server.calls.info(q.header("host"), Api.who(q).name())));
        r.add("GET", "/api/calls/ws", SIGNED_IN, this::socket);
        r.add("GET", "/api/voice", SIGNED_IN, q -> Response.json(api.server.voice.status(Calls.hostOnly(q.header("host")))));
        r.add("DELETE", "/api/voice/users/{session}", ADMIN, this::kick);
    }

    private Response kick(Request q) {
        int session;
        try {
            session = Integer.parseInt(q.param("session"));
        } catch (NumberFormatException e) {
            return Response.json(404, Json.map("error", "No voice user has that session."));
        }
        if (!api.server.voice.running()) {
            return Response.json(404, Json.map("error", "The voice server is off."));
        }
        if (!api.server.voice.kick(session, Api.who(q).name())) {
            return Response.json(404, Json.map("error", "No voice user has that session."));
        }
        return new Response(204);
    }

    private static String nextFor(WebSocket ws, Calls.Conn c) throws InterruptedException {
        if (c.isBehind()) {
            ws.close(WebSocket.CLOSE_TRY_AGAIN_LATER);
            return null;
        }
        return c.next();
    }

    private Response socket(Request q) {
        Calls calls = api.server.calls;
        if (!calls.enabled()) {
            return Response.json(404, Json.map("error", "Calls are turned off under Configuration."));
        }
        Identity id = Api.who(q);
        String host = q.header("host");
        return api.sockets.accept(q, 64 << 10, ws -> {
            Calls.Conn c = calls.join(id, host);
            try {
                ws.converse(m -> calls.message(c, m.asText()), () -> nextFor(ws, c));
            } finally {
                calls.leave(c);
            }
        });
    }
}
