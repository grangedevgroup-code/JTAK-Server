package org.jtak.proto;

import org.jtak.cot.CotEvent;
import org.jtak.util.Xml;

import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

/** Converts CoT events to and from TAK protocol version 1 messages. */
public final class TakProto {
    public static final int MAGIC = 0xbf;
    public static final int VERSION = 1;

    private TakProto() {
    }

    /** A decoded TakMessage. */
    public record Message(int minVersion, int maxVersion, CotEvent event, long submissionTime,
                          long creationTime) {
    }

    private static final Map<String, Set<String>> STRUCTURED = Map.of(
            "contact", Set.of("endpoint", "callsign"),
            "__group", Set.of("name", "role"),
            "precisionlocation", Set.of("geopointsrc", "altsrc"),
            "status", Set.of("battery"),
            "takv", Set.of("device", "platform", "os", "version"),
            "track", Set.of("speed", "course"));

    /** True when an element fits its protobuf form with nothing lost. */
    private static boolean structured(Xml el) {
        Set<String> allowed = STRUCTURED.get(el.name);
        if (allowed == null || !el.children.isEmpty() || !el.text.isBlank()) {
            return false;
        }
        if (!allowed.containsAll(el.attrs.keySet())) {
            return false;
        }
        if (el.name.equals("status")) {
            return isUint(el.attr("battery"));
        }
        if (el.name.equals("track")) {
            return isNum(el.attr("speed")) && isNum(el.attr("course"));
        }
        if (el.name.equals("contact")) {
            return el.attrs.containsKey("callsign");
        }
        return true;
    }

    private static boolean isUint(String s) {
        if (s.isEmpty() || s.length() > 9) {
            return false;
        }
        for (int k = 0; k < s.length(); k++) {
            if (!Character.isDigit(s.charAt(k))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isNum(String s) {
        try {
            return Double.isFinite(Double.parseDouble(s)) && String.valueOf(Double.parseDouble(s)).equals(s);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public static byte[] encodeEvent(CotEvent e) {
        Wire.Writer ev = new Wire.Writer();
        ev.str(1, e.type).str(2, e.access).str(3, e.qos).str(4, e.opex).str(5, e.uid)
                .uint(6, e.time.toEpochMilli()).uint(7, e.start.toEpochMilli()).uint(8, e.stale.toEpochMilli())
                .str(9, e.how).dbl(10, e.lat).dbl(11, e.lon).dbl(12, e.hae).dbl(13, e.ce).dbl(14, e.le);
        Wire.Writer d = new Wire.Writer();
        StringBuilder xml = new StringBuilder();
        Xml contact = null;
        Xml group = null;
        Xml precision = null;
        Xml status = null;
        Xml takv = null;
        Xml track = null;
        for (Xml c : e.detail.children) {
            boolean taken = false;
            if (structured(c)) {
                switch (c.name) {
                    case "contact" -> {
                        if (contact == null) {
                            contact = c;
                            taken = true;
                        }
                    }
                    case "__group" -> {
                        if (group == null) {
                            group = c;
                            taken = true;
                        }
                    }
                    case "precisionlocation" -> {
                        if (precision == null) {
                            precision = c;
                            taken = true;
                        }
                    }
                    case "status" -> {
                        if (status == null) {
                            status = c;
                            taken = true;
                        }
                    }
                    case "takv" -> {
                        if (takv == null) {
                            takv = c;
                            taken = true;
                        }
                    }
                    case "track" -> {
                        if (track == null) {
                            track = c;
                            taken = true;
                        }
                    }
                    default -> {
                    }
                }
            }
            if (!taken) {
                c.write(xml);
            }
        }
        d.str(1, xml.toString());
        if (contact != null) {
            d.msg(2, new Wire.Writer().str(1, contact.attr("endpoint")).str(2, contact.attr("callsign")));
        }
        if (group != null) {
            d.msg(3, new Wire.Writer().str(1, group.attr("name")).str(2, group.attr("role")));
        }
        if (precision != null) {
            d.msg(4, new Wire.Writer().str(1, precision.attr("geopointsrc")).str(2, precision.attr("altsrc")));
        }
        if (status != null) {
            d.msg(5, new Wire.Writer().uint(1, Long.parseLong(status.attr("battery"))));
        }
        if (takv != null) {
            d.msg(6, new Wire.Writer().str(1, takv.attr("device")).str(2, takv.attr("platform"))
                    .str(3, takv.attr("os")).str(4, takv.attr("version")));
        }
        if (track != null) {
            d.msg(7, new Wire.Writer().dbl(1, Double.parseDouble(track.attr("speed")))
                    .dbl(2, Double.parseDouble(track.attr("course"))));
        }
        if (d.size() > 0) {
            ev.bytes(15, d.toByteArray());
        }
        ev.str(16, e.caveat).str(17, e.releasableTo);
        return new Wire.Writer().msg(2, ev).toByteArray();
    }

    /** Encodes a TakControl-only message. */
    public static byte[] encodeControl(int min, int max) {
        return new Wire.Writer().msg(1, new Wire.Writer().uint(1, min).uint(2, max)).toByteArray();
    }

    public static Message decode(byte[] data) {
        Wire.Reader r = new Wire.Reader(data);
        int min = 0;
        int max = 0;
        CotEvent ev = null;
        long sub = 0;
        long created = 0;
        while (r.next()) {
            switch (r.field) {
                case 1 -> {
                    Wire.Reader c = r.sub();
                    while (c.next()) {
                        if (c.field == 1 && c.wireType == Wire.VARINT) {
                            min = (int) c.varint();
                        } else if (c.field == 2 && c.wireType == Wire.VARINT) {
                            max = (int) c.varint();
                        } else {
                            c.skip();
                        }
                    }
                }
                case 2 -> ev = decodeEvent(r.sub());
                case 3 -> sub = r.varint();
                case 4 -> created = r.varint();
                default -> r.skip();
            }
        }
        return new Message(min, max, ev, sub, created);
    }

    private static CotEvent decodeEvent(Wire.Reader r) {
        CotEvent e = new CotEvent();
        e.hae = 0;
        e.ce = 0;
        e.le = 0;
        Xml detail = new Xml("detail");
        String xmlDetail = "";
        Xml[] parts = new Xml[8];
        while (r.next()) {
            switch (r.field) {
                case 1 -> e.type = r.string();
                case 2 -> e.access = r.string();
                case 3 -> e.qos = r.string();
                case 4 -> e.opex = r.string();
                case 5 -> e.uid = r.string();
                case 6 -> e.time = Instant.ofEpochMilli(r.varint());
                case 7 -> e.start = Instant.ofEpochMilli(r.varint());
                case 8 -> e.stale = Instant.ofEpochMilli(r.varint());
                case 9 -> e.how = r.string();
                case 10 -> e.lat = r.dbl();
                case 11 -> e.lon = r.dbl();
                case 12 -> e.hae = r.dbl();
                case 13 -> e.ce = r.dbl();
                case 14 -> e.le = r.dbl();
                case 15 -> {
                    Wire.Reader d = r.sub();
                    while (d.next()) {
                        switch (d.field) {
                            case 1 -> xmlDetail = d.string();
                            case 2 -> parts[2] = strings(d.sub(), "contact", "endpoint", "callsign");
                            case 3 -> parts[3] = strings(d.sub(), "__group", "name", "role");
                            case 4 -> parts[4] = strings(d.sub(), "precisionlocation", "geopointsrc", "altsrc");
                            case 5 -> {
                                Wire.Reader s = d.sub();
                                Xml st = new Xml("status");
                                long battery = 0;
                                while (s.next()) {
                                    if (s.field == 1 && s.wireType == Wire.VARINT) {
                                        battery = s.varint();
                                    } else {
                                        s.skip();
                                    }
                                }
                                st.attr("battery", battery);
                                parts[5] = st;
                            }
                            case 6 -> parts[6] = strings(d.sub(), "takv", "device", "platform", "os", "version");
                            case 7 -> {
                                Wire.Reader t = d.sub();
                                double speed = 0;
                                double course = 0;
                                while (t.next()) {
                                    if (t.field == 1) {
                                        speed = t.dbl();
                                    } else if (t.field == 2) {
                                        course = t.dbl();
                                    } else {
                                        t.skip();
                                    }
                                }
                                parts[7] = new Xml("track").attr("course", Double.toString(course))
                                        .attr("speed", Double.toString(speed));
                            }
                            default -> d.skip();
                        }
                    }
                }
                case 16 -> e.caveat = r.string();
                case 17 -> e.releasableTo = r.string();
                default -> r.skip();
            }
        }
        if (!xmlDetail.isEmpty()) {
            Xml parsed = Xml.parse("<detail>" + xmlDetail + "</detail>");
            detail.children.addAll(parsed.children);
            detail.text = parsed.text;
        }
        for (int k = 2; k < parts.length; k++) {
            if (parts[k] != null) {
                detail.add(parts[k]);
            }
        }
        e.detail = detail;
        if (e.uid.isEmpty()) {
            throw new Wire.WireException("event has no uid");
        }
        return e;
    }

    private static Xml strings(Wire.Reader r, String name, String... fields) {
        String[] vals = new String[fields.length];
        while (r.next()) {
            if (r.field >= 1 && r.field <= fields.length && r.wireType == Wire.BYTES) {
                vals[r.field - 1] = r.string();
            } else {
                r.skip();
            }
        }
        Xml el = new Xml(name);
        for (int k = 0; k < fields.length; k++) {
            if (vals[k] != null) {
                el.attr(fields[k], vals[k]);
            } else if (name.equals("contact") && fields[k].equals("callsign")) {
                el.attr("callsign", "");
            }
        }
        return el;
    }

    /** Frames a payload for a stream connection. */
    public static byte[] streamFrame(byte[] payload) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(payload.length + 6);
        o.write(MAGIC);
        o.writeBytes(Wire.varintBytes(payload.length));
        o.writeBytes(payload);
        return o.toByteArray();
    }

    /** Frames a payload for a UDP or multicast mesh datagram. */
    public static byte[] meshFrame(byte[] payload) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(payload.length + 3);
        o.write(MAGIC);
        o.write(VERSION);
        o.write(MAGIC);
        o.writeBytes(payload);
        return o.toByteArray();
    }

    /** Returns the payload of a mesh datagram, or null when it is not one. */
    public static byte[] meshPayload(byte[] dgram, int len) {
        if (len < 3 || (dgram[0] & 0xff) != MAGIC || (dgram[2] & 0xff) != MAGIC) {
            return null;
        }
        if (dgram[1] != VERSION) {
            return null;
        }
        return java.util.Arrays.copyOfRange(dgram, 3, len);
    }
}
