package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.cot.GeoChat;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.History;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.jtak.api.Api.SIGNED_IN;

/** GeoChat history and sending for the dashboard. */
final class ChatRoutes {
    // Chat history requests cover a day by default and at most a month.
    private static final int DEFAULT_HISTORY_HOURS = 24;
    private static final int MAX_HISTORY_HOURS = 720;
    private static final int MAX_HISTORY_MESSAGES = 5000;
    private static final int MAX_MESSAGE_CHARS = 4000;
    static final String ALL = "All Chat Rooms";
    private static final int MAX_SHOWN_MESSAGES = 500;
    private final Api api;

    ChatRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("GET", "/api/chat", SIGNED_IN, this::history);
        r.add("POST", "/api/chat", SIGNED_IN, this::send);
        r.add("GET", "/api/chat/contacts", SIGNED_IN, this::contacts);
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
                rec -> Json.str(rec, "type", "").startsWith("b-t-f"), MAX_HISTORY_MESSAGES, q.memory());
        Predicate<History.Entry> isShown = e -> isShownTo(id, e);
        long older = Math.max(0, hits.stream().filter(isShown).count() - MAX_SHOWN_MESSAGES);
        return Response.jsonItems(() -> hits.stream().filter(isShown).skip(older).map(e -> view(e.event())).iterator());
    }

    private static boolean isShownTo(Identity id, History.Entry entry) {
        Map<String, Object> message = view(entry.event());
        String mine = id.webUid();
        return message != null && (mine.equals(message.get("senderUid")) || mine.equals(message.get("toUid")) || Api.mayRead(id, entry));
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
        return Json.map("uid", ev.uid, "time", ev.time.toString(),
                "from", chat.attr("senderCallsign"), "senderUid", senderUid,
                "to", room.isEmpty() ? ALL : room, "toUid", chat.attr("id"),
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
        String room = target == null ? ALL : target.callsign;
        Message sender = message(id, GeoChat.contact(id.name(), id.webUid(), room), target);
        sender.noHistory = true;
        sender.noCache = target != null;
        api.server.broker.publish(sender);
        CotEvent ev = GeoChat.message(id.name(), id.webUid(), room, target == null ? ALL : target.uid, text);
        api.server.broker.publish(message(id, ev, target));
        return Response.json(view(ev));
    }

    private static Message message(Identity from, CotEvent ev, Client target) {
        // An administrator can write to anyone, and a message only arrives when it is sent to a group its reader is in.
        boolean isAdminToOnePerson = target != null && from.admin();
        Message m = new Message(ev, null, new LinkedHashSet<>(isAdminToOnePerson ? target.identity().outGroups() : from.inGroups()));
        m.author = from;
        m.everyone = from.admin() && target == null;
        return m;
    }
}
