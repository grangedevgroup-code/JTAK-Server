package org.jtak.cot;

import org.jtak.util.Xml;

import java.util.UUID;

/** Builds GeoChat messages the way ATAK sends them. */
public final class GeoChat {
    // A chat message stays valid for a day.
    private static final int CHAT_STALE_SECONDS = 86400;
    public static final String ALL = "All Chat Rooms";

    private GeoChat() {
    }

    /**
     * Makes a person who has no device known to the devices they write to, or to one device only. ATAK answers a contact
     * through a server only when the server announced it this way before, and otherwise loses the reply.
     */
    public static CotEvent contact(String callsign, String uid, String onlyTo) {
        CotEvent ev = CotEvent.create(uid, "a-f-G-U-C", CHAT_STALE_SECONDS);
        ev.how = "h-g-i-g-o";
        ev.lat = 0;
        ev.lon = 0;
        ev.detail.add("contact").attr("callsign", callsign).attr("endpoint", "*:-1:stcp");
        address(ev, onlyTo);
        return ev;
    }

    private static void address(CotEvent ev, String room) {
        if (!ALL.equals(room)) {
            ev.detail.add("marti").add("dest").attr("callsign", room);
        }
    }

    /** A chat message from a sender to a room, where All Chat Rooms reaches everyone. */
    public static CotEvent message(String callsign, String senderUid, String room, String roomId, String text) {
        String msgId = UUID.randomUUID().toString();
        CotEvent ev = CotEvent.create("GeoChat." + senderUid + "." + roomId + "." + msgId, "b-t-f", CHAT_STALE_SECONDS);
        ev.how = "h-g-i-g-o";
        ev.lat = 0;
        ev.lon = 0;
        Xml chat = ev.detail.add("__chat").attr("parent", "RootContactGroup").attr("groupOwner", "false")
                .attr("messageId", msgId).attr("chatroom", room).attr("id", roomId)
                .attr("senderCallsign", callsign);
        chat.add("chatgrp").attr("uid0", senderUid).attr("uid1", roomId).attr("id", roomId);
        ev.detail.add("link").attr("uid", senderUid).attr("type", "a-f-G-U-C").attr("relation", "p-p");
        Xml remarks = ev.detail.add("remarks").attr("source", "BAO.F.ATAK." + senderUid).attr("to", roomId)
                .attr("time", CotEvent.fmtTime(ev.time));
        remarks.text = text;
        address(ev, room);
        return ev;
    }
}
