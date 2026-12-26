package org.jtak.cot;

import java.time.Instant;
import java.util.List;
import org.jtak.util.Xml;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CotEventTest {
    private static CotEvent at(String point) {
        return CotEvent.parse("<event uid='u' type='a-f-G'>" + point + "</event>");
    }

    @Test
    void handlingMarksSurviveBeingReadAndWritten() {
        String marks = "access=\"Restricted\" qos=\"5-r-d\" opex=\"e-Exercise\" caveat=\"FOUO\" releasableTo=\"USA, GBR\"";
        CotEvent e = CotEvent.parse(CotEvent.parse("<event uid='u' type='a-f-G' " + marks + "/>").toBytes());
        assertEquals(List.of("Restricted", "5-r-d", "e-Exercise", "FOUO", "USA, GBR"), List.of(e.access, e.qos, e.opex, e.caveat, e.releasableTo));
    }

    @Test
    void timesWithAndWithoutAnOffsetAreRead() {
        Instant noon = Instant.parse("2026-12-25T12:00:00Z");
        for (String text : List.of("2026-12-25T12:00:00Z", "2026-12-25T12:00:00.000Z", "2026-12-25T14:00:00+02:00", "2026-12-25T12:00:00")) {
            assertEquals(noon, CotEvent.time(text), text);
        }
        assertEquals(Instant.EPOCH, CotEvent.time("yesterday"));
        assertNull(CotEvent.timeOrNull(""));
        assertNull(CotEvent.timeOrNull(null));
    }

    @Test
    void unreadableNumbersCountAsUnknown() {
        CotEvent e = at("<point lat='north' lon='NaN' hae='high' ce='Infinity' le=''/>");
        assertEquals(List.of(0.0, 0.0, CotEvent.UNKNOWN, CotEvent.UNKNOWN, CotEvent.UNKNOWN), List.of(e.lat, e.lon, e.hae, e.ce, e.le));
        CotEvent good = at("<point lat='-1.5' lon='2' hae='3' ce='4' le='5'/>");
        assertEquals(List.of(-1.5, 2.0, 3.0, 4.0, 5.0), List.of(good.lat, good.lon, good.hae, good.ce, good.le));
    }

    @Test
    void otherXmlIsRefused() {
        assertEquals("root element is html, not event", assertThrows(Xml.XmlException.class, () -> CotEvent.parse("<html/>")).getMessage());
        assertEquals("event has no uid", assertThrows(Xml.XmlException.class, () -> CotEvent.parse("<event type='a'/>")).getMessage());
        assertEquals("event has no type", assertThrows(Xml.XmlException.class, () -> CotEvent.parse("<event uid='a'/>")).getMessage());
    }

    @Test
    void oddValuesAreWrittenPlainly() {
        assertEquals(Instant.EPOCH, CotEvent.time(null));
        assertEquals(Instant.EPOCH, CotEvent.time(""));
        CotEvent e = at("<point lat='1e15' lon='2' hae='-0.0' ce='1e300' le='3.5'/>");
        assertEquals(1e300, CotEvent.parse(e.toBytes()).ce);
    }

    @Test
    void whatAnEventLeavesOutIsFilledIn() throws Exception {
        CotEvent bare = CotEvent.parse("<event uid='a' type='a-f-G'/>");
        for (CotEvent e : new CotEvent[] {bare, CotEvent.parse("<event version='' uid='a' type='a-f-G'/>")}) {
            assertTrue(e.toXmlString().contains("version=\"2.0\""));
        }
        assertFalse(bare.isStale(Instant.now()), "an event without an end is over");
        assertEquals(CotEvent.UNKNOWN, bare.hae);
        assertEquals(0, bare.lat);
    }

    @Test
    void timesWithoutSecondsAreRead() {
        java.time.Instant ten = java.time.Instant.parse("2026-01-01T10:00:00Z");
        for (String text : List.of("2026-01-01T10:00:00Z", "2026-01-01T10:00Z", "2026-01-01T11:00+01:00", "2026-01-01T10:00:00", "2026-01-01T10:00")) {
            assertEquals(ten, CotEvent.timeOrNull(text), text);
        }
        for (String text : List.of("", "10:00", "2026-01-01", "-0001-01-01T10:00Z", "+12026-01-01T10:00:00Z")) {
            assertNull(CotEvent.timeOrNull(text), text);
        }
    }

    @Test
    void whoSentAPositionIsRead() {
        CotEvent known = CotEvent.parse("<event uid='u' type='a-f-G'><detail><contact callsign='Alpha' endpoint='*:-1:stcp'/><__group name='Blue' role='Medic'/></detail></event>");
        assertEquals(List.of("Alpha", "*:-1:stcp", "Blue", "Medic"), List.of(known.callsign(), known.contactEndpoint(), known.groupName(), known.groupRole()));
        CotEvent unknown = CotEvent.parse("<event uid='u' type='a-f-G'/>");
        assertEquals(List.of("", "", "", ""), List.of(unknown.callsign(), unknown.contactEndpoint(), unknown.groupName(), unknown.groupRole()));
    }

    @Test
    void positionsThatADeviceReportsOfItselfAreRecognized() {
        String device = "<contact callsign='A'/><takv platform='ATAK'/>";
        String reachable = "<contact callsign='A' endpoint='*:-1:stcp'/>";
        for (String detail : List.of(device, reachable)) {
            assertTrue(CotEvent.parse("<event uid='u' type='a-f-G'><detail>" + detail + "</detail></event>").isSituationalAwareness(), detail);
            assertFalse(CotEvent.parse("<event uid='u' type='b-t-f'><detail>" + detail + "</detail></event>").isSituationalAwareness(), detail);
        }
        for (String detail : List.of("", "<contact callsign='A'/>", "<takv platform='ATAK'/>")) {
            assertFalse(CotEvent.parse("<event uid='u' type='a-f-G'><detail>" + detail + "</detail></event>").isSituationalAwareness(), detail);
        }
    }

    @Test
    void anEventIsStaleAfterItsEnd() {
        CotEvent e = CotEvent.create("u", "a-f-G", 60);
        assertEquals(List.of("u", "a-f-G", e.time, e.time.plusSeconds(60)), List.of(e.uid, e.type, e.start, e.stale));
        assertFalse(e.isStale(e.stale));
        assertTrue(e.isStale(e.stale.plusMillis(1)));
        e.stale = Instant.EPOCH;
        assertFalse(e.isStale(Instant.now()));
        assertEquals(36, CotEvent.newUid().length());
        assertFalse(CotEvent.newUid().equals(CotEvent.newUid()));
    }

    @Test
    void numbersAndTimesAreWrittenAsOtherTakSoftwareReadsThem() {
        CotEvent e = at("<point lat='999999999999999' lon='1e15' hae='-2' ce='0.5' le='7'/>");
        e.time = Instant.parse("2026-12-25T12:00:00.123456Z");
        String text = e.toXmlString();
        assertTrue(text.contains("lat=\"999999999999999.0\" lon=\"1.0E15\" hae=\"-2.0\" ce=\"0.5\" le=\"7.0\""), text);
        assertTrue(text.contains("time=\"2026-12-25T12:00:00.123Z\""), text);
    }

    @Test
    void everyRecipientIsRead() {
        assertEquals(List.of(), at("").destinations());
        List<CotEvent.Dest> to = CotEvent.parse("<event uid='u' type='b-t-f'><detail><marti><dest callsign='A'/><dest uid='U-1'/><dest mission='Sea'/><dest mission-guid='G-1'/></marti></detail></event>").destinations();
        assertEquals(List.of("A//false", "/U-1/false", "//true", "//true"), to.stream().map(d -> d.callsign + "/" + d.uid + "/" + d.isMission()).toList());
        assertEquals("Sea G-1", to.get(2).mission + " " + to.get(3).missionGuid);
    }

    @Test
    void chatIsAddressedToARoomOrToEveryone() {
        CotEvent direct = GeoChat.message("Alpha", "U-A", "Bravo", "U-B", "hello");
        assertEquals("Bravo", direct.destinations().getFirst().callsign);
        assertTrue(direct.uid.startsWith("GeoChat.U-A.U-B.") && direct.uid.endsWith(direct.detail.child("__chat").attr("messageId")), direct.uid);
        assertEquals("hello U-B", direct.detail.child("remarks").text + " " + direct.detail.child("remarks").attr("to"));
        assertEquals("U-A U-B U-B", direct.detail.child("__chat").child("chatgrp").attr("uid0") + " " + direct.detail.child("__chat").child("chatgrp").attr("uid1") + " " + direct.detail.child("__chat").attr("id"));
        assertEquals(List.of(), GeoChat.message("Alpha", "U-A", GeoChat.ALL, GeoChat.ALL, "hello").destinations());
        CotEvent person = GeoChat.contact("Alpha", "U-A", "Bravo");
        assertEquals("Alpha Bravo", person.callsign() + " " + person.destinations().getFirst().callsign);
        assertTrue(person.isSituationalAwareness());
    }
}
