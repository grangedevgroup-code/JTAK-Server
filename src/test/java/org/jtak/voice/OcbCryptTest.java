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
}
