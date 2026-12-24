package com.dhatech.roku.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlin.math.pow

/**
 * Quietly lowers the built-in speaker's media volume when "Play on TV only" is
 * active, while returning a matching linear gain factor for [AudioPlaybackCapture]
 * so the AirPlay receiver still plays at full loudness.
 *
 * Uses only public [AudioManager] APIs: never mutes to 0 (which zeros out
 * playback capture before Android's capture tap) and immediately stops boosting
 * if the user raises volume manually or switches to headphones / Bluetooth.
 */
class PhoneSpeakerAttenuator(context: Context) {

    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile
    private var enabled: Boolean = false
    private var attenuated: Boolean = false
    private var savedVolumeIndex: Int = -1
    private var attenuatedIndex: Int = -1
    private var targetReferenceDb: Float = DEFAULT_REF_DB
    private var cachedGain: Float = 1.0f
    private var lastGainCheckMs: Long = 0L
    private var deviceCallbackRegistered: Boolean = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = onRouteChanged()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = onRouteChanged()
    }

    fun setEnabled(enable: Boolean) {
        if (enable) apply() else restore()
    }

    fun apply() {
        val manager = audioManager ?: return
        synchronized(lock) {
            enabled = true
            registerDeviceCallbackLocked(manager)
            applyIfNeededLocked(manager)
            cachedGain = computeGainLocked(manager)
            lastGainCheckMs = SystemClock.elapsedRealtime()
        }
    }

    fun restore() {
        val manager = audioManager
        synchronized(lock) {
            enabled = false
            unregisterDeviceCallbackLocked(manager)
            restoreSavedVolumeLocked(manager)
            cachedGain = 1.0f
            lastGainCheckMs = 0L
        }
    }

    /** Linear gain to apply to captured PCM frames; returns `1.0f` when inactive. */
    fun currentCompensationGain(): Float {
        if (!enabled) return 1.0f
        val manager = audioManager ?: return 1.0f
        return synchronized(lock) {
            if (!enabled || !attenuated) {
                1.0f
            } else {
                val now = SystemClock.elapsedRealtime()
                if (now - lastGainCheckMs >= GAIN_CACHE_MS) {
                    cachedGain = computeGainLocked(manager)
                    lastGainCheckMs = now
                }
                cachedGain
            }
        }
    }

    private fun onRouteChanged() {
        val manager = audioManager ?: return
        synchronized(lock) {
            if (!enabled) return
            applyIfNeededLocked(manager)
            cachedGain = computeGainLocked(manager)
            lastGainCheckMs = SystemClock.elapsedRealtime()
        }
    }

    private fun applyIfNeededLocked(manager: AudioManager) {
        val isFixed = runCatching { manager.isVolumeFixed }.getOrDefault(true)
        if (isFixed) return
        if (!isBuiltInSpeakerActive(manager)) {
            restoreSavedVolumeLocked(manager)
            return
        }
        if (attenuated) return

        val minIdx = runCatching { manager.getStreamMinVolume(AudioManager.STREAM_MUSIC) }
            .getOrDefault(1)
            .coerceAtLeast(1)
        val maxIdx = runCatching { manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        if (maxIdx < minIdx) return

        val currentIdx = runCatching { manager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        val targetIdx = findQuietTargetIndex(manager, minIdx, maxIdx)
        val refIdx = if (currentIdx > targetIdx) {
            currentIdx
        } else {
            ((maxIdx * DEFAULT_REF_NUMERATOR) / DEFAULT_REF_DENOMINATOR).coerceIn(targetIdx, maxIdx)
        }
        targetReferenceDb = safeStreamDb(manager, refIdx) ?: DEFAULT_REF_DB

        if (currentIdx in minIdx..targetIdx) {
            savedVolumeIndex = currentIdx
            attenuatedIndex = currentIdx
            attenuated = true
            return
        }

        val setOk = runCatching {
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0)
        }.isSuccess
        if (setOk) {
            val actualIdx = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val lowered = actualIdx < currentIdx || (currentIdx == 0 && actualIdx > 0)
            if (lowered) {
                savedVolumeIndex = currentIdx
                attenuatedIndex = actualIdx
                attenuated = true
                Log.i(TAG, "Speaker attenuated for TV audio mode: vol $currentIdx -> $actualIdx")
            } else {
                Log.w(TAG, "setStreamVolume($currentIdx -> $targetIdx) had no effect (actual=$actualIdx)")
            }
        }
    }

    private fun restoreSavedVolumeLocked(manager: AudioManager?) {
        if (attenuated && manager != null && savedVolumeIndex >= 0) {
            val current = runCatching { manager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
            if (current == attenuatedIndex) {
                runCatching { manager.setStreamVolume(AudioManager.STREAM_MUSIC, savedVolumeIndex, 0) }
                Log.i(TAG, "Restored speaker volume: $current -> $savedVolumeIndex")
            }
        }
        attenuated = false
        savedVolumeIndex = -1
        attenuatedIndex = -1
    }

    private fun computeGainLocked(manager: AudioManager): Float {
        if (!attenuated || !isBuiltInSpeakerActive(manager)) return 1.0f
        val liveVol = runCatching { manager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        val liveDb = if (liveVol > 0) safeStreamDb(manager, liveVol) else null
        val boostDb = if (liveDb != null) (targetReferenceDb - liveDb).coerceAtLeast(0f) else 0f
        return if (boostDb >= MIN_BOOST_DB) {
            10f.pow(boostDb / DB_TO_GAIN_DIVISOR).coerceIn(1.0f, MAX_GAIN)
        } else {
            1.0f
        }
    }

    private fun findQuietTargetIndex(manager: AudioManager, minIdx: Int, maxIdx: Int): Int =
        (minIdx..maxIdx).firstOrNull { idx ->
            val db = safeStreamDb(manager, idx)
            db != null && db >= MIN_CAPTURE_DB
        } ?: minIdx

    private fun isBuiltInSpeakerActive(manager: AudioManager): Boolean {
        val devices = runCatching { manager.getAudioDevicesForAttributes(MEDIA_ATTRIBUTES) }
            .getOrDefault(emptyList())
        return devices.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    private fun safeStreamDb(manager: AudioManager, index: Int): Float? {
        val db = runCatching {
            manager.getStreamVolumeDb(
                AudioManager.STREAM_MUSIC,
                index,
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            )
        }.getOrNull() ?: return null
        return db.takeIf { it.isFinite() && it > FLOOR_VALID_DB }
    }

    private fun registerDeviceCallbackLocked(manager: AudioManager) {
        if (deviceCallbackRegistered) return
        runCatching { manager.registerAudioDeviceCallback(deviceCallback, mainHandler) }
        deviceCallbackRegistered = true
    }

    private fun unregisterDeviceCallbackLocked(manager: AudioManager?) {
        if (!deviceCallbackRegistered || manager == null) return
        runCatching { manager.unregisterAudioDeviceCallback(deviceCallback) }
        deviceCallbackRegistered = false
    }

    private companion object {
        const val TAG = "PhoneSpeakerAttenuator"
        const val MIN_CAPTURE_DB = -28.0f
        const val DEFAULT_REF_DB = -6.0f
        const val FLOOR_VALID_DB = -90.0f
        const val MIN_BOOST_DB = 0.5f
        const val DB_TO_GAIN_DIVISOR = 20.0f
        const val MAX_GAIN = 25.0f
        const val GAIN_CACHE_MS = 250L
        const val DEFAULT_REF_NUMERATOR = 2
        const val DEFAULT_REF_DENOMINATOR = 3

        val MEDIA_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
    }
}
