package org.jtak.core;

import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.proto.TakProto;

import java.nio.charset.StandardCharsets;
import java.util.Set;

/** A routed CoT event with its sender and lazily built wire encodings. */
public final class Message {
    public final CotEvent event;
    /** The client that sent it, or null for messages the server made. */
    public final Client from;
    /** Groups the message was written into. */
    public final Set<String> groups;
    /** Sent to every client regardless of groups, used for server notices. */
    public boolean everyone;
    /** Kept out of the latest-position cache and history. */
    public boolean noCache;
    /** The uuid of the data feed it arrived on, or empty. */
    public String feed = "";
    /** Kept out of history while still cached and routed, for feeds that do not archive. */
    public boolean noHistory;
    /** Federation hops the message has already made, zero for local messages. */
    public long hops;

    private volatile byte[] xml;
    private volatile byte[] proto;

    public Message(CotEvent event, Client from, Set<String> groups) {
        this.event = event;
        this.from = from;
        this.groups = groups;
    }

    public static Message server(CotEvent event) {
        Message m = new Message(event, null, Set.of());
        m.everyone = true;
        m.noCache = true;
        return m;
    }

    public byte[] xml() {
        byte[] b = xml;
        if (b == null) {
            b = event.toXmlString().getBytes(StandardCharsets.UTF_8);
            xml = b;
        }
        return b;
    }

    public byte[] protoFrame() {
        byte[] b = proto;
        if (b == null) {
            b = TakProto.streamFrame(TakProto.encodeEvent(event));
            proto = b;
        }
        return b;
    }

    public boolean readableBy(Identity reader) {
        if (everyone) {
            return true;
        }
        for (String g : groups) {
            if (reader.outGroups().contains(g)) {
                return true;
            }
        }
        return false;
    }
}
