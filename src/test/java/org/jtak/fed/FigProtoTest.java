package org.jtak.fed;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.function.Function;
import org.jtak.fed.FigProto.Blob;
import org.jtak.fed.FigProto.Identity;
import org.jtak.fed.FigProto.Rol;
import org.jtak.proto.Wire;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Messages from newer partners carry fields this server does not know, and those must not hide the ones it does. */
class FigProtoTest {
    private static final Identity HQ = new Identity("HQ", "hq-1", "headquarters", FigProto.TAK_SERVER, "server-1");
    // Field 100 once as a number, 8 bytes, a text and 4 bytes.
    private static final byte[] UNKNOWN = {(byte) 0xa0, 6, 5, (byte) 0xa1, 6, 1, 2, 3, 4, 5, 6, 7, 8, (byte) 0xa2, 6, 2, 'h', 'i', (byte) 0xa5, 6, 1, 2, 3, 4};

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    private static <T> void readsPastUnknownFields(byte[] message, Function<byte[], T> decode) {
        T expected = decode.apply(message);
        assertEquals(expected, decode.apply(join(UNKNOWN, message)));
        assertEquals(expected, decode.apply(join(message, UNKNOWN)));
    }

    @Test
    void unknownFieldsAreIgnored() {
        readsPastUnknownFields(FigProto.encodeIdentity(HQ), FigProto::decodeIdentity);
        readsPastUnknownFields(FigProto.encodeSubscription(HQ, "0.1.69"), FigProto::decodeSubscription);
        readsPastUnknownFields(FigProto.encodeHealth(FigProto.SERVING), FigProto::decodeHealth);
        readsPastUnknownFields(FigProto.encodeGroups(List.of("Blue", "Red")), FigProto::decodeGroups);
        readsPastUnknownFields(FigProto.encodeToken("secret"), FigProto::decodeToken);
    }

    @Test
    void everyIdentityFieldIsKept() {
        assertEquals(HQ, FigProto.decodeIdentity(FigProto.encodeIdentity(HQ)));
        byte[] withFilter = join(FigProto.encodeSubscription(HQ, null), new Wire.Writer().str(2, "a-f").toByteArray());
        assertEquals(new FigProto.Subscription(HQ, "a-f", ""), FigProto.decodeSubscription(withFilter));
    }

    @Test
    void unknownFieldsInsideAFileAreIgnored() {
        Blob file = FigProto.decodeBlob(join(UNKNOWN, FigProto.encodeBlob(new Blob(2, new byte[] {1, 2}, "map.kml"))));
        assertEquals(2, file.type());
        assertEquals("map.kml", file.filename());
        assertArrayEquals(new byte[] {1, 2}, file.data());
    }

    @Test
    void unknownFieldsInsideAProgramAreIgnored() {
        byte[] passed = join(UNKNOWN, new Wire.Writer().str(1, "server-1").str(2, "HQ").toByteArray());
        byte[] hops = join(UNKNOWN, new Wire.Writer().uint(1, 5).uint(2, 2).toByteArray());
        byte[] message = join(UNKNOWN, new Wire.Writer().str(1, "create mission").str(3, "Blue").bytes(4, passed).bytes(5, hops).toByteArray());
        Rol expected = new Rol("create mission", List.of(), List.of("Blue"), List.of(new FedProto.Provenance("server-1", "HQ")), 5, 2);
        assertEquals(expected, FigProto.decodeRol(message));
    }
}
