package com.manjugroups.m_connect.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class PcmAacRecorderTest {

    @Test
    fun `ADTS header marks AAC-LC, 16 kHz, mono and the full frame length`() {
        val length = 7 + 371
        val packet = ByteArray(length)
        PcmAacRecorder.writeAdtsHeader(packet, length)
        val b = packet.map { it.toInt() and 0xFF }
        assertEquals(0xFF, b[0])
        assertEquals(0xF1, b[1]) // MPEG-4, layer 0, no CRC
        assertEquals(1, b[2] shr 6) // profile - 1 = 1 → AAC LC
        assertEquals(8, (b[2] shr 2) and 0xF) // 16 000 Hz
        val channels = ((b[2] and 1) shl 2) or (b[3] shr 6)
        assertEquals(1, channels)
        val frameLength = ((b[3] and 3) shl 11) or (b[4] shl 3) or (b[5] shr 5)
        assertEquals(length, frameLength)
        assertEquals(0x1F, b[5] and 0x1F) // buffer fullness (VBR) high bits
        assertEquals(0xFC, b[6])
    }
}
