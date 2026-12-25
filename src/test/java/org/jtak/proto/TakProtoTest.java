package org.jtak.proto;

import java.util.List;
import org.jtak.cot.CotEvent;
import org.jtak.util.Xml;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The binary event format, with every field, unknown fields and damaged values. */
class TakProtoTest {
    private static final int EVENT = 2;
    private static final int UNKNOWN_FIELD = 200;

    private static CotEvent event(String detail) {
        CotEvent e = CotEvent.create("unit", "a-f-G", 60);
        e.detail = Xml.parse("<detail>" + detail + "</detail>");
        return e;
    }

    private static CotEvent copy(CotEvent e) {
        return TakProto.decode(TakProto.encodeEvent(e)).event();
    }

    @Test
    void everyHeaderFieldIsKept() {
        CotEvent e = event("");
        e.access = "Unclassified";
        e.qos = "5-r-d";
        e.opex = "e-exercise";
        e.caveat = "FOUO";
        e.releasableTo = "USA";
        CotEvent got = copy(e);
        assertEquals(List.of(e.access, e.qos, e.opex, e.caveat, e.releasableTo), List.of(got.access, got.qos, got.opex, got.caveat, got.releasableTo));
    }

    @Test
    void detailsThatDoNotFitTheShortFormsStayAsXml() {
        for (String detail : new String[] {
            "<precisionlocation geopointsrc=\"GPS\" altsrc=\"DTED0\"/>",
            "<status battery=\"full\"/>", "<status battery=\"\"/>", "<status battery=\"1234567890\"/>", "<status battery=\"5\" readiness=\"true\"/>",
            "<track speed=\"fast\" course=\"1.0\"/>", "<track speed=\"1\" course=\"1.0\"/>",
            "<contact endpoint=\"x\"/>", "<takv device=\"a\" platform=\"b\" os=\"c\" version=\"d\"><more/></takv>",
            "<__group name=\"Red\" role=\"HQ\"/><__group name=\"Blue\" role=\"Medic\"/>"}) {
            assertEquals(Xml.parse("<detail>" + detail + "</detail>").children.size(), copy(event(detail)).detail.children.size(), detail);
            for (Xml child : event(detail).detail.children) {
                assertTrue(copy(event(detail)).detail.all(child.name).stream().anyMatch(got -> got.attrs.equals(child.attrs)), detail);
            }
        }
    }

    @Test
    void valuesThatAreNotNumbersAreReplaced() {
        for (double bad : new double[] {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            CotEvent e = event("");
            e.lat = bad;
            e.lon = bad;
            e.hae = bad;
            e.ce = bad;
            e.le = bad;
            CotEvent got = copy(e);
            assertEquals(List.of(0.0, 0.0), List.of(got.lat, got.lon));
            assertEquals(List.of(CotEvent.UNKNOWN, CotEvent.UNKNOWN, CotEvent.UNKNOWN), List.of(got.hae, got.ce, got.le));
        }
    }

    @Test
    void fieldsFromNewerProgramsAreSkipped() {
        Wire.Writer extra = new Wire.Writer().uint(UNKNOWN_FIELD, 1).dbl(UNKNOWN_FIELD, 2).str(UNKNOWN_FIELD, "x");
        Wire.Writer small = new Wire.Writer().uint(UNKNOWN_FIELD, 1).uint(1, 7);
        Wire.Writer detail = new Wire.Writer().str(UNKNOWN_FIELD, "x").msg(2, small).msg(5, small).msg(7, small);
        Wire.Writer event = new Wire.Writer().str(1, "a-f-G").str(5, "unit").msg(15, detail).str(UNKNOWN_FIELD, "x");
        Wire.Writer control = new Wire.Writer().uint(UNKNOWN_FIELD, 1).uint(1, 1);
        byte[] whole = new Wire.Writer().msg(1, control).msg(EVENT, event).uint(3, 111).uint(4, 222).msg(UNKNOWN_FIELD, extra).toByteArray();
        TakProto.Message m = TakProto.decode(whole);
        assertEquals("unit", m.event().uid);
        assertEquals(List.of(111L, 222L), List.of(m.submissionTime(), m.creationTime()));
        assertEquals("7", m.event().detail.child("status").attr("battery"));
        assertEquals("", m.event().detail.child("contact").attr("callsign"));
    }

    @Test
    void damagedMessagesAreRefused() {
        byte[] whole = TakProto.encodeEvent(event("<status battery=\"5\"/>"));
        for (int length = 1; length < whole.length; length++) {
            byte[] part = java.util.Arrays.copyOf(whole, length);
            assertThrows(Wire.WireException.class, () -> TakProto.decode(part), "the first " + part.length + " bytes");
        }
    }

    @Test
    void onlyMeshPacketsOfThisVersionAreOpened() {
        byte magic = (byte) 0xbf;
        assertArrayEquals(new byte[] {7}, TakProto.meshPayload(new byte[] {magic, 1, magic, 7, 9}, 4));
        for (byte[] other : new byte[][] {{magic, 1}, {magic, 2, magic, 7}, {magic, 1, 0, 7}, {'<', 'e', 'v', 'e'}}) {
            assertNull(TakProto.meshPayload(other, other.length));
        }
    }
}
