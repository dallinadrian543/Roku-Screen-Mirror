package com.dhatech.roku.capture

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import android.media.AudioFormat as AndroidAudioFormat

/**
 * Emits raw playback-audio PCM chunks (little-endian 16-bit, stereo).
 */
class AudioPcmSource(
    private val projection: MediaProjection,
    private val format: AudioFormat = AudioFormat(),
    private val chunkBytes: Int,
    private val context: Context? = null,
    private val gainProvider: () -> Float = { 1.0f },
) : Closeable {

    private class CaptureSession(val record: AudioRecord, val captureRateHz: Int, val resampler: PcmResampler?)

    private val released = AtomicBoolean(false)

    @Volatile
    private var record: AudioRecord? = null

    @Volatile
    private var isCapturing = false

    @SuppressLint("MissingPermission") // Playback capture is authorised by the projection.
    fun frames(): Flow<ByteArray> = callbackFlow {
        try {
            var session = openPlaybackSession()
            record = session.record
            isCapturing = true
            Log.i(
                TAG,
                "Capturing PCM ${session.captureRateHz}Hz -> ${format.sampleRate}Hz " +
                    "x${format.channelCount}, $chunkBytes-byte chunks",
            )
            val buffer = ByteArray(chunkBytes)
            var keepReading = true
            while (isCapturing && keepReading) {
                val read = runCatching { session.record.read(buffer, 0, buffer.size) }
                    .onFailure { Log.w(TAG, "AudioRecord read failed", it) }
                    .getOrDefault(-1)
                if (read < 0) {
                    val recovered = recoverCaptureSession(session)
                    if (recovered == null) {
                        keepReading = false
                    } else {
                        session = recovered
                        record = recovered.record
                    }
                } else if (read > 0) {
                    val chunk = session.resampler?.resample(buffer, read)
                        ?: if (read == buffer.size) buffer.copyOf() else buffer.copyOf(read)
                    if (chunk.isNotEmpty()) {
                        PcmGain.applyInPlace(chunk, chunk.size, gainProvider())
                        trySend(chunk)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start PCM capture", e)
            close()
            close(e)
        }

        awaitClose { close() }
    }.flowOn(Dispatchers.IO)

    private fun openPlaybackSession(): CaptureSession {
        val candidates = if (format.sampleRate == FALLBACK_SAMPLE_RATE) {
            intArrayOf(format.sampleRate)
        } else {
            intArrayOf(format.sampleRate, FALLBACK_SAMPLE_RATE)
        }
        var lastError: Throwable? = null
        for (rate in candidates) {
            val attempt = runCatching { createAndStartSession(rate) }
            if (attempt.isSuccess) return attempt.getOrThrow()
            lastError = attempt.exceptionOrNull()
            Log.w(TAG, "PCM capture init failed at $rate Hz: ${lastError?.message}")
        }
        throw lastError ?: IllegalStateException("AudioRecord failed to initialize")
    }

    @SuppressLint("MissingPermission")
    private fun createAndStartSession(sampleRateHz: Int): CaptureSession {
        val candidate = createAudioRecord(sampleRateHz)
        if (candidate.state != AudioRecord.STATE_INITIALIZED) {
            val state = candidate.state
            runCatching { candidate.release() }
            error("AudioRecord uninitialized at $sampleRateHz Hz (state=$state)")
        }
        runCatching { candidate.startRecording() }.onFailure { err ->
            runCatching { candidate.release() }
            throw err
        }
        if (candidate.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            val recState = candidate.recordingState
            runCatching { candidate.stop() }
            runCatching { candidate.release() }
            error("AudioRecord not recording at $sampleRateHz Hz (recordingState=$recState)")
        }
        val resampler = if (sampleRateHz == format.sampleRate) {
            null
        } else {
            PcmResampler(sampleRateHz, format.sampleRate, format.channelCount)
        }
        return CaptureSession(record = candidate, captureRateHz = sampleRateHz, resampler = resampler)
    }

    private fun recoverCaptureSession(failedSession: CaptureSession): CaptureSession? {
        runCatching { failedSession.record.stop() }
        runCatching { failedSession.record.release() }
        var recovered: CaptureSession? = null
        var attempt = 1
        while (attempt <= MAX_AUDIO_RECOVERIES && recovered == null && isCapturing) {
            val slept = runCatching { Thread.sleep(RECOVERY_DELAY_MS) }.isSuccess
            if (slept && isCapturing) {
                val candidate = runCatching { openPlaybackSession() }.getOrNull()
                if (candidate != null) {
                    Log.i(TAG, "Recovered PCM capture at ${candidate.captureRateHz} Hz (attempt $attempt)")
                    recovered = candidate
                }
            }
            attempt++
        }
        if (recovered == null) {
            Log.w(TAG, "AudioRecord read stopped; ending PCM capture")
        }
        return recovered
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(sampleRateHz: Int): AudioRecord {
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val channelMask = if (format.channelCount == 1) {
            AndroidAudioFormat.CHANNEL_IN_MONO
        } else {
            AndroidAudioFormat.CHANNEL_IN_STEREO
        }

        val audioFormat = AndroidAudioFormat.Builder()
            .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRateHz)
            .setChannelMask(channelMask)
            .build()

        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRateHz,
            channelMask,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(MIN_BUFFER_FLOOR_BYTES)

        val builder = AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(captureConfig)
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(minBuffer * BUFFER_SLACK)
        context?.let { builder.setContext(it) }
        return builder.build()
    }

    override fun close() {
        isCapturing = false
        if (!released.compareAndSet(false, true)) return
        val active = record
        runCatching { active?.stop() }
        runCatching { active?.release() }
        record = null
    }

    private companion object {
        const val TAG = "AudioPcmSource"
        const val FALLBACK_SAMPLE_RATE = 48_000
        const val MIN_BUFFER_FLOOR_BYTES = 4 * 1024
        const val BUFFER_SLACK = 4
        const val MAX_AUDIO_RECOVERIES = 3
        const val RECOVERY_DELAY_MS = 250L
    }
}
