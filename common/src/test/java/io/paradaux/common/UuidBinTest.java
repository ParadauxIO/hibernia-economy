package io.paradaux.common;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class UuidBinTest {

    @Test
    void roundTripsAnyUuid() {
        UUID u = UUID.fromString("11111111-2222-3333-4444-555555555555");
        assertEquals(u, UuidBin.fromBytes(UuidBin.toBytes(u)));
        assertEquals(16, UuidBin.toBytes(u).length);
    }

    @Test
    void encodesBigEndianMostSignificantBitsFirst() {
        // Fixed vector: the layout SQL uuid_to_bin(uuid, 0) and the BINARY(16) columns use.
        UUID u = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");
        byte[] expected = {
            0x00,
            0x11,
            0x22,
            0x33,
            0x44,
            0x55,
            0x66,
            0x77,
            (byte) 0x88,
            (byte) 0x99,
            (byte) 0xaa,
            (byte) 0xbb,
            (byte) 0xcc,
            (byte) 0xdd,
            (byte) 0xee,
            (byte) 0xff
        };
        assertArrayEquals(expected, UuidBin.toBytes(u));
        assertEquals(u, UuidBin.fromBytes(expected));
    }

    @Test
    void nullSafe() {
        assertNull(UuidBin.toBytes(null));
        assertNull(UuidBin.fromBytes(null));
    }

    @Test
    void tooShortBufferIsRejected() {
        // ADT-147: 15 bytes previously threw an opaque BufferUnderflowException.
        assertThrows(IllegalArgumentException.class, () -> UuidBin.fromBytes(new byte[15]));
    }

    @Test
    void tooLongBufferIsRejected() {
        // ADT-147: 17 bytes previously silently dropped the trailing byte.
        assertThrows(IllegalArgumentException.class, () -> UuidBin.fromBytes(new byte[17]));
    }
}
