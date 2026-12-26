package org.jtak.pki;

import java.math.BigInteger;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The binary encoding of certificates, against values worked out by hand from the standard. */
class DerTest {
    private static String hex(byte[] der) {
        return HexFormat.of().formatHex(der);
    }

    private static byte[] bytes(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    @Test
    void everyLengthIsWrittenShortAndReadBack() {
        for (Object[] sized : new Object[][] {{0, "0400"}, {0x7f, "047f"}, {0x80, "048180"}, {0xff, "0481ff"}, {0x100, "04820100"},
                {0x1234, "04821234"}, {0xffff, "0482ffff"}, {0x10000, "0483010000"}, {0x123456, "0483123456"}, {0x1000000, "048401000000"}}) {
            byte[] value = new byte[(int) sized[0]];
            byte[] der = Der.octets(value);
            String header = (String) sized[1];
            assertEquals(header, hex(java.util.Arrays.copyOf(der, header.length() / 2)));
            assertArrayEquals(value, Der.read(der).value());
        }
    }

    @Test
    void datesChangeTheirFormAfter2049() {
        assertEquals("170d3439313233313233353935395a", hex(Der.time(Instant.parse("2049-12-31T23:59:59Z"))));
        assertEquals("180f32303530303130313030303030305a", hex(Der.time(Instant.parse("2050-01-01T00:00:00Z"))));
        assertEquals("180f31393439313233313233353935395a", hex(Der.time(Instant.parse("1949-12-31T23:59:59Z"))));
    }

    @Test
    void keyUsesAreWrittenWithoutTrailingZeroBits() {
        assertEquals("030100", hex(Der.namedBits(0)));
        assertEquals("03020780", hex(Der.namedBits(1)));
        assertEquals("03020106", hex(Der.namedBits(0x60)));
        assertEquals("0303070080", hex(Der.namedBits(0x100)));
    }

    @Test
    void objectIdsAreReadBackAsTheyWereWritten() {
        for (String oid : List.of("1.2.840.113549.1.1.11", "2.5.29.15", "0.9.2342.19200300.100.1.25", "2.23.133.8.3", "1.3.6.1.4.1.311.21.7")) {
            assertEquals(oid, Der.read(Der.oid(oid)).oidString());
        }
        assertEquals("2.40.7", Der.read(bytes("06027807")).oidString());
        assertEquals("2.999.3", Der.read(bytes("0603883703")).oidString());
        assertEquals("", Der.read(bytes("0600")).oidString(), "an empty id has no parts");
    }

    @Test
    void numbersAndTruthValuesFollowTheStandard() {
        assertEquals("020100", hex(Der.integer(0)));
        assertEquals("02020080", hex(Der.integer(128)));
        assertEquals("0201ff", hex(Der.integer(BigInteger.valueOf(-1))));
        assertEquals("0101ff", hex(Der.bool(true)));
        assertEquals("010100", hex(Der.bool(false)));
        assertEquals("3003" + "020105", hex(Der.seq(null, Der.integer(5))), "a missing part is left out");
    }

    @Test
    void damagedInputIsRefused() {
        for (String[] bad : new String[][] {{"", "truncated DER"}, {"30", "truncated DER"}, {"3f0100", "high tag numbers are not supported"},
                {"3080", "bad DER length"}, {"30850000000001", "bad DER length"}, {"308201", "bad DER length"}, {"300501", "DER length past end"},
                {"3084ffffffff", "DER length past end"}, {"010100ff", "trailing data after DER element"}}) {
            assertEquals(bad[1], assertThrows(Der.DerException.class, () -> Der.read(bytes(bad[0]))).getMessage(), bad[0]);
        }
        assertThrows(Der.DerException.class, () -> Der.read(bytes("3003020501")).children());
    }
}
