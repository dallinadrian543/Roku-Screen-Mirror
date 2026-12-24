package com.dhatech.roku.capture

/**
 * Stateful linear resampler for interleaved 16-bit little-endian stereo PCM.
 *
 * Used when [AudioPlaybackCapture] falls back to Android's native 48 kHz mixer
 * rate on devices where 44.1 kHz capture fails to initialize or drops out,
 * converting frames cleanly down to AirPlay's 44.1 kHz ALAC rate.
 */
class PcmResampler(private val inputRateHz: Int, private val outputRateHz: Int, private val channels: Int = 2) {
    private val step: Double = inputRateHz.toDouble() / outputRateHz.toDouble()
    private val frameBytes: Int = channels * 2
    private val prevSample = IntArray(channels)
    private var hasPrevSample = false
    private var position = 0.0

    init {
        require(inputRateHz > 0 && outputRateHz > 0) { "Sample rates must be positive" }
        require(channels > 0) { "Channel count must be positive" }
    }

    /**
     * Resamples [inputFrames] stereo frames from [input] into a new tightly
     * sized 16-bit LE byte array at [outputRateHz]. If input and output rates
     * match, returns a copy of the exact consumed bytes.
     */
    fun resample(input: ByteArray, inputBytes: Int): ByteArray {
        val inputFrames = inputBytes / frameBytes
        if (inputFrames <= 0) return ByteArray(0)
        if (inputRateHz == outputRateHz) {
            return input.copyOf(inputFrames * frameBytes)
        }

        val maxOutFrames = ((inputFrames / step) + 2).toInt().coerceAtLeast(1)
        val output = ByteArray(maxOutFrames * frameBytes)
        var outFrame = 0

        while (position < inputFrames && outFrame < maxOutFrames) {
            val baseIdx = kotlin.math.floor(position).toInt()
            val frac = position - baseIdx
            for (ch in 0 until channels) {
                val s0 = sampleAt(input, baseIdx, ch)
                val s1 = if (baseIdx + 1 < inputFrames) {
                    sampleAt(input, baseIdx + 1, ch)
                } else {
                    s0
                }
                val interp = (s0 + (s1 - s0) * frac).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                val outOffset = outFrame * frameBytes + ch * 2
                output[outOffset] = (interp and 0xFF).toByte()
                output[outOffset + 1] = ((interp ushr 8) and 0xFF).toByte()
            }
            outFrame++
            position += step
        }

        val lastOffset = (inputFrames - 1) * frameBytes
        for (ch in 0 until channels) {
            prevSample[ch] = leInt16(input, lastOffset + ch * 2)
        }
        hasPrevSample = true
        position -= inputFrames

        return output.copyOf(outFrame * frameBytes)
    }

    /**
     * Computes how many input bytes are roughly needed to produce [targetOutFrames]
     * output frames at [outputRateHz].
     */
    fun recommendedInputBytes(targetOutFrames: Int): Int {
        val neededFrames = kotlin.math.ceil(targetOutFrames * step).toInt().coerceAtLeast(1)
        return neededFrames * frameBytes
    }

    private fun sampleAt(input: ByteArray, frameIndex: Int, channel: Int): Int = if (frameIndex < 0 && hasPrevSample) {
        prevSample[channel]
    } else {
        val clamped = frameIndex.coerceAtLeast(0)
        leInt16(input, clamped * frameBytes + channel * 2)
    }

    private fun leInt16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)).toShort().toInt()
}
