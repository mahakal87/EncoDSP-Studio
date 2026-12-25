package com.mahakal87.encodsp

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.util.concurrent.TimeUnit

internal object PlaybackServiceState {
    @Volatile
    var trackName: String = "No local track selected"

    @Volatile
    var isPlaying: Boolean = false

    @Volatile
    var isPrepared: Boolean = false

    @Volatile
    var error: String? = null

    @Volatile
    var routeLabel: String = "Speaker · DSP bypassed"
}

internal object OboePlaybackServiceBridge {
    private val lock = Any()
    @Volatile
    private var activePlayer: OboeFilePlayer? = null
    private var pendingStart: CompletableDeferred<Boolean>? = null

    suspend fun start(context: Context, player: OboeFilePlayer, trackName: String): Boolean {
        val completion = CompletableDeferred<Boolean>()
        synchronized(lock) {
            activePlayer = player
            pendingStart?.complete(false)
            pendingStart = completion
        }
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, LocalPlaybackService::class.java)
                    .setAction(LocalPlaybackService.ACTION_START_OBOE)
                    .putExtra(LocalPlaybackService.EXTRA_TRACK_NAME, trackName),
            )
            return withTimeout(FOCUS_REQUEST_TIMEOUT_MS) { completion.await() }
        } catch (exception: RuntimeException) {
            synchronized(lock) {
                if (pendingStart === completion) pendingStart = null
                if (activePlayer === player) activePlayer = null
            }
            throw exception
        } finally {
            synchronized(lock) {
                if (pendingStart === completion) pendingStart = null
            }
        }
    }

    fun completeStart(granted: Boolean) {
        synchronized(lock) {
            pendingStart?.complete(granted)
            pendingStart = null
            if (!granted) activePlayer = null
        }
    }

    fun stop(context: Context, player: OboeFilePlayer) {
        val wasActive = synchronized(lock) {
            if (activePlayer !== player) return
            activePlayer = null
            pendingStart?.complete(false)
            pendingStart = null
            true
        }
        if (wasActive) {
            context.startService(
                Intent(context, LocalPlaybackService::class.java)
                    .setAction(LocalPlaybackService.ACTION_STOP_OBOE),
            )
        }
    }

    fun clearPlayer(player: OboeFilePlayer) {
        synchronized(lock) {
            if (activePlayer === player) activePlayer = null
        }
    }

    fun clearForFocusLoss() {
        synchronized(lock) {
            activePlayer = null
            pendingStart?.complete(false)
            pendingStart = null
        }
    }

    fun hasActivePlayback(): Boolean = activePlayer?.isPlaying == true

    fun hasRegisteredPlayer(): Boolean = activePlayer != null

    fun onTransientFocusLoss() {
        activePlayer?.handleAudioFocusLoss()
    }

    fun onPermanentFocusLoss() {
        activePlayer?.handleAudioFocusLoss()
    }

    fun onFocusGain() {
        activePlayer?.handleAudioFocusGain()
    }

    fun onTransientTimeout() {
        activePlayer?.handleAudioFocusLoss()
        clearForFocusLoss()
    }

    private const val FOCUS_REQUEST_TIMEOUT_MS = 5_000L
}

class LocalPlaybackService : MediaSessionService() {
    private lateinit var audioManager: AudioManager
    private lateinit var player: ExoPlayer
    private lateinit var mediaSession: MediaSession
    private lateinit var focusRequest: AudioFocusRequest
    private val mainHandler = Handler(Looper.getMainLooper())
    private var transientFocusLostAt = 0L
    private var resumeAfterTransientLoss = false
    private var resumeOboeAfterTransientLoss = false
    private var oboeTransientFocusLostAt = 0L
    private var previousVolume = 1f

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                resumeAfterTransientLoss = player.isPlaying
                resumeOboeAfterTransientLoss = OboePlaybackServiceBridge.hasActivePlayback()
                transientFocusLostAt = SystemClock.elapsedRealtime()
                oboeTransientFocusLostAt = transientFocusLostAt
                player.pause()
                OboePlaybackServiceBridge.onTransientFocusLoss()
                mainHandler.removeCallbacks(stopAfterInterruption)
                mainHandler.postDelayed(stopAfterInterruption, TRANSIENT_TIMEOUT_MS)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                previousVolume = player.volume
                player.volume = DUCK_VOLUME
                if (OboePlaybackServiceBridge.hasActivePlayback()) {
                    resumeOboeAfterTransientLoss = true
                    oboeTransientFocusLostAt = SystemClock.elapsedRealtime()
                    OboePlaybackServiceBridge.onTransientFocusLoss()
                    mainHandler.removeCallbacks(stopAfterInterruption)
                    mainHandler.postDelayed(stopAfterInterruption, TRANSIENT_TIMEOUT_MS)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                player.volume = previousVolume
                val interruptionDuration = SystemClock.elapsedRealtime() - transientFocusLostAt
                if (resumeAfterTransientLoss && interruptionDuration < TRANSIENT_TIMEOUT_MS) {
                    resumeAfterTransientLoss = false
                    player.play()
                }
                val oboeInterruptionDuration =
                    SystemClock.elapsedRealtime() - oboeTransientFocusLostAt
                if (
                    resumeOboeAfterTransientLoss &&
                    oboeInterruptionDuration < TRANSIENT_TIMEOUT_MS
                ) {
                    resumeOboeAfterTransientLoss = false
                    OboePlaybackServiceBridge.onFocusGain()
                }
                mainHandler.removeCallbacks(stopAfterInterruption)
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeAfterTransientLoss = false
                resumeOboeAfterTransientLoss = false
                player.pause()
                OboePlaybackServiceBridge.onPermanentFocusLoss()
                OboePlaybackServiceBridge.clearForFocusLoss()
                stopSelf()
            }
        }
        publishPlaybackState()
    }

    private val focusRequestAudioAttributes = PlatformAudioAttributes.Builder()
        .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
        .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = updateRoute()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = updateRoute()
    }

    private val stopAfterInterruption = Runnable {
        val exoTimedOut = resumeAfterTransientLoss &&
            SystemClock.elapsedRealtime() - transientFocusLostAt >= TRANSIENT_TIMEOUT_MS
        val oboeTimedOut = resumeOboeAfterTransientLoss &&
            SystemClock.elapsedRealtime() - oboeTransientFocusLostAt >= TRANSIENT_TIMEOUT_MS
        if (exoTimedOut || oboeTimedOut) {
            resumeAfterTransientLoss = false
            resumeOboeAfterTransientLoss = false
            if (exoTimedOut) player.stop()
            if (oboeTimedOut) OboePlaybackServiceBridge.onTransientTimeout()
            stopOboeForegroundIfIdle()
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)
        createNotificationChannel()
        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(focusRequestAudioAttributes)
            .setOnAudioFocusChangeListener(audioFocusListener, mainHandler)
            .setWillPauseWhenDucked(true)
            .build()

        val audioProcessor = PlaybackAudioProcessor()
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                @Suppress("UNUSED_PARAMETER") enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink =
                DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setAudioProcessors(arrayOf(audioProcessor))
                    .build()
        }
        player = ExoPlayer.Builder(this, renderersFactory)
            .setHandleAudioBecomingNoisy(true)
            .build()
        player.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            false,
        )
        player.addListener(playbackListener)
        mediaSession = MediaSession.Builder(this, player).build()
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        NativeAudioEngine.setDspEnabled(studioPreferences().getBoolean(KEY_DSP_ENABLED, true))
        updateRoute()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_OBOE -> startOboeForeground(intent)
            ACTION_STOP_OBOE -> stopOboePlayback()
            ACTION_PLAY_URI -> {
                val uri = intent.data
                if (uri == null) {
                    PlaybackServiceState.error = "No local audio file was provided."
                } else if (requestAudioFocus()) {
                    PlaybackServiceState.trackName =
                        intent.getStringExtra(EXTRA_TRACK_NAME) ?: "Local audio"
                    PlaybackServiceState.error = null
                    player.setMediaItem(
                        MediaItem.Builder()
                            .setUri(uri)
                            .setMediaMetadata(
                                androidx.media3.common.MediaMetadata.Builder()
                                    .setTitle(PlaybackServiceState.trackName)
                                    .build(),
                            )
                            .build(),
                    )
                    player.prepare()
                    player.play()
                } else {
                    PlaybackServiceState.error = "Audio focus is unavailable."
                }
            }
            ACTION_PAUSE -> player.pause()
            ACTION_RESUME -> if (requestAudioFocus()) player.play()
            ACTION_STOP -> {
                player.stop()
                stopSelf()
            }
            ACTION_SET_DSP -> {
                val enabled = intent.getBooleanExtra(EXTRA_DSP_ENABLED, true)
                studioPreferences().edit().putBoolean(KEY_DSP_ENABLED, enabled).apply()
                NativeAudioEngine.setDspEnabled(enabled)
            }
        }
        publishPlaybackState()
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession =
        mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (
            !player.isPlaying &&
            !OboePlaybackServiceBridge.hasActivePlayback() &&
            !resumeOboeAfterTransientLoss
        ) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        OboePlaybackServiceBridge.onPermanentFocusLoss()
        OboePlaybackServiceBridge.clearForFocusLoss()
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        audioManager.abandonAudioFocusRequest(focusRequest)
        player.removeListener(playbackListener)
        mediaSession.release()
        player.release()
        PlaybackServiceState.isPlaying = false
        PlaybackServiceState.isPrepared = false
        super.onDestroy()
    }

    private val playbackListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = publishPlaybackState()
        override fun onPlaybackStateChanged(playbackState: Int) = publishPlaybackState()
    }

    private fun requestAudioFocus(): Boolean =
        audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED

    private fun startOboeForeground(intent: Intent) {
        val trackName = intent.getStringExtra(EXTRA_TRACK_NAME) ?: "Local audio"
        startForeground(
            OBOE_NOTIFICATION_ID,
            oboeNotification(trackName),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        val granted = requestAudioFocus()
        OboePlaybackServiceBridge.completeStart(granted)
        if (!granted || !OboePlaybackServiceBridge.hasRegisteredPlayer()) {
            if (granted) audioManager.abandonAudioFocusRequest(focusRequest)
            stopOboeForegroundIfIdle()
            if (!granted) PlaybackServiceState.error = "Audio focus is unavailable."
        } else {
            PlaybackServiceState.trackName = trackName
            PlaybackServiceState.error = null
        }
    }

    private fun stopOboePlayback() {
        resumeOboeAfterTransientLoss = false
        audioManager.abandonAudioFocusRequest(focusRequest)
        stopOboeForegroundIfIdle()
    }

    private fun stopOboeForegroundIfIdle() {
        if (player.isPlaying || OboePlaybackServiceBridge.hasActivePlayback()) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (player.playbackState == Player.STATE_IDLE) stopSelf()
    }

    private fun oboeNotification(trackName: String): Notification =
        NotificationCompat.Builder(this, OBOE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Playing $trackName")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .build()

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                OBOE_CHANNEL_ID,
                "Local audio playback",
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun updateRoute() {
        val hasPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED
        val outputs = if (hasPermission) {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        } else {
            emptyList()
        }
        val encoConnected = outputs.any { device ->
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
                (device.productName.contains("Enco Buds3 Pro", ignoreCase = true) ||
                    device.productName.contains("ETEK1", ignoreCase = true))
        }
        NativeAudioEngine.setEncoRouteActive(encoConnected)
        PlaybackServiceState.routeLabel = if (encoConnected) {
            "OPPO Enco Buds3 Pro · DSP profile"
        } else {
            "Speaker / wired output · DSP bypassed"
        }
        studioPreferences().edit()
            .putString(KEY_ROUTE_LABEL, PlaybackServiceState.routeLabel)
            .apply()
    }

    private fun publishPlaybackState() {
        if (!::player.isInitialized) return
        PlaybackServiceState.isPlaying = player.isPlaying
        PlaybackServiceState.isPrepared = player.playbackState != Player.STATE_IDLE
        if (player.playbackState == Player.STATE_ENDED) {
            resumeAfterTransientLoss = false
        }
    }

    private fun studioPreferences() =
        getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    companion object {
        const val ACTION_PLAY_URI = "com.mahakal87.encodsp.action.PLAY_URI"
        const val ACTION_PAUSE = "com.mahakal87.encodsp.action.PAUSE"
        const val ACTION_RESUME = "com.mahakal87.encodsp.action.RESUME"
        const val ACTION_STOP = "com.mahakal87.encodsp.action.STOP_PLAYBACK"
        const val ACTION_START_OBOE = "com.mahakal87.encodsp.action.START_OBOE"
        const val ACTION_STOP_OBOE = "com.mahakal87.encodsp.action.STOP_OBOE"
        const val ACTION_SET_DSP = "com.mahakal87.encodsp.action.SET_DSP"
        const val EXTRA_TRACK_NAME = "track_name"
        const val EXTRA_DSP_ENABLED = "dsp_enabled"
        const val PREFERENCES_NAME = "encodsp-studio"
        const val KEY_DSP_ENABLED = "dsp_enabled"
        const val KEY_ACTIVE_PRESET = "active_preset"
        const val KEY_ROUTE_LABEL = "route_label"
        private val TRANSIENT_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(10)
        private const val DUCK_VOLUME = 0.2f
        private const val OBOE_CHANNEL_ID = "encodsp-local-playback"
        private const val OBOE_NOTIFICATION_ID = 1002
    }
}
