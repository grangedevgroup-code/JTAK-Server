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

    public static byte[] frame(byte[] payload) {
        int n = payload.length;
        byte[] out = new byte[n + 4];
        out[0] = (byte) (n >>> 24);
        out[1] = (byte) (n >>> 16);
        out[2] = (byte) (n >>> 8);
        out[3] = (byte) n;
        System.arraycopy(payload, 0, out, 4, n);
        return out;
    }

    public static byte[] encode(Event f) {
        Wire.Writer w = new Wire.Writer();
        if (f.event != null) {
            w.msg(1, geo(f.event, f.feedUid, f.missionGuids));
        }
        if (f.contact != null) {
            Wire.Writer c = new Wire.Writer();
            c.uint(1, f.contact.operation());
            c.str(2, f.contact.uid());
            c.str(3, f.contact.callsign());
            w.msg(2, c);
        }
        for (String g : f.groups) {
            w.str(3, g);
        }
        for (Provenance p : f.provenance) {
            Wire.Writer pw = new Wire.Writer();
            pw.str(1, p.serverId());
            pw.str(2, p.serverName());
            w.msg(4, pw);
        }
        if (f.maxHops > 0 || f.currentHops > 0) {
            Wire.Writer h = new Wire.Writer();
            h.uint(1, f.maxHops);
            h.uint(2, f.currentHops);
            w.msg(5, h);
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

    private static Wire.Writer geo(CotEvent e, String feedUid, List<String> missionGuids) {
        Wire.Writer w = new Wire.Writer();
        w.uint(1, millis(e.time));
        w.uint(2, millis(e.start));
        w.uint(3, millis(e.stale));
        w.dbl(4, e.lat);
        w.dbl(5, e.lon);
        w.dbl(6, e.hae);
        w.dbl(7, e.ce);
        w.dbl(8, e.le);
        w.str(9, e.uid);
        w.str(10, e.type);
        w.str(11, e.how);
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
        w.str(12, d.toString());
        w.uint(13, battery);
        w.str(14, ploc);
        w.str(15, palt);
        w.dbl(20, speed);
        w.dbl(21, course);
        for (CotEvent.Dest dest : e.destinations()) {
            if (!dest.uid.isEmpty()) {
                w.str(23, dest.uid);
            } else if (!dest.callsign.isEmpty()) {
                w.str(24, dest.callsign);
            } else if (!dest.mission.isEmpty()) {
                w.str(26, dest.mission);
            }
        }
        w.str(25, feedUid == null ? "" : feedUid);
        w.str(27, e.access);
        w.str(28, e.caveat);
        w.str(29, e.releasableTo);
        if (missionGuids != null) {
            for (String g : missionGuids) {
                w.str(31, g);
            }
        }
        return w;
    }

    public static Event decode(byte[] b) {
        Event f = new Event();
        Wire.Reader r = new Wire.Reader(b);
        while (r.next()) {
            switch (r.field) {
                case 1 -> decodeGeo(r.sub(), f);
                case 2 -> {
                    Wire.Reader c = r.sub();
                    int op = 0;
                    String uid = "";
                    String cs = "";
                    while (c.next()) {
                        switch (c.field) {
                            case 1 -> op = (int) c.varint();
                            case 2 -> uid = c.string();
                            case 3 -> cs = c.string();
                            default -> c.skip();
                        }
                    }
                    f.contact = new Contact(op, uid, cs);
                }
                case 3 -> f.groups.add(r.string());
                case 4 -> {
                    Wire.Reader p = r.sub();
                    String id = "";
                    String name = "";
                    while (p.next()) {
                        switch (p.field) {
                            case 1 -> id = p.string();
                            case 2 -> name = p.string();
                            default -> p.skip();
                        }
                    }
                    f.provenance.add(new Provenance(id, name));
                }
                case 5 -> {
                    Wire.Reader h = r.sub();
                    while (h.next()) {
                        switch (h.field) {
                            case 1 -> f.maxHops = h.varint();
                            case 2 -> f.currentHops = h.varint();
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
        String other = "";
        long battery = 0;
        String ploc = "";
        String palt = "";
        double speed = 0;
        double course = 0;
        boolean hae = false;
        boolean ce = false;
        boolean le = false;
        List<String> ptpUids = new ArrayList<>();
        List<String> ptpCallsigns = new ArrayList<>();
        List<String> missions = new ArrayList<>();
        while (r.next()) {
            switch (r.field) {
                case 1 -> e.time = time(r.varint());
                case 2 -> e.start = time(r.varint());
                case 3 -> e.stale = time(r.varint());
                case 4 -> e.lat = finite(r.dbl(), 0);
                case 5 -> e.lon = finite(r.dbl(), 0);
                case 6 -> {
                    e.hae = finite(r.dbl(), CotEvent.UNKNOWN);
                    hae = true;
                }
                case 7 -> {
                    e.ce = finite(r.dbl(), CotEvent.UNKNOWN);
                    ce = true;
                }
                case 8 -> {
                    e.le = finite(r.dbl(), CotEvent.UNKNOWN);
                    le = true;
                }
                case 9 -> e.uid = r.string();
                case 10 -> e.type = r.string();
                case 11 -> e.how = r.string();
                case 12 -> other = r.string();
                case 13 -> battery = (int) r.varint();
                case 14 -> ploc = r.string();
                case 15 -> palt = r.string();
                case 20 -> speed = finite(r.dbl(), 0);
                case 21 -> course = finite(r.dbl(), 0);
                case 23 -> ptpUids.add(r.string());
                case 24 -> ptpCallsigns.add(r.string());
                case 25 -> f.feedUid = r.string();
                case 26 -> missions.add(r.string());
                case 27 -> e.access = r.string();
                case 28 -> e.caveat = r.string();
                case 29 -> e.releasableTo = r.string();
                case 31 -> f.missionGuids.add(r.string());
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
        Xml d = new Xml("detail");
        if (!other.isBlank()) {
            try {
                Xml n = Xml.parse(other);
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
        if (d.child("precisionlocation") == null && (!ploc.isEmpty() || !palt.isEmpty())) {
            Xml pl = d.add("precisionlocation");
            if (!ploc.isEmpty()) {
                pl.attr("geopointsrc", ploc);
            }
            if (!palt.isEmpty()) {
                pl.attr("altsrc", palt);
            }
        }
        if (d.child("marti") == null && (!ptpUids.isEmpty() || !ptpCallsigns.isEmpty() || !missions.isEmpty())) {
            Xml marti = d.add("marti");
            for (String u : ptpUids) {
                marti.add("dest").attr("uid", u);
            }
            for (String c : ptpCallsigns) {
                marti.add("dest").attr("callsign", c);
            }
            for (String m : missions) {
                marti.add("dest").attr("mission", m);
            }
        }
        e.detail = d;
        f.event = e;
    }

    private static String fmt(double v) {
        return v == Math.rint(v) && Math.abs(v) < 1e15 ? Long.toString((long) v) : Double.toString(v);
    }
}
