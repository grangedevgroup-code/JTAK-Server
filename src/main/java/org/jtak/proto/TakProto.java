package org.jtak.proto;

import org.jtak.cot.CotEvent;
import org.jtak.util.Xml;

import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

/** Converts CoT events to and from TAK protocol version 1 messages. */
public final class TakProto {

    // Field numbers of the TAK protocol messages, one class per message.
    private static final class TakMessageField {
        static final int TAK_CONTROL = 1;
        static final int COT_EVENT = 2;
        static final int SUBMISSION_TIME = 3;
        static final int CREATION_TIME = 4;
    }

    private static final class TakControlField {
        static final int MIN_VERSION = 1;
        static final int MAX_VERSION = 2;
    }

    private static final class CotEventField {
        static final int TYPE = 1;
        static final int ACCESS = 2;
        static final int QOS = 3;
        static final int OPEX = 4;
        static final int UID = 5;
        static final int SEND_TIME = 6;
        static final int START = 7;
        static final int STALE = 8;
        static final int HOW = 9;
        static final int LAT = 10;
        static final int LON = 11;
        static final int HAE = 12;
        static final int CE = 13;
        static final int LE = 14;
        static final int DETAIL = 15;
        static final int CAVEAT = 16;
        static final int RELEASABLE_TO = 17;
    }

    private static final class DetailField {
        static final int XML = 1;
        static final int CONTACT = 2;
        static final int GROUP = 3;
        static final int PRECISION_LOCATION = 4;
        static final int STATUS = 5;
        static final int TAKV = 6;
        static final int TRACK = 7;
    }

    private static final class ContactField {
        static final int ENDPOINT = 1;
        static final int CALLSIGN = 2;
    }

    private static final class GroupField {
        static final int NAME = 1;
        static final int ROLE = 2;
    }

    private static final class PrecisionField {
        static final int GEOPOINT_SOURCE = 1;
        static final int ALTITUDE_SOURCE = 2;
    }

    private static final class StatusField {
        static final int BATTERY = 1;
    }

    private static final class TakvField {
        static final int DEVICE = 1;
        static final int PLATFORM = 2;
        static final int OS = 3;
        static final int VERSION = 4;
    }

    private static final class TrackField {
        static final int SPEED = 1;
        static final int COURSE = 2;
    }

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
        ev.str(CotEventField.TYPE, e.type)
                .str(CotEventField.ACCESS, e.access)
                .str(CotEventField.QOS, e.qos)
                .str(CotEventField.OPEX, e.opex)
                .str(CotEventField.UID, e.uid)
                .uint(CotEventField.SEND_TIME, e.time.toEpochMilli())
                .uint(CotEventField.START, e.start.toEpochMilli())
                .uint(CotEventField.STALE, e.stale.toEpochMilli())
                .str(CotEventField.HOW, e.how)
                .dbl(CotEventField.LAT, e.lat)
                .dbl(CotEventField.LON, e.lon)
                .dbl(CotEventField.HAE, e.hae)
                .dbl(CotEventField.CE, e.ce)
                .dbl(CotEventField.LE, e.le);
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
        d.str(DetailField.XML, xml.toString());
        if (contact != null) {
            d.msg(
                    DetailField.CONTACT,
                    new Wire.Writer()
                            .str(ContactField.ENDPOINT, contact.attr("endpoint"))
                            .str(ContactField.CALLSIGN, contact.attr("callsign")));
        }
        if (group != null) {
            d.msg(
                    DetailField.GROUP,
                    new Wire.Writer()
                            .str(GroupField.NAME, group.attr("name"))
                            .str(GroupField.ROLE, group.attr("role")));
        }
        if (precision != null) {
            d.msg(
                    DetailField.PRECISION_LOCATION,
                    new Wire.Writer()
                            .str(PrecisionField.GEOPOINT_SOURCE, precision.attr("geopointsrc"))
                            .str(PrecisionField.ALTITUDE_SOURCE, precision.attr("altsrc")));
        }
        if (status != null) {
            d.msg(DetailField.STATUS, new Wire.Writer().uint(StatusField.BATTERY, Long.parseLong(status.attr("battery"))));
        }
        if (takv != null) {
            d.msg(
                    DetailField.TAKV,
                    new Wire.Writer()
                            .str(TakvField.DEVICE, takv.attr("device"))
                            .str(TakvField.PLATFORM, takv.attr("platform"))
                            .str(TakvField.OS, takv.attr("os"))
                            .str(TakvField.VERSION, takv.attr("version")));
        }
        if (track != null) {
            d.msg(DetailField.TRACK, new Wire.Writer().dbl(TrackField.SPEED, Double.parseDouble(track.attr("speed")))
                    .dbl(TrackField.COURSE, Double.parseDouble(track.attr("course"))));
        }
        if (d.size() > 0) {
            ev.bytes(CotEventField.DETAIL, d.toByteArray());
        }
        ev.str(CotEventField.CAVEAT, e.caveat).str(CotEventField.RELEASABLE_TO, e.releasableTo);
        return new Wire.Writer().msg(TakMessageField.COT_EVENT, ev).toByteArray();
    }

    /** Encodes a TakControl-only message. */
    public static byte[] encodeControl(int min, int max) {
        return new Wire.Writer()
                .msg(
                        TakMessageField.TAK_CONTROL,
                        new Wire.Writer()
                                .uint(TakControlField.MIN_VERSION, min)
                                .uint(TakControlField.MAX_VERSION, max))
                .toByteArray();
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
                case TakMessageField.TAK_CONTROL -> {
                    Wire.Reader c = r.sub();
                    while (c.next()) {
                        if (c.field == TakControlField.MIN_VERSION && c.wireType == Wire.VARINT) {
                            min = (int) c.varint();
                        } else if (c.field == TakControlField.MAX_VERSION && c.wireType == Wire.VARINT) {
                            max = (int) c.varint();
                        } else {
                            c.skip();
                        }
                    }
                }
                case TakMessageField.COT_EVENT -> ev = decodeEvent(r.sub());
                case TakMessageField.SUBMISSION_TIME -> sub = r.varint();
                case TakMessageField.CREATION_TIME -> created = r.varint();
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
                case CotEventField.TYPE -> e.type = r.string();
                case CotEventField.ACCESS -> e.access = r.string();
                case CotEventField.QOS -> e.qos = r.string();
                case CotEventField.OPEX -> e.opex = r.string();
                case CotEventField.UID -> e.uid = r.string();
                case CotEventField.SEND_TIME -> e.time = Instant.ofEpochMilli(r.varint());
                case CotEventField.START -> e.start = Instant.ofEpochMilli(r.varint());
                case CotEventField.STALE -> e.stale = Instant.ofEpochMilli(r.varint());
                case CotEventField.HOW -> e.how = r.string();
                case CotEventField.LAT -> e.lat = r.dbl();
                case CotEventField.LON -> e.lon = r.dbl();
                case CotEventField.HAE -> e.hae = r.dbl();
                case CotEventField.CE -> e.ce = r.dbl();
                case CotEventField.LE -> e.le = r.dbl();
                case CotEventField.DETAIL -> {
                    Wire.Reader d = r.sub();
                    while (d.next()) {
                        switch (d.field) {
                            case DetailField.XML -> xmlDetail = d.string();
                            case DetailField.CONTACT -> parts[DetailField.CONTACT] = strings(d.sub(), "contact", "endpoint", "callsign");
                            case DetailField.GROUP -> parts[DetailField.GROUP] = strings(d.sub(), "__group", "name", "role");
                            case DetailField.PRECISION_LOCATION ->
                                    parts[DetailField.PRECISION_LOCATION] =
                                            strings(
                                                    d.sub(),
                                                    "precisionlocation",
                                                    "geopointsrc",
                                                    "altsrc");
                            case DetailField.STATUS -> parts[DetailField.STATUS] = status(d.sub());
                            case DetailField.TAKV -> parts[DetailField.TAKV] = strings(d.sub(), "takv", "device", "platform", "os", "version");
                            case DetailField.TRACK -> parts[DetailField.TRACK] = track(d.sub());
                            default -> d.skip();
                        }
                    }
                }
                case CotEventField.CAVEAT -> e.caveat = r.string();
                case CotEventField.RELEASABLE_TO -> e.releasableTo = r.string();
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

    /** Decodes the status detail, which carries only the battery level. */
    private static Xml status(Wire.Reader s) {
        long battery = 0;
        while (s.next()) {
            if (s.field == StatusField.BATTERY && s.wireType == Wire.VARINT) {
                battery = s.varint();
            } else {
                s.skip();
            }
        }
        return new Xml("status").attr("battery", battery);
    }

    /** Decodes the track detail with its speed and course. */
    private static Xml track(Wire.Reader t) {
        double speed = 0;
        double course = 0;
        while (t.next()) {
            if (t.field == TrackField.SPEED) {
                speed = t.dbl();
            } else if (t.field == TrackField.COURSE) {
                course = t.dbl();
            } else {
                t.skip();
            }
        }
        return new Xml("track").attr("course", Double.toString(course)).attr("speed", Double.toString(speed));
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
