package com.dhatech.roku.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmGainTest {

    @Test
    fun `passthrough gain leaves samples untouched`() {
        val original = encodeSamples(shortArrayOf(0, 1000, -1000, 15000))
        val buffer = original.copyOf()
        PcmGain.applyInPlace(buffer, buffer.size, 1.0f)
        assertTrue(original.contentEquals(buffer))
    }

    @Test
    fun `linear gain scales moderate samples accurately`() {
        val buffer = encodeSamples(shortArrayOf(0, 1000, -1500))
        PcmGain.applyInPlace(buffer, buffer.size, 4.0f)
        val decoded = decodeSamples(buffer)
        assertEquals(0, decoded[0].toInt())
        assertEquals(4000, decoded[1].toInt())
        assertEquals(-6000, decoded[2].toInt())
    }

    @Test
    fun `soft limiter prevents wraparound clipping on loud peaks`() {
        val buffer = encodeSamples(shortArrayOf(10_000, -10_000))
        PcmGain.applyInPlace(buffer, buffer.size, 10.0f)
        val decoded = decodeSamples(buffer)
        assertTrue(decoded[0] in 28_001..Short.MAX_VALUE)
        assertTrue(decoded[1] in Short.MIN_VALUE..-28_001)
    }

    private fun encodeSamples(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = samples[i].toInt()
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun decodeSamples(bytes: ByteArray): ShortArray {
        val out = ShortArray(bytes.size / 2)
        for (i in out.indices) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt() shl 8
            out[i] = (hi or lo).toShort()
        }
        return out
    }
}
