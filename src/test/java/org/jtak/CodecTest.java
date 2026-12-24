package org.jtak;

import org.jtak.cot.CotEvent;
import org.jtak.cot.StreamReader;
import org.jtak.proto.TakProto;
import org.jtak.util.Json;
import org.jtak.util.Xml;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CodecTest {
    static final String SA = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<event version=\"2.0\" uid=\"ANDROID-1\" type=\"a-f-G-U-C\" time=\"2026-12-08T10:00:00.000Z\" "
            + "start=\"2026-12-08T10:00:00.000Z\" stale=\"2026-12-08T10:06:00.000Z\" how=\"m-g\">"
            + "<point lat=\"47.0\" lon=\"-122.5\" hae=\"30.5\" ce=\"9.9\" le=\"9999999.0\"/>"
            + "<detail><takv device=\"Pixel\" platform=\"ATAK-CIV\" os=\"35\" version=\"5.4.0\"/>"
            + "<contact endpoint=\"*:-1:stcp\" callsign=\"ALPHA\"/><uid Droid=\"ALPHA\"/>"
            + "<__group name=\"Cyan\" role=\"Team Member\"/><status battery=\"88\"/>"
            + "<track course=\"90.5\" speed=\"1.5\"/><remarks>hi &amp; bye</remarks></detail></event>";

    @Test
    void jsonRoundTrip() {
        Map<String, Object> m = Json.parseObject("{\"a\":[1,2.5,\"x\\n\",true,null],\"b\":{\"c\":\"\\u00e9\"}}");
        assertEquals(java.util.Arrays.asList(1L, 2.5, "x\n", true, null),
                m.get("a"));
        assertEquals("{\"a\":[1,2.5,\"x\\n\",true,null],\"b\":{\"c\":\"é\"}}", Json.write(m));
        assertThrows(Json.ParseException.class, () -> Json.parse("{\"a\":1,}"));
        assertThrows(Json.ParseException.class, () -> Json.parse("[".repeat(1000)));
    }

    @Test
    void xmlRejectsDtd() {
        assertThrows(Xml.XmlException.class, () -> Xml.parse("<!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><x>&e;</x>"));
        assertThrows(Xml.XmlException.class, () -> Xml.parse("<x>&e;</x>"));
        assertEquals("a<b", Xml.parse("<x>a&lt;b</x>").text);
    }

    @Test
    void parsesSituationAwarenessEvent() {
        CotEvent e = CotEvent.parse(SA);
        assertEquals("ANDROID-1", e.uid);
        assertEquals("ALPHA", e.callsign());
        assertEquals("Cyan", e.groupName());
        assertEquals(47.0, e.lat);
        assertEquals("hi & bye", e.detail.child("remarks").text);
        CotEvent again = CotEvent.parse(e.toXmlString());
        assertEquals(e.toXmlString(), again.toXmlString());
    }

    @Test
    void protobufRoundTrip() {
        CotEvent e = CotEvent.parse(SA);
        byte[] pb = TakProto.encodeEvent(e);
        TakProto.Message m = TakProto.decode(pb);
        CotEvent d = m.event();
        assertEquals(e.uid, d.uid);
        assertEquals(e.type, d.type);
        assertEquals(e.time, d.time);
        assertEquals(e.stale, d.stale);
        assertEquals(e.hae, d.hae);
        assertEquals("ALPHA", d.callsign());
        assertEquals("*:-1:stcp", d.contactEndpoint());
        assertEquals("Cyan", d.groupName());
        assertEquals("88", d.detail.child("status").attr("battery"));
        assertEquals("ATAK-CIV", d.detail.child("takv").attr("platform"));
        assertEquals("90.5", d.detail.child("track").attr("course"));
        assertEquals("ALPHA", d.detail.child("uid").attr("Droid"));
        assertEquals("hi & bye", d.detail.child("remarks").text);
        assertEquals(TakProto.encodeEvent(d).length, pb.length);
    }

    @Test
    void eventsWithoutAnIdOrTypeAreRefused() {
        CotEvent noType = CotEvent.create("unit", "", 60);
        CotEvent noUid = CotEvent.create("", "a-f-G", 60);
        for (CotEvent e : new CotEvent[] {noType, noUid}) {
            assertThrows(RuntimeException.class, () -> CotEvent.parse(e.toXmlString()));
            assertThrows(RuntimeException.class, () -> TakProto.decode(TakProto.encodeEvent(e)));
        }
    }

    @Test
    void controlMessageRoundTrips() {
        TakProto.Message m = TakProto.decode(TakProto.encodeControl(1, 1));
        assertEquals(1, m.minVersion());
        assertEquals(1, m.maxVersion());
        assertNull(m.event());
    }

    @Test
    void splitsStreamIntoEvents() throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes("\n  ".getBytes(StandardCharsets.UTF_8));
        o.writeBytes(SA.getBytes(StandardCharsets.UTF_8));
        o.writeBytes("<event uid=\"x\" type=\"t-x-c-t\" a='>'/>".getBytes(StandardCharsets.UTF_8));
        o.writeBytes(SA.getBytes(StandardCharsets.UTF_8));
        StreamReader r = new StreamReader(new ByteArrayInputStream(o.toByteArray()), 1 << 20);
        assertEquals("ANDROID-1", CotEvent.parse(r.next().data()).uid);
        assertEquals("x", CotEvent.parse(r.next().data()).uid);
        assertTrue(new String(r.next().data(), StandardCharsets.UTF_8).endsWith("</event>"));
        assertNull(r.next());
    }

    @Test
    void protobufStreamFraming() throws Exception {
        byte[] payload = TakProto.encodeEvent(CotEvent.parse(SA));
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(TakProto.streamFrame(payload));
        o.writeBytes(TakProto.streamFrame(payload));
        StreamReader r = new StreamReader(new ByteArrayInputStream(o.toByteArray()), 1 << 20);
        r.useProtobuf();
        assertEquals("ANDROID-1", TakProto.decode(r.next().data()).event().uid);
        assertEquals("ANDROID-1", TakProto.decode(r.next().data()).event().uid);
        assertNull(r.next());
    }

    @Test
    void oversizedMessageIsRefused() {
        String big = "<event uid=\"x\" type=\"a\"><detail>" + "a".repeat(5000) + "</detail></event>";
        StreamReader r = new StreamReader(new ByteArrayInputStream(big.getBytes(StandardCharsets.UTF_8)), 1000);
        assertThrows(StreamReader.TooLargeException.class, r::next);
    }
}
