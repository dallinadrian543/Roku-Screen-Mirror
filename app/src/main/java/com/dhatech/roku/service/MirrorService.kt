package com.dhatech.roku.service

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.dhatech.roku.KiteApplication
import com.dhatech.roku.MainActivity
import com.dhatech.roku.airplay.discovery.AirPlayReceiver
import com.dhatech.roku.airplay.discovery.PairingPath
import com.dhatech.roku.airplay.discovery.WifiNetworkResolver
import com.dhatech.roku.airplay.pairing.PairingException
import com.dhatech.roku.airplay.pairing.TlvError
import com.dhatech.roku.airplay.session.AirPlay2Session
import com.dhatech.roku.airplay.session.ErrorGuidance
import com.dhatech.roku.airplay.session.MirrorSession
import com.dhatech.roku.airplay.session.MirrorStream
import com.dhatech.roku.airplay.session.NaluRepacker
import com.dhatech.roku.airplay.session.PasswordRequiredException
import com.dhatech.roku.airplay.session.RaopAudioStream
import com.dhatech.roku.airplay.session.RaopSession
import com.dhatech.roku.airplay.session.SessionState
import com.dhatech.roku.audio.PhoneSpeakerAttenuator
import com.dhatech.roku.capture.AlacAudioEncoder
import com.dhatech.roku.capture.AudioFrameSource
import com.dhatech.roku.capture.AudioPcmSource
import com.dhatech.roku.capture.ScreenEncoder
import com.dhatech.roku.capture.VideoFormat
import com.dhatech.roku.cast.R
import com.dhatech.roku.logs.CrashRecorder
import com.dhatech.roku.settings.BitrateControlMode
import com.dhatech.roku.settings.MirrorSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service running AirPlay screen & audio casting, adaptive bitrate
 * congestion control, video call audio/mic routing, and transient auto-reconnect.
 */
@Suppress("LargeClass", "TooManyFunctions")
class MirrorService : Service() {

    private val serviceExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            CrashRecorder.recordNonFatal(this, "MirrorService.scope", throwable)
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + serviceExceptionHandler)
    private val cleanupLock = Any()
    private var sessionJob: Job? = null
    private var metricJob: Job? = null
    private var settingsObserverJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var boundNetwork: Network? = null

    private val speakerAttenuator by lazy { PhoneSpeakerAttenuator(this) }

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null

    @Volatile
    private var projectionRevoked: Boolean = false

    @Volatile
    private var manualStopRequested: Boolean = false

    @Volatile
    private var encoderFatalError: Throwable? = null

    @Volatile
    private var activeStreamingScope: CoroutineScope? = null

    private var encoder: ScreenEncoder? = null
    private var audioEncoder: AudioFrameSource? = null
    private var session: MirrorSession? = null
    private var raopSession: RaopSession? = null
    private var airPlay2Session: AirPlay2Session? = null

    @Volatile
    private var liveWidth: Int = 0

    @Volatile
    private var liveHeight: Int = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        MirrorController.onPublish = { KiteTileService.requestRefresh(this) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> stopMirroring()
            else -> Log.w(TAG, "Ignoring unknown action ${intent?.action}")
        }
        return START_NOT_STICKY
    }

    @Suppress("LongMethod")
    private fun handleStart(intent: Intent) {
        val receiver = runCatching {
            @Suppress("DEPRECATION")
            intent.getSerializableExtra(EXTRA_RECEIVER) as? SerializableReceiver
        }.getOrNull()
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }
        }.getOrNull()

        if (receiver == null || resultData == null) {
            Log.e(TAG, "Start request was missing the receiver or the projection grant")
            stopSelf()
            return
        }

        if (sessionJob?.isActive == true) {
            sessionJob?.cancel()
            cleanupAll()
        }

        val target = receiver.toReceiver()
        val audioOnly = intent.getBooleanExtra(EXTRA_AUDIO_ONLY, false)
        val videoOnly = intent.getBooleanExtra(EXTRA_VIDEO_ONLY, false)
        val useMicrophone = intent.getBooleanExtra(EXTRA_USE_MICROPHONE, false)
        MirrorController.recordTarget(CastTarget(target, audioOnly = audioOnly, videoOnly = videoOnly))
        MirrorController.publishMicSilenced(false)
        manualStopRequested = false
        projectionRevoked = false
        encoderFatalError = null

        val includesMic = useMicrophone && hasAudioPermission()
        val micType = if (includesMic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        val serviceTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or micType
        if (!startForegroundSafely(target, serviceTypes, includesMic)) return

        val mediaProjection = obtainMediaProjectionSafely(target, resultCode, resultData) ?: return
        registerProjectionCallback(mediaProjection)
        projection = mediaProjection
        acquireLocks()
        registerWifiNetworkMonitor()
        logRuntimeDiagnostics(audioOnly = audioOnly, videoOnly = videoOnly)
        startMetricNotificationObserver(target.name)
        startSettingsObserver(videoOnly)

        sessionJob = scope.launch {
            val settings = (application as KiteApplication).settingsRepository.current()
            speakerAttenuator.setEnabled(!videoOnly && settings.streamPhoneAudio && settings.tvAudioOnlyMode)
            if (settings.videoCallMode && settings.preferredOutputDeviceId != MirrorSettings.DEVICE_SYSTEM_DEFAULT) {
                (application as KiteApplication).audioRouting.applyOutputDevice(settings.preferredOutputDeviceId)
            }
            launchRequestedChain(
                target = target,
                mediaProjection = mediaProjection,
                intent = intent,
                settings = settings,
                audioOnly = audioOnly,
                videoOnly = videoOnly,
            )
        }
    }

    private fun startForegroundSafely(target: AirPlayReceiver, serviceTypes: Int, includesMic: Boolean): Boolean {
        val notification = buildNotification(target.name)
        val firstAttempt = runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceTypes)
        }
        val outcome = if (firstAttempt.isSuccess || !includesMic) {
            firstAttempt
        } else {
            Log.w(
                TAG,
                "startForeground with microphone failed; retrying mediaProjection only",
                firstAttempt.exceptionOrNull(),
            )
            runCatching {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            }
        }
        return outcome.isSuccess || failStartForeground(
            target,
            outcome.exceptionOrNull() ?: firstAttempt.exceptionOrNull(),
        )
    }

    private fun failStartForeground(target: AirPlayReceiver, error: Throwable?): Boolean {
        Log.e(TAG, "Unable to promote service to foreground", error)
        if (error != null) CrashRecorder.recordNonFatal(this, "startForeground", error)
        MirrorController.publish(
            SessionState.Failed(target, getString(R.string.error_projection_grant_invalid), error),
        )
        stopSelf()
        return false
    }

    private fun obtainMediaProjectionSafely(
        target: AirPlayReceiver,
        resultCode: Int,
        resultData: Intent,
    ): MediaProjection? {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val result = runCatching { manager?.getMediaProjection(resultCode, resultData) }
        val projection = result.getOrNull()
        if (projection != null) return projection
        val err = result.exceptionOrNull()
        if (err != null) {
            Log.e(TAG, "getMediaProjection threw while starting cast", err)
            CrashRecorder.recordNonFatal(this, "getMediaProjection", err)
        } else {
            Log.e(TAG, "getMediaProjection returned null; the grant was probably consumed already")
        }
        MirrorController.publish(
            SessionState.Failed(target, getString(R.string.error_projection_grant_invalid), err),
        )
        stopSelf()
        return null
    }

    private suspend fun launchRequestedChain(
        target: AirPlayReceiver,
        mediaProjection: MediaProjection,
        intent: Intent,
        settings: MirrorSettings,
        audioOnly: Boolean,
        videoOnly: Boolean,
    ) {
        if (target.isAudioOnly) {
            runAudioSession(target, mediaProjection)
        } else if (audioOnly && target.pairingPath == PairingPath.HAP) {
            runSessionWithReconnect(
                receiver = target,
                mediaProjection = mediaProjection,
                maxLongEdge = intent.qualityLongEdge(),
                frameRate = intent.qualityFrameRate(),
                bitRateOverride = intent.bitRateOverride(),
                settings = settings,
                videoOnly = false,
                skipVideo = true,
            )
        } else if (audioOnly) {
            runAudioSession(target, mediaProjection)
        } else {
            runSessionWithReconnect(
                receiver = target,
                mediaProjection = mediaProjection,
                maxLongEdge = intent.qualityLongEdge(),
                frameRate = intent.qualityFrameRate(),
                bitRateOverride = intent.bitRateOverride(),
                settings = settings,
                videoOnly = videoOnly,
                skipVideo = false,
            )
        }
    }

    private fun registerProjectionCallback(mediaProjection: MediaProjection) {
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                Log.w(TAG, "MediaProjection onStop() received (${runtimeStateSummary()})")
                projectionRevoked = true
                activeStreamingScope?.cancel()
            }
        }
        projectionCallback = cb
        runCatching {
            mediaProjection.registerCallback(cb, Handler(Looper.getMainLooper()))
        }
    }

    private fun startSettingsObserver(videoOnly: Boolean) {
        settingsObserverJob?.cancel()
        if (videoOnly) {
            speakerAttenuator.restore()
            return
        }
        settingsObserverJob = scope.launch {
            (application as KiteApplication).settingsRepository.settings.collect { latest ->
                speakerAttenuator.setEnabled(latest.streamPhoneAudio && latest.tvAudioOnlyMode)
            }
        }
    }

    private fun startMetricNotificationObserver(receiverName: String) {
        metricJob?.cancel()
        metricJob = scope.launch {
            var lastNotifyMs = 0L
            var lastStateClass: Class<out SessionState>? = null
            MirrorController.state.collect { state ->
                val metrics = metricsText(state) ?: return@collect
                val now = SystemClock.elapsedRealtime()
                val stateChanged = state::class.java != lastStateClass
                if (!stateChanged && now - lastNotifyMs < NOTIFICATION_UPDATE_INTERVAL_MS) {
                    return@collect
                }
                if (ContextCompat.checkSelfPermission(
                        this@MirrorService,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    return@collect
                }
                lastNotifyMs = now
                lastStateClass = state::class.java
                runCatching {
                    NotificationManagerCompat.from(this@MirrorService)
                        .notify(NOTIFICATION_ID, buildNotification(receiverName, metrics))
                }
            }
        }
    }

    private suspend fun runAudioSession(receiver: AirPlayReceiver, mediaProjection: MediaProjection) {
        if (!hasAudioPermission()) {
            Log.w(TAG, "Audio-only cast without RECORD_AUDIO; failing early")
            MirrorController.publish(SessionState.Failed(receiver, getString(R.string.error_audio_permission_needed)))
            stopSelf()
            return
        }
        if (receiver.features.supportsBufferedAudio || receiver.features.supportsPtp) {
            runAirPlay2AudioSession(receiver, mediaProjection)
        } else {
            runRaopAudioSession(receiver, mediaProjection)
        }
    }

    @Suppress("LongMethod")
    private suspend fun runAirPlay2AudioSession(receiver: AirPlayReceiver, mediaProjection: MediaProjection) {
        val app = application as KiteApplication
        val airPlay2 = AirPlay2Session(receiver, app.credentialStore, deviceName())
        airPlay2Session = airPlay2

        var audioJob: Job? = null
        try {
            MirrorController.publish(SessionState.Connecting(receiver))
            val stream = airPlay2.connect { MirrorController.requestPin(receiver) }
            recordSuccessfulEndpoint(receiver)
            MirrorController.publish(SessionState.StreamingAudio(receiver))

            val alac = AlacAudioEncoder(
                projection = mediaProjection,
                context = this@MirrorService,
                gainProvider = { speakerAttenuator.currentCompensationGain() },
            )
            audioEncoder = alac
            audioJob = scope.launch {
                try {
                    alac.frames().collect { frame ->
                        if (!frame.isCodecConfig) stream.send(frame.data)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Audio pump stopped", e)
                }
            }

            var lastBytes = 0L
            while (scope.isActive) {
                delay(STATS_INTERVAL_MS)
                val bytes = stream.bytesSent
                val kilobitsPerSecond = (bytes - lastBytes) * 8L / 1_000L
                lastBytes = bytes
                MirrorController.publish(SessionState.StreamingAudio(receiver, kilobitsPerSecond))
            }
        } catch (e: Exception) {
            Log.e(TAG, "AirPlay 2 audio session ended with an error", e)
            publishGuidanceFailure(receiver, e)
        } finally {
            audioJob?.cancel()
            cleanupAllAndStop()
        }
    }

    @Suppress("LongMethod")
    private suspend fun runRaopAudioSession(receiver: AirPlayReceiver, mediaProjection: MediaProjection) {
        val app = application as KiteApplication
        val raop = RaopSession(receiver, app.credentialStore)
        raopSession = raop

        var pcmSource: AudioPcmSource? = null
        var audioJob: Job? = null
        try {
            MirrorController.publish(SessionState.Connecting(receiver))
            val stream = try {
                raop.connect { MirrorController.requestPassword(receiver) }
            } catch (e: PasswordRequiredException) {
                publishGuidanceFailure(receiver, e)
                return
            }
            recordSuccessfulEndpoint(receiver)
            MirrorController.publish(SessionState.StreamingAudio(receiver))

            val pcm = AudioPcmSource(
                projection = mediaProjection,
                chunkBytes = RaopAudioStream.FRAME_BYTES,
                context = this@MirrorService,
                gainProvider = { speakerAttenuator.currentCompensationGain() },
            )
            pcmSource = pcm
            audioJob = scope.launch {
                try {
                    pcm.frames().collect { chunk -> stream.send(chunk) }
                } catch (e: Exception) {
                    Log.w(TAG, "Audio pump stopped", e)
                }
            }

            var lastBytes = 0L
            while (scope.isActive) {
                delay(STATS_INTERVAL_MS)
                val bytes = stream.bytesSent
                val kilobitsPerSecond = (bytes - lastBytes) * 8L / 1_000L
                lastBytes = bytes
                MirrorController.publish(SessionState.StreamingAudio(receiver, kilobitsPerSecond))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Audio session ended with an error", e)
            publishGuidanceFailure(receiver, e)
        } finally {
            audioJob?.cancel()
            runCatching { pcmSource?.close() }
            cleanupAllAndStop()
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongParameterList", "LongMethod")
    private suspend fun runSessionWithReconnect(
        receiver: AirPlayReceiver,
        mediaProjection: MediaProjection,
        maxLongEdge: Int,
        frameRate: Int,
        bitRateOverride: Int?,
        settings: MirrorSettings,
        videoOnly: Boolean,
        skipVideo: Boolean,
    ) {
        val initialFormat = buildVideoFormat(
            maxLongEdge = maxLongEdge,
            frameRate = frameRate,
            bitRateOverride = bitRateOverride,
            settings = settings,
        )
        val screenEncoder = if (skipVideo) {
            null
        } else {
            createPersistentScreenEncoder(
                mediaProjection = mediaProjection,
                format = initialFormat,
                maxLongEdge = maxLongEdge,
                bitRateOverride = bitRateOverride,
            )
        }
        encoder = screenEncoder

        var attempt = 0
        try {
            val encoderStarted = screenEncoder == null || runCatching { screenEncoder.start() }.onFailure { err ->
                publishGuidanceFailure(receiver, err as? Exception ?: IllegalStateException(err))
            }.isSuccess
            var keepRunning = encoderStarted

            while (keepRunning && shouldKeepCasting()) {
                val attemptStartedMs = SystemClock.elapsedRealtime()
                try {
                    runSingleMirrorSession(
                        receiver = receiver,
                        mediaProjection = mediaProjection,
                        initialFormat = initialFormat,
                        screenEncoder = screenEncoder,
                        settings = settings,
                        videoOnly = videoOnly,
                        skipVideo = skipVideo,
                    )
                    keepRunning = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (SystemClock.elapsedRealtime() - attemptStartedMs >= STABLE_SESSION_RESET_MS) {
                        attempt = 0
                    }
                    val advice = ErrorGuidance.analyze(e)
                    val canRetry = settings.autoReconnect &&
                        shouldKeepCasting() &&
                        encoderFatalError == null &&
                        advice.isTransient &&
                        attempt < MAX_RECONNECT_ATTEMPTS
                    if (!canRetry) {
                        publishGuidanceFailure(receiver, e)
                        keepRunning = false
                    } else {
                        attempt++
                        cleanupAttemptResourcesOnly()
                        Log.w(TAG, "Transient failure (${advice.title}); reconnect $attempt/$MAX_RECONNECT_ATTEMPTS", e)
                        MirrorController.publish(
                            SessionState.Reconnecting(
                                receiver = receiver,
                                attempt = attempt,
                                maxAttempts = MAX_RECONNECT_ATTEMPTS,
                                reason = advice.title,
                            ),
                        )
                        delay(RECONNECT_BASE_DELAY_MS * attempt)
                    }
                }
            }
        } finally {
            cleanupAllAndStop()
        }
    }

    private fun shouldKeepCasting(): Boolean = scope.isActive && !manualStopRequested && !projectionRevoked

    private fun buildVideoFormat(
        maxLongEdge: Int,
        frameRate: Int,
        bitRateOverride: Int?,
        settings: MirrorSettings,
    ): VideoFormat {
        val metrics = currentDisplayMetrics()
        return VideoFormat.forDisplay(
            displayWidth = metrics.widthPixels,
            displayHeight = metrics.heightPixels,
            maxLongEdge = maxLongEdge,
            frameRate = frameRate,
            bitRate = bitRateOverride,
        ).copy(
            keyFrameIntervalSeconds = settings.keyFrameIntervalSeconds,
            bitrateMode = settings.bitrateMode.toCaptureMode(),
            lowLatency = settings.lowLatencyMode,
            drmCompatibilityMode = settings.drmCompatibilityMode,
        )
    }

    private fun createPersistentScreenEncoder(
        mediaProjection: MediaProjection,
        format: VideoFormat,
        maxLongEdge: Int,
        bitRateOverride: Int?,
    ): ScreenEncoder {
        liveWidth = format.width
        liveHeight = format.height
        return ScreenEncoder(
            context = this,
            projection = mediaProjection,
            format = format,
            maxLongEdge = maxLongEdge,
            bitRateOverride = bitRateOverride,
        ).apply {
            onDimensionsChanged = { width, height ->
                this@MirrorService.liveWidth = width
                this@MirrorService.liveHeight = height
            }
            onProjectionStopped = {
                projectionRevoked = true
                activeStreamingScope?.cancel()
            }
            onFatalError = { err ->
                encoderFatalError = err
                activeStreamingScope?.cancel()
            }
        }
    }

    // Propagates lost-connection and cancellation errors back to runSessionWithReconnect.
    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList", "ThrowsCount")
    private suspend fun runSingleMirrorSession(
        receiver: AirPlayReceiver,
        mediaProjection: MediaProjection,
        initialFormat: VideoFormat,
        screenEncoder: ScreenEncoder?,
        settings: MirrorSettings,
        videoOnly: Boolean,
        skipVideo: Boolean,
    ) {
        val encodeWidth = liveWidth.takeIf { it > 0 } ?: initialFormat.width
        val encodeHeight = liveHeight.takeIf { it > 0 } ?: initialFormat.height
        Log.i(
            TAG,
            "Encoding ${encodeWidth}x$encodeHeight@${initialFormat.frameRate} " +
                "mode=${initialFormat.bitrateMode} ll=${initialFormat.lowLatency} " +
                "at ${initialFormat.bitRate / 1_000_000.0} Mbps",
        )

        val app = application as KiteApplication
        val wifi = WifiNetworkResolver.find(application).network
        if (wifi != null) {
            boundNetwork = wifi
            runCatching {
                getSystemService(ConnectivityManager::class.java).bindProcessToNetwork(wifi)
            }
        } else {
            Log.w(TAG, "No active Wi-Fi network handle found during connect; leaving default routing")
        }

        val mirrorSession = MirrorSession(
            receiver = receiver,
            credentialStore = app.credentialStore,
            clientName = deviceName(),
        )
        session = mirrorSession

        var connectionLostError: Throwable? = null
        val streamingScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + serviceExceptionHandler)
        activeStreamingScope = streamingScope
        mirrorSession.onConnectionLost = { error ->
            connectionLostError = error
            streamingScope.cancel()
        }

        val stateRelayJob = streamingScope.launch {
            mirrorSession.state.collect { st ->
                if (st !is SessionState.Failed) {
                    MirrorController.publish(st)
                }
            }
        }

        var audioJob: Job? = null
        var statsJob: Job? = null
        try {
            val stream = mirrorSession.connect(
                width = encodeWidth,
                height = encodeHeight,
                frameRate = initialFormat.frameRate,
                pinProvider = { MirrorController.requestPin(receiver) },
                passwordProvider = { MirrorController.requestPassword(receiver) },
                videoEnabled = !skipVideo,
                lowLatencyMode = settings.lowLatencyMode,
            )
            recordSuccessfulEndpoint(receiver)

            audioEncoder = buildAudioEncoder(
                mediaProjection = mediaProjection,
                mirrorSession = mirrorSession,
                settings = settings,
                videoOnly = videoOnly,
            )

            audioJob = audioEncoder?.let { audio ->
                streamingScope.launch {
                    try {
                        pumpAudio(audio, mirrorSession)
                    } catch (e: Exception) {
                        Log.w(TAG, "Audio feed stopped", e)
                    }
                }
            }

            statsJob = startStatsAndCongestionTicker(
                tickerScope = streamingScope,
                mirrorSession = mirrorSession,
                stream = stream,
                screenEncoder = screenEncoder,
                targetBitRate = initialFormat.bitRate,
                adaptiveEnabled = settings.bitrateMode == BitrateControlMode.AUTO,
            )

            if (screenEncoder != null && stream != null) {
                streamVideoFromPersistentEncoder(screenEncoder, stream)
            } else {
                streamingScope.launch { delay(Long.MAX_VALUE) }.join()
            }
            encoderFatalError?.let { throw it }
            connectionLostError?.let { throw it }
        } catch (e: CancellationException) {
            encoderFatalError?.let { throw it }
            val lost = connectionLostError
            if (lost != null) throw lost
            throw e
        } finally {
            activeStreamingScope = null
            statsJob?.cancel()
            audioJob?.cancel()
            stateRelayJob.cancel()
            streamingScope.cancel()
            cleanupAttemptResourcesOnly()
        }
    }

    private suspend fun streamVideoFromPersistentEncoder(screenEncoder: ScreenEncoder, stream: MirrorStream) {
        var sentConfig = false
        screenEncoder.latestCodecConfig?.let { cached ->
            val sets = NaluRepacker.parseParameterSets(cached.data)
            if (sets != null) {
                stream.sendCodecConfig(sets, liveWidth, liveHeight, cached.presentationTimeUs)
                sentConfig = true
            }
        }
        screenEncoder.requestKeyFrame()
        screenEncoder.encodedFrames
            .buffer(
                FRAME_BUFFER,
                onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
            )
            .collect { frame ->
                if (frame.isCodecConfig) {
                    val sets = NaluRepacker.parseParameterSets(frame.data) ?: return@collect
                    stream.sendCodecConfig(sets, liveWidth, liveHeight, frame.presentationTimeUs)
                    sentConfig = true
                    return@collect
                }
                if (!sentConfig) return@collect
                stream.sendVideoFrame(frame.data, frame.presentationTimeUs)
            }
    }

    private fun buildAudioEncoder(
        mediaProjection: MediaProjection,
        mirrorSession: MirrorSession,
        settings: MirrorSettings,
        videoOnly: Boolean,
    ): AudioFrameSource? {
        if (videoOnly || !settings.streamPhoneAudio) {
            Log.i(
                TAG,
                "Audio capture disabled (videoOnly=$videoOnly, streamPhoneAudio=${settings.streamPhoneAudio})",
            )
            return null
        }
        if (!hasAudioPermission()) {
            Log.w(TAG, "RECORD_AUDIO not granted; casting video without sound")
            return null
        }
        val sink = when {
            mirrorSession.modernAudio != null -> "modern"
            mirrorSession.audioStream != null -> "legacy"
            else -> null
        }
        if (sink == null) {
            Log.w(TAG, "Receiver did not establish an audio stream; casting video without sound")
            return null
        }
        Log.i(TAG, "Starting phone audio capture (sink=$sink, tvAudioOnly=${settings.tvAudioOnlyMode})")

        val app = application as KiteApplication
        val audioManager = getSystemService(AudioManager::class.java)
        val preferredMic = if (settings.videoCallMode) {
            app.audioRouting.resolveInputDevice(settings.preferredMicDeviceId)
        } else {
            null
        }
        return AlacAudioEncoder(
            projection = mediaProjection,
            context = this@MirrorService,
            mixMicrophone = settings.videoCallMode && settings.mixMicrophoneInCalls,
            preferredMicDevice = preferredMic,
            audioManager = audioManager,
            onMicSilencedChanged = { silenced -> MirrorController.publishMicSilenced(silenced) },
            gainProvider = { speakerAttenuator.currentCompensationGain() },
        )
    }

    @Suppress("LongParameterList")
    private fun startStatsAndCongestionTicker(
        tickerScope: CoroutineScope,
        mirrorSession: MirrorSession,
        stream: MirrorStream?,
        screenEncoder: ScreenEncoder?,
        targetBitRate: Int,
        adaptiveEnabled: Boolean,
    ): Job = tickerScope.launch {
        var currentBitRate = targetBitRate
        var lastSlowWrites = 0L
        var stableTicks = 0
        var lockRefreshTicks = 0
        while (isActive) {
            delay(STATS_INTERVAL_MS)
            lockRefreshTicks++
            if (lockRefreshTicks >= WAKELOCK_RENEW_TICKS) {
                lockRefreshTicks = 0
                ensureLocksHeld()
            }
            mirrorSession.refreshStatistics()
            if (!adaptiveEnabled || stream == null || screenEncoder == null) continue
            val stats = stream.statistics
            val slowDelta = stats.slowWriteCount - lastSlowWrites
            lastSlowWrites = stats.slowWriteCount
            if (slowDelta > 0 || stats.lastWriteMs >= CONGESTION_WRITE_MS) {
                stableTicks = 0
                val reduced = (currentBitRate * 0.80).toInt().coerceAtLeast(VideoFormat.BIT_RATE_MIN_BPS)
                if (reduced < currentBitRate) {
                    currentBitRate = reduced
                    screenEncoder.setBitRate(currentBitRate)
                    screenEncoder.requestKeyFrame()
                    Log.i(TAG, "[ABR] Wi-Fi congestion detected -> stepped bitrate to ${currentBitRate / 1000} kbps")
                }
            } else {
                stableTicks++
                if (stableTicks >= ABR_RECOVERY_TICKS && currentBitRate < targetBitRate) {
                    stableTicks = 0
                    val raised = (currentBitRate * 1.10).toInt().coerceAtMost(targetBitRate)
                    if (raised > currentBitRate) {
                        currentBitRate = raised
                        screenEncoder.setBitRate(currentBitRate)
                        Log.i(TAG, "[ABR] Link recovered -> stepped bitrate to ${currentBitRate / 1000} kbps")
                    }
                }
            }
        }
    }

    private fun recordSuccessfulEndpoint(receiver: AirPlayReceiver) {
        val host = receiver.address.hostAddress ?: return
        scope.launch(Dispatchers.IO) {
            runCatching {
                (application as KiteApplication).settingsRepository.addKnownEndpoint(host, receiver.port)
            }
        }
    }

    private fun publishGuidanceFailure(receiver: AirPlayReceiver, e: Exception) {
        val requiresRepairing = e is PairingException &&
            e.message?.contains("re-pairing", ignoreCase = true) == true
        if (e is PairingException && e.tlvError == TlvError.BACKOFF) {
            MirrorController.publish(
                SessionState.Failed(receiver, getString(R.string.error_pairing_throttled), e, requiresRepairing),
            )
            return
        }
        val advice = ErrorGuidance.analyze(e)
        val combined = "${advice.title}: ${advice.detail}\n${advice.hint}"
        MirrorController.publish(
            SessionState.Failed(receiver, combined, e, requiresRepairing),
        )
    }

    private suspend fun pumpAudio(encoder: AudioFrameSource, session: MirrorSession) {
        session.modernAudio?.let { modern ->
            encoder.frames().collect { frame ->
                if (!frame.isCodecConfig) modern.sendDataFrame(frame.data)
            }
            return
        }
        val stream = session.audioStream ?: return
        stream.sendPrimingPackets()
        encoder.frames().collect { frame ->
            if (!frame.isCodecConfig) {
                stream.sendAudioFrame(frame.data)
            }
        }
    }

    private fun stopMirroring() {
        manualStopRequested = true
        sessionJob?.cancel()
        scope.launch(Dispatchers.IO) { cleanupAll() }
        MirrorController.publishMicSilenced(false)
        MirrorController.publish(SessionState.Idle)
        stopSelf()
    }

    private fun cleanupAttemptResourcesOnly() = synchronized(cleanupLock) {
        runCatching { audioEncoder?.close() }
        runCatching { session?.close() }
        runCatching { raopSession?.close() }
        runCatching { airPlay2Session?.close() }
        audioEncoder = null
        session = null
        raopSession = null
        airPlay2Session = null
    }

    private fun cleanupAllAndStop() {
        cleanupAll()
        val current = MirrorController.state.value
        if (current !is SessionState.Idle && current !is SessionState.Failed) {
            MirrorController.publishMicSilenced(false)
            MirrorController.publish(SessionState.Idle)
        }
        stopSelf()
    }

    private fun cleanupAll() = synchronized(cleanupLock) {
        metricJob?.cancel()
        metricJob = null
        settingsObserverJob?.cancel()
        settingsObserverJob = null
        cleanupAttemptResourcesOnly()
        runCatching { encoder?.close() }
        encoder = null
        projectionCallback?.let { cb -> runCatching { projection?.unregisterCallback(cb) } }
        projectionCallback = null
        runCatching { projection?.stop() }
        projection = null
        releaseLocks()
        unregisterWifiNetworkMonitor()
        runCatching { speakerAttenuator.restore() }
        runCatching { (application as KiteApplication).audioRouting.restoreDefaultRouting() }
        boundNetwork = null
        runCatching {
            getSystemService(ConnectivityManager::class.java)
                ?.bindProcessToNetwork(null)
        }
    }

    private fun acquireLocks() {
        val power = getSystemService(PowerManager::class.java)
        wakeLock = runCatching {
            power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)?.apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }.onFailure {
            Log.w(TAG, "Unable to acquire partial wake lock", it)
        }.getOrNull()
        wifiLock = createAndAcquireWifiLock()
    }

    private fun createAndAcquireWifiLock(): WifiManager.WifiLock? {
        val wifi = getSystemService(WifiManager::class.java) ?: return null
        val modes = intArrayOf(
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF,
        )
        for (mode in modes) {
            val lock = runCatching { wifi.createWifiLock(mode, WIFI_LOCK_TAG) }.getOrNull() ?: continue
            lock.setReferenceCounted(false)
            runCatching { lock.acquire() }
            if (lock.isHeld) return lock
        }
        return null
    }

    private fun ensureLocksHeld() {
        runCatching { wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS) }
        if (wifiLock?.isHeld != true) {
            wifiLock = createAndAcquireWifiLock()
        }
    }

    private fun registerWifiNetworkMonitor() {
        unregisterWifiNetworkMonitor()
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (boundNetwork == null) {
                    boundNetwork = network
                    runCatching { cm.bindProcessToNetwork(network) }
                    Log.i(TAG, "Bound casting process to Wi-Fi network $network")
                }
            }

            override fun onLost(network: Network) {
                if (boundNetwork == network) {
                    Log.w(TAG, "Bound Wi-Fi network $network lost (${runtimeStateSummary()})")
                    boundNetwork = null
                    runCatching { cm.bindProcessToNetwork(null) }
                }
            }
        }
        runCatching {
            cm.registerNetworkCallback(request, callback)
            wifiNetworkCallback = callback
        }.onFailure { err ->
            Log.w(TAG, "Unable to register Wi-Fi NetworkCallback", err)
        }
    }

    private fun unregisterWifiNetworkMonitor() {
        val cb = wifiNetworkCallback ?: return
        wifiNetworkCallback = null
        runCatching {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
    }

    private fun logRuntimeDiagnostics(audioOnly: Boolean, videoOnly: Boolean) {
        Log.i(
            TAG,
            "[CAST-START] audioOnly=$audioOnly videoOnly=$videoOnly ${runtimeStateSummary()}",
        )
    }

    private fun runtimeStateSummary(): String {
        val power = getSystemService(PowerManager::class.java)
        val activity = getSystemService(ActivityManager::class.java)
        val usage = getSystemService(UsageStatsManager::class.java)
        val localNet = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_LOCAL_NETWORK) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return "sdk=${Build.VERSION.SDK_INT} " +
            "batteryExempt=${power?.isIgnoringBatteryOptimizations(packageName)} " +
            "powerSave=${power?.isPowerSaveMode} " +
            "bgRestricted=${activity?.isBackgroundRestricted} " +
            "bucket=${usage?.appStandbyBucket} " +
            "recAudio=${hasAudioPermission()} " +
            "localNet=$localNet " +
            "wakeHeld=${wakeLock?.isHeld} " +
            "wifiHeld=${wifiLock?.isHeld}"
    }

    private fun metricsText(state: SessionState): String? = when (state) {
        is SessionState.Mirroring -> getString(
            R.string.mirroring_resolution,
            state.width,
            state.height,
            state.frameRate,
        ) + "  ·  " + rateText(state.kilobitsPerSecond)

        is SessionState.StreamingAudio -> rateText(state.kilobitsPerSecond)

        is SessionState.Reconnecting -> getString(
            R.string.state_reconnecting_progress,
            state.attempt,
            state.maxAttempts,
        )

        else -> null
    }

    private fun rateText(kilobitsPerSecond: Long): String = if (kilobitsPerSecond < 1_000) {
        getString(R.string.mirroring_rate_kbps, kilobitsPerSecond)
    } else {
        getString(R.string.mirroring_rate_mbps, kilobitsPerSecond / 1000.0f)
    }

    private fun buildNotification(receiverName: String, metrics: String? = null): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, KiteApplication.CHANNEL_ID_MIRRORING)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(getString(R.string.notification_title, receiverName))
            .setContentText(metrics ?: getString(R.string.notification_text))
            .setContentIntent(contentIntent)
            .addAction(0, getString(R.string.notification_stop), stopIntent)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun deviceName(): String = Settings.Global.getString(contentResolver, "device_name")
        ?: Build.MODEL
        ?: "Android"

    @Suppress("DEPRECATION")
    private fun currentDisplayMetrics(): DisplayMetrics {
        val metrics = DisplayMetrics()
        val window = getSystemService(WindowManager::class.java) ?: return resources.displayMetrics
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = window.currentWindowMetrics.bounds
                metrics.apply {
                    widthPixels = bounds.width()
                    heightPixels = bounds.height()
                    densityDpi = resources.configuration.densityDpi
                }
            } else {
                window.defaultDisplay.getRealMetrics(metrics)
                metrics
            }
        }.getOrElse { resources.displayMetrics }
    }

    private fun Intent.qualityLongEdge(): Int = getIntExtra(EXTRA_MAX_LONG_EDGE, DEFAULT_MAX_LONG_EDGE)

    private fun Intent.qualityFrameRate(): Int = getIntExtra(EXTRA_FRAME_RATE, DEFAULT_FRAME_RATE)

    private fun Intent.bitRateOverride(): Int? = getIntExtra(EXTRA_BIT_RATE, 0).takeIf { it > 0 }

    override fun onTimeout(startId: Int) {
        Log.e(TAG, "Foreground service timeout (startId=$startId, ${runtimeStateSummary()})")
        cleanupAllAndStop()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.e(TAG, "Foreground service timeout (startId=$startId, fgsType=$fgsType, ${runtimeStateSummary()})")
        cleanupAllAndStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Log.w(TAG, "onTrimMemory(level=$level, ${runtimeStateSummary()})")
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Log.w(TAG, "onLowMemory(${runtimeStateSummary()})")
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep foreground casting alive when the user switches away or swipes Recents.
        Log.d(TAG, "Task removed while service active; continuing foreground cast (${runtimeStateSummary()})")
    }

    override fun onDestroy() {
        Log.i(TAG, "MirrorService onDestroy (manualStop=$manualStopRequested, revoked=$projectionRevoked)")
        cleanupAll()
        scope.cancel()
        MirrorController.onPublish = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MirrorService"
        private const val NOTIFICATION_ID = 1001
        private const val WAKE_LOCK_TAG = "roku:mirroring"
        private const val WIFI_LOCK_TAG = "roku:wifi_low_latency"
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L
        private const val WAKELOCK_RENEW_TICKS = 60
        private const val STATS_INTERVAL_MS = 1_000L
        private const val NOTIFICATION_UPDATE_INTERVAL_MS = 2_000L
        private const val FRAME_BUFFER = 6
        private const val DEFAULT_MAX_LONG_EDGE = 1920
        private const val DEFAULT_FRAME_RATE = 30
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val RECONNECT_BASE_DELAY_MS = 1_500L
        private const val STABLE_SESSION_RESET_MS = 15_000L
        private const val CONGESTION_WRITE_MS = 45L
        private const val ABR_RECOVERY_TICKS = 5

        const val ACTION_START = "com.dhatech.roku.cast.START"
        const val ACTION_STOP = "com.dhatech.roku.cast.STOP"

        private const val EXTRA_RECEIVER = "receiver"
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_RESULT_DATA = "resultData"
        private const val EXTRA_MAX_LONG_EDGE = "maxLongEdge"
        private const val EXTRA_FRAME_RATE = "frameRate"
        private const val EXTRA_BIT_RATE = "bitRate"
        private const val EXTRA_AUDIO_ONLY = "audioOnly"
        private const val EXTRA_VIDEO_ONLY = "videoOnly"
        private const val EXTRA_USE_MICROPHONE = "useMicrophone"

        @Suppress("LongParameterList")
        fun start(
            context: Context,
            receiver: AirPlayReceiver,
            resultCode: Int,
            resultData: Intent,
            maxLongEdge: Int,
            frameRate: Int = DEFAULT_FRAME_RATE,
            bitRate: Int = 0,
            audioOnly: Boolean = false,
            videoOnly: Boolean = false,
            useMicrophone: Boolean = false,
        ) {
            val intent = Intent(context, MirrorService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RECEIVER, SerializableReceiver.from(receiver))
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
                putExtra(EXTRA_MAX_LONG_EDGE, maxLongEdge)
                putExtra(EXTRA_FRAME_RATE, frameRate)
                putExtra(EXTRA_BIT_RATE, bitRate)
                putExtra(EXTRA_AUDIO_ONLY, audioOnly)
                putExtra(EXTRA_VIDEO_ONLY, videoOnly)
                putExtra(EXTRA_USE_MICROPHONE, useMicrophone)
            }
            runCatching {
                context.startForegroundService(intent)
            }.onFailure { err ->
                Log.e(TAG, "Unable to start MirrorService in foreground", err)
                CrashRecorder.recordNonFatal(context, "MirrorService.start", err)
                MirrorController.publish(
                    SessionState.Failed(receiver, context.getString(R.string.error_projection_grant_invalid), err),
                )
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, MirrorService::class.java).setAction(ACTION_STOP),
                )
            }.onFailure { err ->
                Log.w(TAG, "Unable to deliver stop intent to MirrorService", err)
            }
        }
    }
}
