package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.History;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.jtak.api.Api.SIGNED_IN;

/** GeoChat history and sending for the dashboard. */
final class ChatRoutes {
    // Chat history requests cover a day by default and at most a month.
    private static final int DEFAULT_HISTORY_HOURS = 24;
    private static final int MAX_HISTORY_HOURS = 720;
    private static final int MAX_HISTORY_MESSAGES = 5000;
    private static final int MAX_MESSAGE_CHARS = 4000;
    static final String ALL = "All Chat Rooms";
    private final Api api;

    ChatRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("GET", "/api/chat", SIGNED_IN, this::history);
        r.add("POST", "/api/chat", SIGNED_IN, this::send);
        r.add("GET", "/api/chat/contacts", SIGNED_IN, this::contacts);
    }

    static String webUid(String user) {
        byte[] h;
        try {
            h = java.security.MessageDigest.getInstance("SHA-256").digest(user.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        return "JTAK-WEB-" + HexFormat.of().formatHex(h, 0, 8);
    }

    private Response history(Request q) throws IOException {
        Identity id = Api.who(q);
        int hours =
                (int)
                        Math.max(
                                1,
                                Math.min(
                                        MAX_HISTORY_HOURS,
                                        MartiRoutes.parseLong(
                                                q.query("hours"), DEFAULT_HISTORY_HOURS)));
        Instant to = Instant.now();
        List<History.Entry> hits = api.server.history.search(to.minus(Duration.ofHours(hours)), to,
                rec -> Json.str(rec, "type", "").startsWith("b-t-f"), MAX_HISTORY_MESSAGES);
        List<Map<String, Object>> out = new ArrayList<>();
        String mine = webUid(id.name());
        for (History.Entry e : hits) {
            CotEvent ev = e.event();
            Map<String, Object> m = view(ev);
            if (m == null) {
                continue;
            }
            boolean involved = mine.equals(m.get("senderUid")) || mine.equals(m.get("toUid"));
            if (!involved && !Api.visible(id, List.copyOf(e.groups()), null)) {
                continue;
            }
            out.add(m);
        }
        return Response.json(out.size() > 500 ? out.subList(out.size() - 500, out.size()) : out);
    }

    static Map<String, Object> view(CotEvent ev) {
        Xml chat = ev.detail.child("__chat");
        Xml remarks = ev.detail.child("remarks");
        if (chat == null || remarks == null) {
            return null;
        }
        Xml grp = chat.child("chatgrp");
        Xml link = ev.detail.child("link");
        String senderUid = "";
        if (link != null) {
            senderUid = link.attr("uid");
        } else if (grp != null) {
            senderUid = grp.attr("uid0");
        }
        String room = chat.attr("chatroom");
        String toUid = chat.attr("id");
        return Json.map("uid", ev.uid, "time", ev.time.toString(),
                "from", chat.attr("senderCallsign"), "senderUid", senderUid == null ? "" : senderUid,
                "to", room == null || room.isEmpty() ? ALL : room, "toUid", toUid == null ? "" : toUid,
                "text", remarks.text.strip());
    }

    private Response contacts(Request q) {
        Identity id = Api.who(q);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Client c : api.server.broker.clients()) {
            if (c.uid.isEmpty() || c.callsign.isEmpty()) {
                continue;
            }
            if (!id.admin() && !id.canReach(c.identity())) {
                continue;
            }
            out.add(Json.map("uid", c.uid, "callsign", c.callsign, "team", c.team));
        }
        out.sort((a, b) -> Json.str(a, "callsign", "").compareToIgnoreCase(Json.str(b, "callsign", "")));
        return Response.json(out);
    }

    private Response send(Request q) throws Exception {
        Identity id = Api.who(q);
        Map<String, Object> body = Json.parseObject(q.bodyText());
        String text = Json.str(body, "text", "").strip();
        if (text.isEmpty() || text.length() > MAX_MESSAGE_CHARS) {
            return Response.text(400, "write a message of up to 4000 characters");
        }
        String toUid = Json.str(body, "toUid", "");
        Client target = toUid.isEmpty() ? null : api.server.broker.byUid(toUid);
        if (!toUid.isEmpty() && target == null) {
            return Response.text(404, "that contact is not connected");
        }
        if (target != null && !id.admin() && !id.canReach(target.identity())) {
            return Response.text(403, "that contact is outside your groups");
        }
        CotEvent ev = geoChat(id.name(), webUid(id.name()), target == null ? ALL : target.callsign,
                target == null ? ALL : target.uid, text);
        Message m = new Message(ev, null, new LinkedHashSet<>(id.inGroups()));
        if (id.admin() && target == null) {
            m.everyone = true;
        }
        api.server.broker.publish(m);
        return Response.json(view(ev));
    }

    static CotEvent geoChat(String callsign, String senderUid, String room, String roomId, String text) {
        return org.jtak.cot.GeoChat.message(callsign, senderUid, room, roomId, text);
    }
}
