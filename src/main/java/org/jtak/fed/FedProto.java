package org.jtak.fed;

import org.jtak.cot.CotEvent;
import org.jtak.proto.Wire;
import org.jtak.util.Xml;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Encodes and decodes the length-prefixed FederatedEvent messages of server-to-server federation v1. */
public final class FedProto {
    public static final int CREATE = 1;
    public static final int DELETE = 4;

    private FedProto() {
    }

    /** A contact added or removed on the other server. */
    public record Contact(int operation, String uid, String callsign) {
    }

    /** One server a federated event has passed through. */
    public record Provenance(String serverId, String serverName) {
    }

    /** A decoded or outgoing federated event: either a CoT event, a contact change, or both. */
    public static final class Event {
        public CotEvent event;
        public Contact contact;
        public List<String> groups = new ArrayList<>();
        public List<Provenance> provenance = new ArrayList<>();
        public long maxHops;
        public long currentHops;
        public String feedUid = "";
        public List<String> missionGuids = new ArrayList<>();
    }

    // Field numbers of the federated event message and the small messages inside it.
    private static final class EventField {
        static final int EVENT = 1;
        static final int CONTACT = 2;
        static final int GROUP = 3;
        static final int PROVENANCE = 4;
        static final int HOPS = 5;
    }

    private static final class ContactField {
        static final int OPERATION = 1;
        static final int UID = 2;
        static final int CALLSIGN = 3;
    }

    private static final class ProvenanceField {
        static final int SERVER_ID = 1;
        static final int SERVER_NAME = 2;
    }

    private static final class HopsField {
        static final int MAX = 1;
        static final int CURRENT = 2;
    }

    /** The payload with its length in front as a four-byte big-endian number. */
    public static byte[] frame(byte[] payload) {
        return java.nio.ByteBuffer.allocate(Integer.BYTES + payload.length).putInt(payload.length).put(payload).array();
    }

    public static byte[] encode(Event f) {
        Wire.Writer w = new Wire.Writer();
        if (f.event != null) {
            w.msg(EventField.EVENT, geo(f.event, f.feedUid, f.missionGuids));
        }
        if (f.contact != null) {
            Wire.Writer c = new Wire.Writer();
            c.uint(ContactField.OPERATION, f.contact.operation());
            c.str(ContactField.UID, f.contact.uid());
            c.str(ContactField.CALLSIGN, f.contact.callsign());
            w.msg(EventField.CONTACT, c);
        }
        for (String g : f.groups) {
            w.str(EventField.GROUP, g);
        }
        for (Provenance p : f.provenance) {
            Wire.Writer pw = new Wire.Writer();
            pw.str(ProvenanceField.SERVER_ID, p.serverId());
            pw.str(ProvenanceField.SERVER_NAME, p.serverName());
            w.msg(EventField.PROVENANCE, pw);
        }
        if (f.maxHops > 0 || f.currentHops > 0) {
            Wire.Writer h = new Wire.Writer();
            h.uint(HopsField.MAX, f.maxHops);
            h.uint(HopsField.CURRENT, f.currentHops);
            w.msg(EventField.HOPS, h);
        }
        return w.toByteArray();
    }

    private static long millis(Instant t) {
        return t == null ? 0 : t.toEpochMilli();
    }

    private static double num(String s) {
        try {
            double d = Double.parseDouble(s);
            return Double.isFinite(d) ? d : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // Field numbers of the TAK federation protocol's event message.
    private static final class GeoField {
        static final int TIME = 1;
        static final int START = 2;
        static final int STALE = 3;
        static final int LAT = 4;
        static final int LON = 5;
        static final int HAE = 6;
        static final int CE = 7;
        static final int LE = 8;
        static final int UID = 9;
        static final int TYPE = 10;
        static final int HOW = 11;
        static final int OTHER_DETAIL = 12;
        static final int BATTERY = 13;
        static final int LOCATION_SOURCE = 14;
        static final int ALTITUDE_SOURCE = 15;
        static final int SPEED = 20;
        static final int COURSE = 21;
        static final int DEST_UID = 23;
        static final int DEST_CALLSIGN = 24;
        static final int FEED_UID = 25;
        static final int DEST_MISSION = 26;
        static final int ACCESS = 27;
        static final int CAVEAT = 28;
        static final int RELEASABLE_TO = 29;
        static final int MISSION_GUID = 31;
    }

    private static Wire.Writer geo(CotEvent e, String feedUid, List<String> missionGuids) {
        Wire.Writer w = new Wire.Writer();
        w.uint(GeoField.TIME, millis(e.time));
        w.uint(GeoField.START, millis(e.start));
        w.uint(GeoField.STALE, millis(e.stale));
        w.dbl(GeoField.LAT, e.lat);
        w.dbl(GeoField.LON, e.lon);
        w.dbl(GeoField.HAE, e.hae);
        w.dbl(GeoField.CE, e.ce);
        w.dbl(GeoField.LE, e.le);
        w.str(GeoField.UID, e.uid);
        w.str(GeoField.TYPE, e.type);
        w.str(GeoField.HOW, e.how);
        Xml d = Xml.parse(e.detail.toString());
        double speed = 0;
        double course = 0;
        long battery = 0;
        Xml track = d.child("track");
        if (track != null && !track.attr("speed").isEmpty() && !track.attr("course").isEmpty()) {
            speed = num(track.attr("speed"));
            course = num(track.attr("course"));
            d.remove("track");
        }
        Xml status = d.child("status");
        if (status != null && !status.attr("battery").isEmpty() && status.attr("readiness").isEmpty()) {
            battery = (long) num(status.attr("battery"));
            d.remove("status");
        }
        String ploc = "";
        String palt = "";
        Xml pl = d.child("precisionlocation");
        if (pl != null && !pl.attr("geopointsrc").isEmpty() && !pl.attr("altsrc").isEmpty()) {
            ploc = pl.attr("geopointsrc");
            palt = pl.attr("altsrc");
            d.remove("precisionlocation");
        }
        w.str(GeoField.OTHER_DETAIL, d.toString());
        w.uint(GeoField.BATTERY, battery);
        w.str(GeoField.LOCATION_SOURCE, ploc);
        w.str(GeoField.ALTITUDE_SOURCE, palt);
        w.dbl(GeoField.SPEED, speed);
        w.dbl(GeoField.COURSE, course);
        for (CotEvent.Dest dest : e.destinations()) {
            if (!dest.uid.isEmpty()) {
                w.str(GeoField.DEST_UID, dest.uid);
            } else if (!dest.callsign.isEmpty()) {
                w.str(GeoField.DEST_CALLSIGN, dest.callsign);
            } else if (!dest.mission.isEmpty()) {
                w.str(GeoField.DEST_MISSION, dest.mission);
            }
        }
        w.str(GeoField.FEED_UID, feedUid == null ? "" : feedUid);
        w.str(GeoField.ACCESS, e.access);
        w.str(GeoField.CAVEAT, e.caveat);
        w.str(GeoField.RELEASABLE_TO, e.releasableTo);
        if (missionGuids != null) {
            for (String g : missionGuids) {
                w.str(GeoField.MISSION_GUID, g);
            }
        }
        return w;
    }

    public static Event decode(byte[] b) {
        Event f = new Event();
        Wire.Reader r = new Wire.Reader(b);
        while (r.next()) {
            switch (r.field) {
                case EventField.EVENT -> decodeGeo(r.sub(), f);
                case EventField.CONTACT -> {
                    Wire.Reader c = r.sub();
                    int op = 0;
                    String uid = "";
                    String cs = "";
                    while (c.next()) {
                        switch (c.field) {
                            case ContactField.OPERATION -> op = (int) c.varint();
                            case ContactField.UID -> uid = c.string();
                            case ContactField.CALLSIGN -> cs = c.string();
                            default -> c.skip();
                        }
                    }
                    f.contact = new Contact(op, uid, cs);
                }
                case EventField.GROUP -> f.groups.add(r.string());
                case EventField.PROVENANCE -> {
                    Wire.Reader p = r.sub();
                    String id = "";
                    String name = "";
                    while (p.next()) {
                        switch (p.field) {
                            case ProvenanceField.SERVER_ID -> id = p.string();
                            case ProvenanceField.SERVER_NAME -> name = p.string();
                            default -> p.skip();
                        }
                    }
                    f.provenance.add(new Provenance(id, name));
                }
                case EventField.HOPS -> {
                    Wire.Reader h = r.sub();
                    while (h.next()) {
                        switch (h.field) {
                            case HopsField.MAX -> f.maxHops = h.varint();
                            case HopsField.CURRENT -> f.currentHops = h.varint();
                            default -> h.skip();
                        }
                    }
                }
                default -> r.skip();
            }
        }
        return f;
    }

    private static Instant time(long ms) {
        return Instant.ofEpochMilli(Math.max(0, ms));
    }

    private static double finite(double v, double def) {
        return Double.isFinite(v) ? v : def;
    }

    private static void decodeGeo(Wire.Reader r, Event f) {
        CotEvent e = new CotEvent();
        GeoExtras extras = new GeoExtras();
        boolean hae = false;
        boolean ce = false;
        boolean le = false;
        while (r.next()) {
            switch (r.field) {
                case GeoField.TIME -> e.time = time(r.varint());
                case GeoField.START -> e.start = time(r.varint());
                case GeoField.STALE -> e.stale = time(r.varint());
                case GeoField.LAT -> e.lat = finite(r.dbl(), 0);
                case GeoField.LON -> e.lon = finite(r.dbl(), 0);
                case GeoField.HAE -> {
                    e.hae = finite(r.dbl(), CotEvent.UNKNOWN);
                    hae = true;
                }
                case GeoField.CE -> {
                    e.ce = finite(r.dbl(), CotEvent.UNKNOWN);
                    ce = true;
                }
                case GeoField.LE -> {
                    e.le = finite(r.dbl(), CotEvent.UNKNOWN);
                    le = true;
                }
                case GeoField.UID -> e.uid = r.string();
                case GeoField.TYPE -> e.type = r.string();
                case GeoField.HOW -> e.how = r.string();
                case GeoField.OTHER_DETAIL -> extras.detail = r.string();
                case GeoField.BATTERY -> extras.battery = (int) r.varint();
                case GeoField.LOCATION_SOURCE -> extras.locationSource = r.string();
                case GeoField.ALTITUDE_SOURCE -> extras.altitudeSource = r.string();
                case GeoField.SPEED -> extras.speed = finite(r.dbl(), 0);
                case GeoField.COURSE -> extras.course = finite(r.dbl(), 0);
                case GeoField.DEST_UID -> extras.uids.add(r.string());
                case GeoField.DEST_CALLSIGN -> extras.callsigns.add(r.string());
                case GeoField.FEED_UID -> f.feedUid = r.string();
                case GeoField.DEST_MISSION -> extras.missions.add(r.string());
                case GeoField.ACCESS -> e.access = r.string();
                case GeoField.CAVEAT -> e.caveat = r.string();
                case GeoField.RELEASABLE_TO -> e.releasableTo = r.string();
                case GeoField.MISSION_GUID -> f.missionGuids.add(r.string());
                default -> r.skip();
            }
        }
        if (!hae) {
            e.hae = 0;
        }
        if (!ce) {
            e.ce = 0;
        }
        if (!le) {
            e.le = 0;
        }
        if (e.uid.isEmpty() || e.type.isEmpty()) {
            throw new Wire.WireException("a federated event needs a uid and a type");
        }
        e.detail = extras.toXml();
        f.event = e;
    }

    /** The parts of a federated event that become its CoT detail. */
    private static final class GeoExtras {
        String detail = "";
        long battery = 0;
        String locationSource = "";
        String altitudeSource = "";
        double speed = 0;
        double course = 0;
        final List<String> uids = new ArrayList<>();
        final List<String> callsigns = new ArrayList<>();
        final List<String> missions = new ArrayList<>();

        Xml toXml() {
            Xml d = new Xml("detail");
            if (!detail.isBlank()) {
                try {
                    Xml n = Xml.parse(detail);
                    if (n.name.equals("detail")) {
                        d = n;
                    } else {
                        d.add(n);
                    }
                } catch (Xml.XmlException ex) {
                    d = new Xml("detail");
                }
            }
            if (d.child("track") == null) {
                d.add("track").attr("speed", fmt(speed)).attr("course", fmt(course));
            }
            if (d.child("status") == null && battery > 0) {
                d.add("status").attr("battery", Long.toString(battery));
            }
            if (d.child("precisionlocation") == null && (!locationSource.isEmpty() || !altitudeSource.isEmpty())) {
                Xml pl = d.add("precisionlocation");
                if (!locationSource.isEmpty()) {
                    pl.attr("geopointsrc", locationSource);
                }
                if (!altitudeSource.isEmpty()) {
                    pl.attr("altsrc", altitudeSource);
                }
            }
            if (d.child("marti") == null && (!uids.isEmpty() || !callsigns.isEmpty() || !missions.isEmpty())) {
                Xml marti = d.add("marti");
                for (String u : uids) {
                    marti.add("dest").attr("uid", u);
                }
                for (String c : callsigns) {
                    marti.add("dest").attr("callsign", c);
                }
                for (String m : missions) {
                    marti.add("dest").attr("mission", m);
                }
            }
            return d;
        }
    }

    private static String fmt(double v) {
        return v == Math.rint(v) && Math.abs(v) < 1e15 ? Long.toString((long) v) : Double.toString(v);
    }
}
