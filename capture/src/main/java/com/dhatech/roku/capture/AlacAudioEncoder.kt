package com.dhatech.roku.capture

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import android.media.AudioFormat as AndroidAudioFormat

@Suppress("LongParameterList")
class AlacAudioEncoder(
    private val projection: MediaProjection,
    private val context: Context? = null,
    private val mixMicrophone: Boolean = false,
    private val preferredMicDevice: AudioDeviceInfo? = null,
    private val audioManager: AudioManager? = null,
    private val onMicSilencedChanged: ((Boolean) -> Unit)? = null,
    private val gainProvider: () -> Float = { 1.0f },
) : AudioFrameSource {

    private class CaptureSession(val record: AudioRecord, val captureRateHz: Int, val resampler: PcmResampler?)

    private val encoder = AlacEncoder()
    private val released = AtomicBoolean(false)

    @Volatile
    private var record: AudioRecord? = null

    @Volatile
    private var micMixer: MicCaptureMixer? = null

    @Volatile
    private var readerThread: Thread? = null

    @Volatile
    private var isCapturing = false

    @SuppressLint("MissingPermission") // Playback capture is authorised by the projection.
    override fun frames(): Flow<EncodedAudioFrame> = callbackFlow {
        try {
            val session = openPlaybackSession()
            record = session.record
            isCapturing = true
            Log.i(
                TAG,
                "AudioPlaybackCapture started at ${session.captureRateHz} Hz " +
                    "(resample=${session.resampler != null}, mixMic=$mixMicrophone)",
            )

            val activeMixer = startMicMixerIfRequested()
            val reader = thread(name = "roku-alac-reader") {
                try {
                    readAndEncodeLoop(session, activeMixer) { encodedFrame ->
                        !trySend(encodedFrame).isClosed
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "ALAC audio reader stopped unexpectedly", e)
                }
            }
            readerThread = reader
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start ALAC audio capture", e)
            stopAndRelease()
            close(e)
        }

        awaitClose { stopAndRelease() }
    }

    private fun startMicMixerIfRequested(): MicCaptureMixer? {
        if (!mixMicrophone) return null
        val mixer = MicCaptureMixer(
            sampleRate = TARGET_SAMPLE_RATE,
            channels = CHANNELS,
            preferredDevice = preferredMicDevice,
            onSilencedChanged = onMicSilencedChanged,
        )
        return if (mixer.start()) {
            micMixer = mixer
            mixer
        } else {
            mixer.close()
            null
        }
    }

    private fun readAndEncodeLoop(
        initialSession: CaptureSession,
        activeMixer: MicCaptureMixer?,
        onFrame: (EncodedAudioFrame) -> Boolean,
    ) {
        val frameBytes = FRAME_SAMPLES * CHANNELS * 2
        val frame = ByteArray(AlacEncoder.MAX_FRAME_BYTES)
        var pendingPcm = ByteArray(0)
        var samplesSubmitted = 0L
        var framesEncoded = 0L
        var peakSinceReport = 0
        var lastReportMs = SystemClock.elapsedRealtime()
        var session = initialSession
        var keepReading = true

        while (isCapturing && keepReading) {
            val chunk = readNextPcmChunk(session)
            if (chunk == null) {
                val recovered = if (isCapturing) recoverCaptureSession(session) else null
                if (recovered == null) {
                    keepReading = false
                } else {
                    session = recovered
                    record = recovered.record
                }
            } else {
                pendingPcm = if (pendingPcm.isEmpty()) chunk else pendingPcm + chunk
                var offset = 0
                while (keepReading && isCapturing && offset + frameBytes <= pendingPcm.size) {
                    val pcm = pendingPcm.copyOfRange(offset, offset + frameBytes)
                    offset += frameBytes
                    val peak = peakAmplitude(pcm)
                    if (peak > peakSinceReport) peakSinceReport = peak
                    PcmGain.applyInPlace(pcm, frameBytes, gainProvider())
                    activeMixer?.mixInto(pcm, audioManager)
                    val encoded = encoder.encode(frame, pcm)
                    val data = frame.copyOf(encoded)
                    val timestampUs = samplesSubmitted * 1_000_000L / TARGET_SAMPLE_RATE
                    samplesSubmitted += FRAME_SAMPLES
                    framesEncoded++
                    keepReading = onFrame(EncodedAudioFrame(data, timestampUs, false))
                }
                pendingPcm = if (offset < pendingPcm.size) {
                    pendingPcm.copyOfRange(offset, pendingPcm.size)
                } else {
                    ByteArray(0)
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastReportMs >= TELEMETRY_INTERVAL_MS) {
                    Log.i(
                        TAG,
                        "[AUDIO-CAP] rate=${session.captureRateHz}Hz frames=$framesEncoded peak=$peakSinceReport",
                    )
                    peakSinceReport = 0
                    lastReportMs = now
                }
            }
        }
    }

    @Suppress("ReturnCount") // Early returns cover read errors, stopped recorder state, and successful chunk reads.
    private fun readNextPcmChunk(session: CaptureSession): ByteArray? {
        val targetBytes = session.resampler?.recommendedInputBytes(FRAME_SAMPLES) ?: (FRAME_SAMPLES * CHANNELS * 2)
        val buffer = ByteArray(targetBytes)
        var emptyReads = 0
        while (isCapturing) {
            val read = runCatching { session.record.read(buffer, 0, buffer.size) }
                .onFailure { Log.w(TAG, "AudioRecord read failed", it) }
                .getOrElse { return null }
            when {
                read < 0 -> {
                    Log.w(TAG, "AudioRecord read returned error $read")
                    return null
                }

                read == 0 -> {
                    if (session.record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        Log.w(TAG, "AudioRecord stopped recording")
                        return null
                    }
                    emptyReads++
                    if (emptyReads == LOG_ZERO_READ_THRESHOLD) {
                        Log.d(TAG, "AudioPlaybackCapture idle (waiting for playback audio)")
                    }
                    val slept = runCatching { Thread.sleep(ZERO_READ_SLEEP_MS) }.isSuccess
                    if (!slept) return null
                }

                else -> {
                    val aligned = read and EVEN_FRAME_MASK
                    if (aligned > 0) {
                        return session.resampler?.resample(buffer, aligned) ?: buffer.copyOf(aligned)
                    }
                }
            }
        }
        return null
    }

    private fun openPlaybackSession(): CaptureSession {
        var lastError: Throwable? = null
        for (rate in CAPTURE_RATE_CANDIDATES) {
            val attempt = runCatching { createAndStartSession(rate) }
            if (attempt.isSuccess) return attempt.getOrThrow()
            lastError = attempt.exceptionOrNull()
            Log.w(TAG, "AudioPlaybackCapture init failed at $rate Hz: ${lastError?.message}")
        }
        throw lastError ?: IllegalStateException("AudioRecord failed to initialize at any supported rate")
    }

    @SuppressLint("MissingPermission")
    private fun createAndStartSession(sampleRateHz: Int): CaptureSession {
        val candidate = createPlaybackRecord(sampleRateHz)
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
        val resampler = if (sampleRateHz == TARGET_SAMPLE_RATE) {
            null
        } else {
            PcmResampler(inputRateHz = sampleRateHz, outputRateHz = TARGET_SAMPLE_RATE, channels = CHANNELS)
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
                val candidate = runCatching { openPlaybackSession() }
                    .onFailure { Log.w(TAG, "Recovery attempt $attempt failed: ${it.message}") }
                    .getOrNull()
                if (candidate != null) {
                    Log.i(
                        TAG,
                        "Recovered AudioPlaybackCapture at ${candidate.captureRateHz} Hz (attempt $attempt)",
                    )
                    recovered = candidate
                }
            }
            attempt++
        }
        if (recovered == null) {
            Log.w(TAG, "Unable to recover AudioPlaybackCapture after $MAX_AUDIO_RECOVERIES attempts")
        }
        return recovered
    }

    private fun stopAndRelease() {
        isCapturing = false
        if (!released.compareAndSet(false, true)) return
        runCatching { micMixer?.close() }
        micMixer = null
        val activeRecord = record
        runCatching { activeRecord?.stop() }
        runCatching { readerThread?.join(READER_JOIN_MS) }
        readerThread = null
        runCatching { activeRecord?.release() }
        record = null
    }

    override fun close() = stopAndRelease()

    @SuppressLint("MissingPermission")
    private fun createPlaybackRecord(sampleRateHz: Int): AudioRecord {
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val audioFormat = AndroidAudioFormat.Builder()
            .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRateHz)
            .setChannelMask(AndroidAudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRateHz,
            AndroidAudioFormat.CHANNEL_IN_STEREO,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(MIN_BUFFER_FLOOR_BYTES)
        val builder = AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(captureConfig)
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(minBuffer * BUFFER_SLACK)
        context?.let { builder.setContext(it) }
        return builder.build()
    }

    private fun peakAmplitude(pcm: ByteArray): Int {
        var peak = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val raw = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toInt()
            val mag = if (raw < 0) -raw else raw
            if (mag > peak) peak = mag
            i += 2
        }
        return peak
    }

    private companion object {
        const val TAG = "AlacAudioEncoder"
        const val TARGET_SAMPLE_RATE = 44_100
        const val FALLBACK_SAMPLE_RATE = 48_000
        val CAPTURE_RATE_CANDIDATES = intArrayOf(TARGET_SAMPLE_RATE, FALLBACK_SAMPLE_RATE)
        const val CHANNELS = 2
        const val FRAME_SAMPLES = AlacEncoder.FRAME_SAMPLES
        const val MIN_BUFFER_FLOOR_BYTES = 4 * 1024
        const val BUFFER_SLACK = 4
        const val READER_JOIN_MS = 500L
        const val LOG_ZERO_READ_THRESHOLD = 50
        const val ZERO_READ_SLEEP_MS = 10L
        const val MAX_AUDIO_RECOVERIES = 3
        const val RECOVERY_DELAY_MS = 250L
        const val TELEMETRY_INTERVAL_MS = 5_000L
        const val EVEN_FRAME_MASK = 0xFFFFFFFC.toInt()
    }
}
