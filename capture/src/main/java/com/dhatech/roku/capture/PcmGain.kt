package com.dhatech.roku.capture

import kotlin.math.abs

/**
 * Applies smooth, soft-limited gain to 16-bit little-endian PCM buffers when
 * phone speaker attenuation is active during playback capture.
 */
internal object PcmGain {

    private const val PASSTHROUGH_THRESHOLD = 1.01f
    private const val SOFT_THRESHOLD = 28_000f
    private const val MAX_SAMPLE_F = 32_767f
    private const val BYTE_MASK = 0xFF
    private const val BITS_PER_BYTE = 8

    fun applyInPlace(pcm: ByteArray, length: Int, gain: Float) {
        if (gain <= PASSTHROUGH_THRESHOLD) return
        val usable = length and INV_1_BIT
        var i = 0
        while (i < usable) {
            val raw = ((pcm[i + 1].toInt() shl BITS_PER_BYTE) or (pcm[i].toInt() and BYTE_MASK))
                .toShort()
                .toInt()
            if (raw != 0) {
                val scaled = raw * gain
                val mag = abs(scaled)
                val limited = if (mag <= SOFT_THRESHOLD) {
                    scaled
                } else {
                    val excess = mag - SOFT_THRESHOLD
                    val headroom = MAX_SAMPLE_F - SOFT_THRESHOLD
                    val compressed = SOFT_THRESHOLD + headroom * (excess / (excess + headroom))
                    if (scaled < 0f) -compressed else compressed
                }
                val clamped = limited.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                pcm[i] = (clamped and BYTE_MASK).toByte()
                pcm[i + 1] = ((clamped ushr BITS_PER_BYTE) and BYTE_MASK).toByte()
            }
            i += 2
        }
    }

    private const val INV_1_BIT = 0xFFFFFFFE.toInt()
}
