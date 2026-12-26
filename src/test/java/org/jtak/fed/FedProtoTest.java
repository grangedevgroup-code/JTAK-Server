package org.jtak.fed;

import java.util.List;
import org.jtak.cot.CotEvent;
import org.jtak.proto.Wire;
import org.jtak.util.Xml;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Events as partner servers send them, with every field, unknown fields and damaged values. */
class FedProtoTest {
    private static final int UNKNOWN_FIELD = 200;
    private static final int TYPE = 10;
    private static final int UID = 9;

    private static FedProto.Event event(String detail) {
        FedProto.Event f = new FedProto.Event();
        f.event = CotEvent.create("unit", "a-f-G", 60);
        f.event.detail = Xml.parse("<detail>" + detail + "</detail>");
        return f;
    }

    private static FedProto.Event copy(FedProto.Event f) {
        return FedProto.decode(FedProto.encode(f));
    }

    @Test
    void everyFieldIsKept() {
        FedProto.Event f = event("<track speed=\"1.5\" course=\"90\"/><status battery=\"42\"/><precisionlocation geopointsrc=\"GPS\" altsrc=\"DTED0\"/>"
                + "<marti><dest uid=\"u1\"/><dest callsign=\"ALPHA\"/><dest mission=\"rescue\"/></marti><remarks>hi</remarks>");
        f.event.access = "Unclassified";
        f.event.caveat = "FOUO";
        f.event.releasableTo = "USA";
        f.feedUid = "feed-1";
        f.missionGuids = List.of("g1", "g2");
        f.groups = List.of("Red");
        f.provenance = List.of(new FedProto.Provenance("id", "name"));
        f.contact = new FedProto.Contact(1, "unit", "ALPHA");
        f.maxHops = 4;
        f.currentHops = 1;
        FedProto.Event got = copy(f);
        assertEquals(List.of("Unclassified", "FOUO", "USA"), List.of(got.event.access, got.event.caveat, got.event.releasableTo));
        assertEquals("feed-1", got.feedUid);
        assertEquals(f.missionGuids, got.missionGuids);
        assertEquals(f.groups, got.groups);
        assertEquals(f.provenance, got.provenance);
        assertEquals(f.contact, got.contact);
        assertEquals(List.of(4L, 1L), List.of(got.maxHops, got.currentHops));
        Xml d = got.event.detail;
        assertEquals("42", d.child("status").attr("battery"));
        assertEquals("GPS/DTED0", d.child("precisionlocation").attr("geopointsrc") + "/" + d.child("precisionlocation").attr("altsrc"));
        assertEquals("1.5/90", d.child("track").attr("speed") + "/" + d.child("track").attr("course"));
        assertEquals(3, d.child("marti").all("dest").size());
        assertEquals("hi", d.child("remarks").text);
    }

    @Test
    void addressesOutsideTheDetailAreAddedToIt() {
        Wire.Writer geo = new Wire.Writer().str(UID, "unit").str(TYPE, "a-f-G").str(12, "<remarks>hi</remarks>")
                .str(23, "u1").str(24, "ALPHA").str(26, "rescue").str(14, "GPS").uint(13, 9).uint(UNKNOWN_FIELD, 1);
        Wire.Writer extra = new Wire.Writer().uint(UNKNOWN_FIELD, 1);
        byte[] whole = new Wire.Writer().msg(1, geo).msg(2, extra).msg(4, extra).msg(5, extra).str(UNKNOWN_FIELD, "x").toByteArray();
        CotEvent got = FedProto.decode(whole).event;
        assertEquals("hi", got.detail.child("remarks").text);
        assertEquals(List.of("u1", "ALPHA", "rescue"), got.detail.child("marti").children.stream().map(x -> x.attr("uid") + x.attr("callsign") + x.attr("mission")).toList());
        assertEquals("GPS", got.detail.child("precisionlocation").attr("geopointsrc"));
        assertEquals("9", got.detail.child("status").attr("battery"));
        assertEquals(List.of(0.0, 0.0, 0.0), List.of(got.hae, got.ce, got.le));
    }

    @Test
    void oddValuesDoNotBreakAnEvent() {
        FedProto.Event f = event("<track speed=\"fast\" course=\"NaN\"/><status battery=\"low\"/>");
        f.event.lat = Double.NaN;
        CotEvent got = copy(f).event;
        assertEquals(0.0, got.lat);
        assertEquals("0/0", got.detail.child("track").attr("speed") + "/" + got.detail.child("track").attr("course"));
        assertNull(got.detail.child("status"), "a battery level that is not a number is left out");
        byte[] damaged = new Wire.Writer().msg(1, new Wire.Writer().str(UID, "unit").str(TYPE, "a-f-G").str(12, "<detail><broken")).toByteArray();
        assertEquals(1, FedProto.decode(damaged).event.detail.children.size());
    }

    @Test
    void anEventNeedsAnIdAndAType() {
        for (Wire.Writer geo : List.of(new Wire.Writer().str(UID, "unit"), new Wire.Writer().str(TYPE, "a-f-G"))) {
            byte[] sent = new Wire.Writer().msg(1, geo).toByteArray();
            assertThrows(Wire.WireException.class, () -> FedProto.decode(sent));
        }
    }

    @Test
    void whatASmallFieldCannotHoldStaysInTheDetail() {
        for (String kept : List.of("<track speed=\"5\"/>", "<track course=\"5\"/>", "<status battery=\"5\" readiness=\"true\"/>", "<status readiness=\"true\"/>",
                "<precisionlocation altsrc=\"GPS\"/>", "<precisionlocation geopointsrc=\"GPS\"/>")) {
            Xml sent = Xml.parse(kept);
            Xml got = copy(event(kept)).event.detail.child(sent.name);
            assertEquals(sent.attrs, got.attrs, kept);
        }
        assertEquals(List.of("track"), copy(event("")).event.detail.children.stream().map(c -> c.name).toList());
    }

    @Test
    void anEmptyBatteryReachesThePartner() {
        for (String level : List.of("0", "1", "100")) {
            assertEquals(level, copy(event("<status battery=\"" + level + "\"/>")).event.detail.child("status").attr("battery"));
        }
    }

    @Test
    void partsSentTwiceAreTakenFromTheDetail() {
        Wire.Writer geo = new Wire.Writer().str(UID, "unit").str(TYPE, "a-f-G").uint(13, 9).str(14, "GPS").str(23, "u1")
                .str(12, "<detail><track speed='1' course='2'/><status readiness='true'/><precisionlocation altsrc='X'/><marti><dest uid='u2'/></marti></detail>");
        Xml detail = FedProto.decode(new Wire.Writer().msg(1, geo).toByteArray()).event.detail;
        assertEquals(List.of("1", "", "X", "u2"), List.of(detail.child("track").attr("speed"), detail.child("status").attr("battery"),
                detail.child("precisionlocation").attr("altsrc"), detail.child("marti").child("dest").attr("uid")));
        for (int field : new int[] {23, 24, 26}) {
            Wire.Writer one = new Wire.Writer().str(UID, "unit").str(TYPE, "a-f-G").str(field, "x").str(15, "DTED");
            Xml only = FedProto.decode(new Wire.Writer().msg(1, one).toByteArray()).event.detail;
            assertEquals(1, only.child("marti").children.size());
            assertEquals("DTED", only.child("precisionlocation").attr("altsrc"));
        }
    }

    @Test
    void theNumberOfHopsIsOnlySentWhenThereIsOne() {
        FedProto.Event f = event("");
        for (long[] hops : new long[][] {{0, 0}, {3, 0}, {0, 2}}) {
            f.maxHops = hops[0];
            f.currentHops = hops[1];
            FedProto.Event got = copy(f);
            assertEquals(List.of(hops[0], hops[1]), List.of(got.maxHops, got.currentHops));
        }
    }
}
