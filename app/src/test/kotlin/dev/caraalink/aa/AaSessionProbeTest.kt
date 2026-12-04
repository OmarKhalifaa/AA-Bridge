package dev.caraalink.aa

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class AaSessionProbeTest {

    // Field 13 is driving_status and status is a required field, so the 0 must be on the wire.
    @Test
    fun `driving status event says unrestricted`() {
        assertArrayEquals(byteArrayOf(0x6A, 0x02, 0x08, 0x00), AaSessionProbe.DRIVING_UNRESTRICTED)
    }
}
