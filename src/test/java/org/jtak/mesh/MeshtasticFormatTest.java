package org.jtak.mesh;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Channel keys and the messages mesh radios send, whole and damaged. */
class MeshtasticFormatTest {
    private static final int UNKNOWN_FIELD = 200;

    @Test
    void keysOfEveryLengthAreAccepted() {
        byte[] usual = Meshtastic.parseKey("AQ==");
        assertArrayEquals(usual, Meshtastic.parseKey(null));
        assertArrayEquals(usual, Meshtastic.parseKey("  "));
        assertEquals(0, Meshtastic.parseKey("AA==").length, "a key of one zero byte turns encryption off");
        assertEquals((byte) (usual[15] + 1), Meshtastic.parseKey("Ag==")[15]);
        assertArrayEquals(new byte[] {1, 2, 3, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}, Meshtastic.parseKey("AQID"));
        assertEquals(32, Meshtastic.parseKey("-_-_-_-_-_-_-_-_-_-_-_-_").length, "the web form of base64 is accepted");
        assertThrows(IllegalArgumentException.class, () -> Meshtastic.expandKey(new byte[33]));
    }

    @Test
    void withoutAKeyThePayloadIsSentAsIs() {
        byte[] plain = {1, 2, 3};
        byte[] sent = Meshtastic.crypt(new byte[0], 1, 2, plain);
        assertArrayEquals(plain, sent);
        assertTrue(sent != plain, "the caller's bytes must not be shared");
    }

    @Test
    void unknownNumbersGetTheUsualTeamAndRole() {
        for (int n : new int[] {-1, 0, 1000, Integer.MAX_VALUE, Integer.MIN_VALUE}) {
            assertEquals("Cyan", Meshtastic.teamName(n));
            assertEquals("Team Member", Meshtastic.roleName(n));
        }
        assertEquals("Red", Meshtastic.teamName(Meshtastic.teamNumber("red")));
    }

    @Test
    void everyPacketFieldIsKept() {
        Meshtastic.Packet p = new Meshtastic.Packet();
        p.from = 0xfffffffeL;
        p.to = Meshtastic.BROADCAST;
        p.id = 0x80000001L;
        p.channel = 8;
        p.rxTime = 1_700_000_000L;
        p.hopLimit = 3;
        p.hopStart = 7;
        p.wantAck = true;
        p.viaMqtt = true;
        p.decoded = new Meshtastic.Data();
        p.decoded.portnum = Meshtastic.PORT_TEXT;
        p.decoded.payload = new byte[] {'h', 'i'};
        p.decoded.dest = 1;
        p.decoded.source = 2;
        p.decoded.requestId = 3;
        p.decoded.replyId = 4;
        p.decoded.emoji = 5;
        Meshtastic.Packet got = Meshtastic.Packet.parse(p.marshal());
        assertEquals(List.of(p.from, p.to, p.id, p.channel, p.rxTime, p.hopLimit, p.hopStart), List.of(got.from, got.to, got.id, got.channel, got.rxTime, got.hopLimit, got.hopStart));
        assertTrue(got.wantAck && got.viaMqtt);
        assertArrayEquals(p.decoded.payload, got.decoded.payload);
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L), List.of(got.decoded.dest, got.decoded.source, got.decoded.requestId, got.decoded.replyId, got.decoded.emoji));
    }

    @Test
    void positionsKeepTheirSpeedAndCourse() {
        Meshtastic.Position p = new Meshtastic.Position();
        p.latI = -475_000_000;
        p.lonI = 1_225_000_000;
        p.altitude = -12;
        p.time = 99;
        p.groundSpeed = 4;
        p.groundTrack = 9000;
        Meshtastic.Position got = Meshtastic.Position.parse(p.marshal());
        assertEquals(List.of(-47.5, 122.5, 90.0), List.of(got.lat(), got.lon(), got.course()));
        assertEquals(List.of(-12, 99L, 4L), List.of(got.altitude, got.time, got.groundSpeed));
        p.groundTrack = 9_000_000;
        assertEquals(90.0, Meshtastic.Position.parse(p.marshal()).course(), "some radios report finer steps");
        assertTrue(Double.isNaN(new Meshtastic.Position().course()));
    }

    @Test
    void namesAndChatsComeBackAsSent() {
        Meshtastic.User u = new Meshtastic.User();
        u.id = "!00000007";
        u.longName = "Ridge";
        u.shortName = "RG";
        u.hwModel = 9;
        u.role = 2;
        Meshtastic.User got = Meshtastic.User.parse(u.marshal());
        assertEquals(List.of(u.id, u.longName, u.shortName, u.hwModel, u.role), List.of(got.id, got.longName, got.shortName, got.hwModel, got.role));
        Meshtastic.TakPacket t = new Meshtastic.TakPacket();
        t.compressed = true;
        t.battery = 80;
        t.detail = new byte[] {1, 2};
        Meshtastic.TakPacket back = Meshtastic.TakPacket.parse(t.marshal());
        assertTrue(back.compressed && !back.hasPli && !back.hasChat);
        assertEquals(80, back.battery);
        assertArrayEquals(t.detail, back.detail);
    }

    @Test
    void fieldsFromNewerRadiosAreSkipped() {
        byte[] extra = new Meshtastic.Out().varint(UNKNOWN_FIELD, 1).string(UNKNOWN_FIELD, "x").fixed32(UNKNOWN_FIELD, 9).done();
        byte[] eightBytes = {(byte) 0xc1, 0x0c, 1, 2, 3, 4, 5, 6, 7, 8};
        for (byte[] b : new byte[][] {extra, eightBytes}) {
            assertEquals(0, Meshtastic.Packet.parse(b).from);
            assertEquals(0, Meshtastic.Data.parse(b).portnum);
            assertEquals(0, Meshtastic.Position.parse(b).latI);
            assertEquals("", Meshtastic.User.parse(b).id);
            assertEquals("", Meshtastic.TakPacket.parse(b).callsign);
            assertEquals(-1, Meshtastic.battery(b));
        }
    }

    @Test
    void damagedMessagesAreRefusedInOneWay() {
        byte[] numberInPlaceOfContact = {0x10, 0x01};
        byte[][] damaged = {{(byte) 0xff}, {0}, {0x0a, 5, 1}, {0x0d, 1, 2}, {0x09, 1, 2}, {0x0b}, {0x0a, -1, -1, -1, -1, -1, -1, -1, -1, -1, 1}, numberInPlaceOfContact};
        for (byte[] b : damaged) {
            assertThrows(IllegalArgumentException.class, () -> Meshtastic.TakPacket.parse(b));
        }
        assertThrows(IllegalArgumentException.class, () -> Meshtastic.Envelope.parse(new byte[] {0x08, 1}), "an envelope needs a packet");
    }

    @Test
    void emptyPartsAreLeftOut() {
        Meshtastic.TakPacket chat = new Meshtastic.TakPacket();
        chat.hasChat = true;
        chat.message = "hi";
        chat.detail = new byte[] {1};
        Meshtastic.TakPacket back = Meshtastic.TakPacket.parse(chat.marshal());
        assertTrue(back.hasChat && back.detail.length == 0, "a chat carried details");
        int detailField = 7;
        byte[] numberInPlaceOfDetail = new Meshtastic.Out().varint(detailField, 5).done();
        assertEquals(0, Meshtastic.TakPacket.parse(numberInPlaceOfDetail).detail.length);
        byte[] metrics = new Meshtastic.Out().varint(UNKNOWN_FIELD, 1).varint(1, 77).done();
        assertEquals(77, Meshtastic.battery(new Meshtastic.Out().bytes(2, metrics).done()));
        assertEquals(-1, Meshtastic.battery(new Meshtastic.Out().varint(2, 77).done()));
    }
}
