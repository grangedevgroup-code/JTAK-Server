package org.jtak.pluginhost;

import atakmap.commoncommo.protobuf.v1.MessageOuterClass.Message;
import atakmap.commoncommo.protobuf.v1.Takmessage.TakMessage;
import com.google.protobuf.InvalidProtocolBufferException;
import org.jtak.cot.CotEvent;
import org.jtak.proto.TakProto;
import org.jtak.util.Xml;

import java.util.Collection;
import java.util.List;

/** Converts between CoT XML and the protobuf Message plugins work with. */
public final class Convert {
    private Convert() {
    }

    /** A Message for a CoT event, with its groups, source and destinations. */
    public static Message toMessage(String xml, Collection<String> groups, String source, String clientId) {
        CotEvent e = CotEvent.parse(xml);
        TakMessage tm;
        try {
            tm = TakMessage.parseFrom(TakProto.encodeEvent(e));
        } catch (InvalidProtocolBufferException ex) {
            throw new IllegalArgumentException("could not convert the event", ex);
        }
        Message.Builder b = Message.newBuilder().setPayload(tm).addAllGroups(groups);
        if (source != null) {
            b.setSource(source);
        }
        if (clientId != null) {
            b.setClientId(clientId);
        }
        for (CotEvent.Dest d : e.destinations()) {
            if (!d.uid.isEmpty()) {
                b.addDestClientUids(d.uid);
            }
            if (!d.callsign.isEmpty()) {
                b.addDestCallsigns(d.callsign);
            }
        }
        return b.build();
    }

    /** The CoT event in a Message, with its destinations written into the marti element. */
    public static CotEvent toEvent(Message m) {
        CotEvent e = TakProto.decode(m.getPayload().toByteArray()).event();
        if (e == null) {
            throw new IllegalArgumentException("the message has no CoT event");
        }
        setDestinations(e.detail, m.getDestCallsignsList(), m.getDestClientUidsList());
        return e;
    }

    /** Replaces the marti destinations of a detail element when any are given. */
    public static void setDestinations(Xml detail, List<String> callsigns, List<String> uids) {
        if (callsigns.isEmpty() && uids.isEmpty()) {
            return;
        }
        detail.remove("marti");
        Xml marti = detail.add("marti");
        for (String c : callsigns) {
            marti.add("dest").attr("callsign", c);
        }
        for (String u : uids) {
            marti.add("dest").attr("uid", u);
        }
    }
}
