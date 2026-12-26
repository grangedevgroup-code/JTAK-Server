package org.jtak.voice;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Mumble's OCB2 voice encryption against the published OCB2 vectors, plus ordering, loss and replay handling. */
class OcbCryptTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void ocb2ReferenceVectors() {
        byte[] key = HEX.parseHex("000102030405060708090a0b0c0d0e0f");
        OcbCrypt c = new OcbCrypt(key);
        assertEquals("bf3108130773ad5ec70ec69e7875a7b0", HEX.formatHex(c.ocbEncrypt(new byte[0], new byte[0], 0, key)));
        byte[] src = new byte[40];
        for (int i = 0; i < src.length; i++) {
            src[i] = (byte) i;
        }
        byte[] enc = new byte[40];
        byte[] tag = c.ocbEncrypt(src, enc, 0, key);
        assertEquals("9db0cdf880f73e3e10d4eb3217766688", HEX.formatHex(tag));
        assertEquals("f75d6bc8b4dc8d66b836a2b08b32a6369f1cd3c5228d79fd6c267f5f6aa7b231c7dfb9d59951ae9c", HEX.formatHex(enc));
        byte[] plain = new byte[40];
        assertArrayEquals(tag, c.ocbDecrypt(enc, 0, enc.length, plain, key));
        assertArrayEquals(src, plain);
    }

    /** A client state that mirrors the server's keys and nonces. */
    private static OcbCrypt[] paired() {
        OcbCrypt server = new OcbCrypt();
        OcbCrypt client = new OcbCrypt(server.key);
        System.arraycopy(server.decryptIv, 0, client.encryptIv, 0, 16);
        System.arraycopy(server.encryptIv, 0, client.decryptIv, 0, 16);
        return new OcbCrypt[] {server, client};
    }

    @Test
    void orderingLossLateAndReplay() {
        OcbCrypt[] p = paired();
        OcbCrypt server = p[0];
        OcbCrypt client = p[1];
        List<byte[]> pkts = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            pkts.add(client.encrypt(new byte[] {(byte) i, 1, 2, 3, (byte) (i >> 8)}));
        }
        for (int i = 0; i < 250; i++) {
            assertNotNull(server.decrypt(pkts.get(i)), "packet " + i);
        }
        assertNull(server.decrypt(pkts.get(249)), "a replayed packet was accepted");
        assertNotNull(server.decrypt(pkts.get(260)));
        byte[] late = server.decrypt(pkts.get(255));
        assertNotNull(late, "a late packet was refused");
        assertEquals((byte) 255, late[0]);
        assertTrue(server.lost.get() > 0 && server.late.get() > 0, "loss and lateness were not counted");
        byte[] tampered = pkts.get(270).clone();
        tampered[6] ^= (byte) 0xff;
        assertNull(server.decrypt(tampered), "a tampered packet was accepted");
        byte[] back = client.decrypt(server.encrypt("hello".getBytes(StandardCharsets.UTF_8)));
        assertEquals("hello", new String(back, StandardCharsets.UTF_8));
    }

    @Test
    void latePacketAfterTheSecondNonceByteWraps() {
        for (int start = 0; start < 256; start++) {
            OcbCrypt[] p = paired();
            OcbCrypt server = p[0];
            OcbCrypt client = p[1];
            client.encryptIv[0] = (byte) start;
            client.encryptIv[1] = (byte) 255;
            System.arraycopy(client.encryptIv, 0, server.decryptIv, 0, 16);
            List<byte[]> pkts = new ArrayList<>();
            for (int i = 0; i < 300; i++) {
                pkts.add(client.encrypt(new byte[] {(byte) i, 1, 2, 3}));
            }
            for (int i = 0; i < 250; i++) {
                assertNotNull(server.decrypt(pkts.get(i)), "start " + start + " packet " + i);
            }
            assertNotNull(server.decrypt(pkts.get(260)), "start " + start);
            byte[] late = server.decrypt(pkts.get(255));
            assertNotNull(late, "start " + start + " late packet");
            assertEquals((byte) 255, late[0]);
            assertNull(server.decrypt(pkts.get(255)), "start " + start + " replayed late packet accepted");
        }
    }

    @Test
    void protobufRoundTrip() {
        byte[] b =
                new Pb.Buf()
                        .uint(1, 7)
                        .str(2, "name")
                        .bool(3, true)
                        .uint(4, -2147483637L)
                        .bytes(5, new byte[] {1, 2})
                        .toBytes();
        Pb.Msg m = Pb.parse(b);
        assertEquals(7, m.uint(1));
        assertEquals("name", m.str(2));
        assertTrue(m.bool(3));
        assertEquals(-2147483637L, (int) m.uint(4));
        assertArrayEquals(new byte[] {1, 2}, m.bytes(5));
        assertNull(Pb.parse(new byte[] {0x0a, 0x05, 1}), "a truncated field parsed");
        Pb.Msg packed = Pb.parse(new byte[] {0x12, 0x03, 0x01, (byte) 0x96, 0x01});
        assertEquals(List.of(1L, 150L), packed.uints(2));
    }

    /** A block of zeros before the last one lets an attacker forge packets, so its first bit is turned. */
    @Test
    void silenceIsSentWithoutGivingAwayTheKeyStream() {
        OcbCrypt[] p = paired();
        for (int length : new int[] {17, 32, 40, 48}) {
            byte[] silence = new byte[length];
            byte[] heard = p[1].decrypt(p[0].encrypt(silence));
            assertNotNull(heard, length + " bytes of silence were refused");
            int turned = (length - 1) / 16 * 16 - 16;
            assertEquals(1, heard[turned], "the block of zeros was sent as it is");
            heard[turned] = 0;
            assertArrayEquals(silence, heard);
        }
        byte[] sound = new byte[40];
        sound[20] = 7;
        assertArrayEquals(sound, p[1].decrypt(p[0].encrypt(sound)));
    }

    @Test
    void aCutListOfNumbersKeepsTheWholeOnes() {
        assertEquals(List.of(5L, 300L), Pb.parse(new byte[] {0x0a, 4, 5, (byte) 0xac, 2, (byte) 0x80}).uints(1));
        assertEquals(List.of(), Pb.parse(new byte[] {0x0a, 1, 5}).uints(2));
        assertNull(Pb.parse(new byte[] {(byte) 0x80}));
    }

    @Test
    void theNonceCarriesThroughEveryByte() {
        OcbCrypt[] p = paired();
        java.util.Arrays.fill(p[1].encryptIv, (byte) 0xff);
        p[1].encryptIv[0] = (byte) 250;
        System.arraycopy(p[1].encryptIv, 0, p[0].decryptIv, 0, 16);
        List<byte[]> packets = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            packets.add(p[1].encrypt(new byte[] {(byte) i, 9}));
        }
        byte[] wrapped = new byte[16];
        wrapped[0] = 14;
        assertArrayEquals(wrapped, p[1].encryptIv, "the carry was lost");
        for (int i : new int[] {0, 1, 2, 5, 6, 4, 3}) {
            assertEquals(i, p[0].decrypt(packets.get(i))[0], "packet " + i);
        }
        System.arraycopy(p[1].decryptIv, 0, p[0].encryptIv, 0, 16);
        OcbCrypt behind = new OcbCrypt(p[0].key);
        java.util.Arrays.fill(behind.decryptIv, (byte) 0xff);
        behind.decryptIv[0] = (byte) 250;
        assertEquals(12, behind.decrypt(packets.get(12))[0], "packets lost while the nonce wrapped");
    }

    /** Whoever knows this weakness of OCB2 could make a packet up, so its mark is refused. */
    @Test
    void aForgedLastBlockIsRefused() throws Exception {
        OcbCrypt state = new OcbCrypt();
        byte[] nonce = state.decryptIv.clone();
        nonce[0]++;
        if (nonce[0] == 0) {
            nonce[0] = 1;
            state.decryptIv[0] = 0;
        }
        javax.crypto.Cipher aes = javax.crypto.Cipher.getInstance("AES/ECB/NoPadding");
        aes.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(state.key, "AES"));
        byte[] delta = aes.doFinal(nonce);
        OcbCrypt.s2(delta);
        byte[] pad = new byte[16];
        assertNotNull(state.ocbDecrypt(new byte[16], 0, 16, pad, nonce));
        byte[] packet = new byte[20];
        packet[0] = nonce[0];
        for (int i = 0; i < 16; i++) {
            packet[4 + i] = (byte) (pad[i] ^ delta[i]);
        }
        assertNull(state.ocbDecrypt(packet, 4, 16, new byte[16], nonce));
        assertNull(state.decrypt(packet));
        assertEquals(0, state.good.get());
    }

    /** The counter of a packet has one byte, so a packet from before it wrapped around looks like one that is far ahead. */
    @Test
    void aPacketFromLongBeforeTheCounterWrappedIsRefused() {
        OcbCrypt[] p = paired();
        p[1].encryptIv[0] = 0;
        System.arraycopy(p[1].encryptIv, 0, p[0].decryptIv, 0, 16);
        List<byte[]> pkts = new ArrayList<>();
        for (int i = 1; i <= 262; i++) {
            pkts.add(p[1].encrypt(new byte[] {(byte) i}));
        }
        byte[] tooLate = pkts.get(219);
        for (byte[] packet : pkts) {
            if (packet != tooLate) {
                assertNotNull(p[0].decrypt(packet));
            }
        }
        assertNull(p[0].decrypt(tooLate), "a packet from 42 packets ago was accepted");
        assertNotNull(p[0].decrypt(p[1].encrypt(new byte[] {1})), "the refused packet changed the counter");
    }
}
