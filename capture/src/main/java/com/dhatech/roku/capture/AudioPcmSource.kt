package com.dhatech.roku.capture

import android.annotation.SuppressLint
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
    private val gainProvider: () -> Float = { 1.0f },
) : Closeable {

    private val released = AtomicBoolean(false)

    @Volatile
    private var record: AudioRecord? = null

    @Volatile
    private var isCapturing = false

    @SuppressLint("MissingPermission") // Playback capture is authorised by the projection.
    fun frames(): Flow<ByteArray> = callbackFlow {
        try {
            var activeRecord = createAudioRecord()
            if (activeRecord.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { activeRecord.release() }
                throw IllegalStateException("AudioRecord failed to initialize (state=${activeRecord.state})")
            }
            record = activeRecord
            activeRecord.startRecording()
            isCapturing = true
            Log.i(
                TAG,
                "Capturing PCM ${format.sampleRate}Hz x${format.channelCount}, $chunkBytes-byte chunks",
            )
            val buffer = ByteArray(chunkBytes)
            var keepReading = true
            while (isCapturing && keepReading) {
                val read = runCatching { activeRecord.read(buffer, 0, buffer.size) }
                    .onFailure { Log.w(TAG, "AudioRecord read failed", it) }
                    .getOrDefault(-1)
                if (read < 0) {
                    val recovered = recoverAudioRecord(activeRecord)
                    if (recovered == null) {
                        keepReading = false
                    } else {
                        activeRecord = recovered
                        record = recovered
                    }
                } else if (read > 0) {
                    PcmGain.applyInPlace(buffer, read, gainProvider())
                    val chunk = if (read == buffer.size) buffer.copyOf() else buffer.copyOf(read)
                    trySend(chunk)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start PCM capture", e)
            close(e)
        }

        awaitClose { close() }
    }.flowOn(Dispatchers.IO)

    @SuppressLint("MissingPermission")
    private fun recoverAudioRecord(failedRecord: AudioRecord): AudioRecord? {
        runCatching { failedRecord.stop() }
        runCatching { failedRecord.release() }
        var recovered: AudioRecord? = null
        var attempt = 1
        while (attempt <= MAX_AUDIO_RECOVERIES && recovered == null && isCapturing) {
            val slept = runCatching { Thread.sleep(RECOVERY_DELAY_MS) }.isSuccess
            if (slept && isCapturing) {
                val candidate = runCatching { createAudioRecord() }.getOrNull()
                if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED &&
                    runCatching { candidate.startRecording() }.isSuccess
                ) {
                    Log.i(TAG, "Recovered PCM capture after interruption (attempt $attempt)")
                    recovered = candidate
                } else {
                    runCatching { candidate?.release() }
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
    private fun createAudioRecord(): AudioRecord {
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
            .setSampleRate(format.sampleRate)
            .setChannelMask(channelMask)
            .build()

        val minBuffer = AudioRecord.getMinBufferSize(
            format.sampleRate,
            channelMask,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(MIN_BUFFER_FLOOR_BYTES)

        return AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(captureConfig)
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(minBuffer * BUFFER_SLACK)
            .build()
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
        const val MIN_BUFFER_FLOOR_BYTES = 4 * 1024
        const val BUFFER_SLACK = 4
        const val MAX_AUDIO_RECOVERIES = 3
        const val RECOVERY_DELAY_MS = 250L
    }
}
