package com.dhatech.roku.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PcmResamplerTest {

    @Test
    fun passthroughWhenRatesMatch() {
        val resampler = PcmResampler(inputRateHz = 44_100, outputRateHz = 44_100, channels = 2)
        val input = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08)
        val output = resampler.resample(input, input.size)
        assertEquals(input.size, output.size)
        assertTrue(input.contentEquals(output))
    }

    @Test
    fun downsamples48kTo44100WithExpectedFrameCount() {
        val resampler = PcmResampler(inputRateHz = 48_000, outputRateHz = 44_100, channels = 2)
        val inputFrames = 480
        val input = ByteArray(inputFrames * 4)
        for (i in 0 until inputFrames) {
            val sample = (i * 10).toShort()
            writeStereo(input, i, sample, (-sample).toShort())
        }
        val output = resampler.resample(input, input.size)
        val outFrames = output.size / 4
        assertTrue("Expected ~441 frames, got $outFrames", abs(outFrames - 441) <= 1)
    }

    @Test
    fun preservesConstantAmplitudeAcrossBlocks() {
        val resampler = PcmResampler(inputRateHz = 48_000, outputRateHz = 44_100, channels = 2)
        val inputFrames = 240
        val input = ByteArray(inputFrames * 4)
        for (i in 0 until inputFrames) {
            writeStereo(input, i, 12_000, -8_000)
        }
        repeat(3) {
            val output = resampler.resample(input, input.size)
            val outFrames = output.size / 4
            assertTrue(outFrames > 200)
            for (f in 0 until outFrames) {
                assertEquals(12_000, readSample(output, f * 4))
                assertEquals(-8_000, readSample(output, f * 4 + 2))
            }
        }
    }

    private fun writeStereo(buf: ByteArray, frame: Int, left: Short, right: Short) {
        val offset = frame * 4
        buf[offset] = (left.toInt() and 0xFF).toByte()
        buf[offset + 1] = ((left.toInt() ushr 8) and 0xFF).toByte()
        buf[offset + 2] = (right.toInt() and 0xFF).toByte()
        buf[offset + 3] = ((right.toInt() ushr 8) and 0xFF).toByte()
    }

    private fun readSample(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)).toShort().toInt()
}
