package com.mahakal87.encodsp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

class SystemAudioService : Service() {
    private lateinit var audioManager: AudioManager
    private lateinit var preferences: SharedPreferences
    private var globalEffect: DynamicsProcessing? = null
    private val sessionEffects = mutableMapOf<Int, DynamicsProcessing>()
    private var globalEffectAvailable = false
    private var localSessionId = 0
    private var encoConnected = false
    private var routeLabel = "Audio route monitor active"

    private val preferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { sharedPreferences, key ->
            if (key == LocalPlaybackService.KEY_DSP_ENABLED) {
                applyDspEnabled(sharedPreferences.getBoolean(key, true))
                updateNotification()
            }
        }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            handleAudioDevicesChanged()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            handleAudioDevicesChanged()
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeService = this
        audioManager = getSystemService(AudioManager::class.java)
        preferences = getSharedPreferences(LocalPlaybackService.PREFERENCES_NAME, MODE_PRIVATE)
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
        createNotificationChannel()
        startForeground(
            NOTIFICATION_ID,
            notification("Starting audio processing"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        audioManager.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
        updateRouteLabel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REGISTER_SESSION -> {
                val sessionId = intent.getIntExtra(EXTRA_SESSION_ID, 0)
                localSessionId = sessionId
                if (!globalEffectAvailable) attachSessionEffect(sessionId)
                updateNotification()
            }
            ACTION_UNREGISTER_SESSION -> {
                val sessionId = intent.getIntExtra(EXTRA_SESSION_ID, 0)
                sessionEffects.remove(sessionId)?.release()
                if (localSessionId == sessionId) localSessionId = 0
                updateNotification()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (activeService === this) activeService = null
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        globalEffect?.release()
        globalEffect = null
        sessionEffects.values.forEach(DynamicsProcessing::release)
        sessionEffects.clear()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun tryCreateGlobalEffect() {
        try {
            globalEffect = createDynamicsProcessing(0)
            globalEffectAvailable = true
            sessionEffects.remove(localSessionId)?.release()
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "Global mix effect is unavailable; app sessions are the fallback", exception)
        } catch (exception: UnsupportedOperationException) {
            Log.w(TAG, "Global mix effects are unsupported; app sessions are the fallback", exception)
        } catch (exception: SecurityException) {
            Log.w(TAG, "Global mix effects are restricted; app sessions are the fallback", exception)
        } catch (exception: IllegalStateException) {
            Log.w(TAG, "Global mix effect could not be initialized; app sessions are the fallback", exception)
        }
    }

    private fun attachSessionEffect(sessionId: Int) {
        if (sessionId <= 0 || sessionEffects.containsKey(sessionId)) return
        try {
            sessionEffects[sessionId] = createDynamicsProcessing(sessionId)
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "Could not attach to app playback session $sessionId", exception)
        } catch (exception: UnsupportedOperationException) {
            Log.w(TAG, "DynamicsProcessing is unsupported for session $sessionId", exception)
        } catch (exception: SecurityException) {
            Log.w(TAG, "Access to playback session $sessionId was denied", exception)
        } catch (exception: IllegalStateException) {
            Log.w(TAG, "Playback session $sessionId is no longer available", exception)
        }
    }

    private fun createDynamicsProcessing(sessionId: Int): DynamicsProcessing {
        val effect = DynamicsProcessing(
            0,
            sessionId,
            DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                true,
                PEQ_BAND_COUNT,
                true,
                4,
                true,
                3,
                true,
            ).build(),
        )
        return try {
            configurePeq(effect, cachedPeqBands)
            effect.enabled = dspEnabled()
            effect
        } catch (exception: RuntimeException) {
            effect.release()
            throw exception
        }
    }

    private fun applyDspEnabled(enabled: Boolean) {
        val currentGlobalEffect = globalEffect
        if (currentGlobalEffect != null && !setEffectEnabled(currentGlobalEffect, enabled)) {
            currentGlobalEffect.release()
            globalEffect = null
            globalEffectAvailable = false
        }
        val failedSessions = mutableListOf<Int>()
        sessionEffects.forEach { (sessionId, effect) ->
            if (!setEffectEnabled(effect, enabled)) {
                effect.release()
                failedSessions += sessionId
            }
        }
        failedSessions.forEach(sessionEffects::remove)
    }

    private fun applyPeqToActiveEffects(bands: List<PeqBandValue>) {
        val currentGlobalEffect = globalEffect
        var globalFailed = false
        if (currentGlobalEffect != null && !setEffectPeq(currentGlobalEffect, bands)) {
            currentGlobalEffect.release()
            globalEffect = null
            globalEffectAvailable = false
            globalFailed = true
        }
        val failedSessions = mutableListOf<Int>()
        sessionEffects.forEach { (sessionId, effect) ->
            if (!setEffectPeq(effect, bands)) {
                effect.release()
                failedSessions += sessionId
            }
        }
        failedSessions.forEach(sessionEffects::remove)
        if (globalFailed && localSessionId > 0) attachSessionEffect(localSessionId)
        if (globalFailed || failedSessions.isNotEmpty()) updateNotification()
    }

    private fun configurePeq(effect: DynamicsProcessing, bands: List<PeqBandValue>) {
        val preEq = DynamicsProcessing.Eq(true, true, PEQ_BAND_COUNT)
        bands.forEachIndexed { index, band ->
            preEq.setBand(
                index,
                DynamicsProcessing.EqBand(true, band.frequencyHz, band.gainDb),
            )
        }
        effect.setPreEqAllChannelsTo(preEq)
    }

    private fun setEffectPeq(
        effect: DynamicsProcessing,
        bands: List<PeqBandValue>,
    ): Boolean = try {
        configurePeq(effect, bands)
        true
    } catch (exception: IllegalArgumentException) {
        Log.w(TAG, "Could not update system PEQ bands", exception)
        false
    } catch (exception: UnsupportedOperationException) {
        Log.w(TAG, "System PEQ updates are unsupported", exception)
        false
    } catch (exception: SecurityException) {
        Log.w(TAG, "Access to system PEQ bands was denied", exception)
        false
    } catch (exception: IllegalStateException) {
        Log.w(TAG, "DynamicsProcessing is no longer available for PEQ updates", exception)
        false
    }

    private fun setEffectEnabled(effect: DynamicsProcessing, enabled: Boolean): Boolean =
        try {
            effect.enabled = enabled
            true
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "Could not update a DynamicsProcessing effect", exception)
            false
        } catch (exception: UnsupportedOperationException) {
            Log.w(TAG, "DynamicsProcessing enable state is unsupported", exception)
            false
        } catch (exception: SecurityException) {
            Log.w(TAG, "Access to a DynamicsProcessing effect was denied", exception)
            false
        } catch (exception: IllegalStateException) {
            Log.w(TAG, "DynamicsProcessing is no longer available", exception)
            false
        }

    private fun dspEnabled(): Boolean =
        preferences.getBoolean(LocalPlaybackService.KEY_DSP_ENABLED, true)

    private fun updateRouteLabel() {
        val hasBluetoothPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED

        val connected = hasBluetoothPermission && findEncoOutput() != null
        NativeAudioEngine.setEncoRouteActive(connected)
        if (connected != encoConnected) {
            encoConnected = connected
            if (connected) {
                tryCreateGlobalEffect()
            } else {
                globalEffect?.release()
                globalEffect = null
                globalEffectAvailable = false
                if (localSessionId > 0) attachSessionEffect(localSessionId)
            }
        }
        routeLabel = if (encoConnected) {
            "OPPO Enco Buds3 Pro connected"
        } else {
            "Audio route monitor active"
        }
        updateNotification()
    }

    private fun handleAudioDevicesChanged() {
        val targetDeviceId = findEncoOutput()?.id ?: 0
        val routedSessionId = NativeAudioEngine.setOutputDevice(targetDeviceId)
        if (routedSessionId > 0 && localSessionId > 0 && routedSessionId != localSessionId) {
            sessionEffects.remove(localSessionId)?.release()
            localSessionId = routedSessionId
            if (!globalEffectAvailable) attachSessionEffect(localSessionId)
        }
        updateRouteLabel()
    }

    private fun findEncoOutput(): AudioDeviceInfo? {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.BLUETOOTH_CONNECT,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { device ->
            val productName = device.productName.toString()
            device.isBluetoothOutput() &&
                (productName.contains("Enco Buds3 Pro", ignoreCase = true) ||
                    productName.contains("ETEK1", ignoreCase = true))
        }
    }

    private fun AudioDeviceInfo.isBluetoothOutput(): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLE_SPEAKER

    private fun updateNotification() {
        val effectStatus = if (!encoConnected) {
            "Waiting for OPPO Enco Buds3 Pro"
        } else if (!dspEnabled()) {
            "DSP disabled"
        } else if (globalEffectAvailable) {
            "System mix effect active"
        } else if (sessionEffects.isNotEmpty()) {
            "Local playback session effect active"
        } else {
            "Global mix unavailable; waiting for local session"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, notification("$routeLabel · $effectStatus"))
    }

    private fun notification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Audio processing", NotificationManager.IMPORTANCE_LOW),
        )
    }

    companion object {
        const val ACTION_STOP = "com.mahakal87.encodsp.action.STOP_SYSTEM_AUDIO"
        const val ACTION_REGISTER_SESSION = "com.mahakal87.encodsp.action.REGISTER_SESSION"
        const val ACTION_UNREGISTER_SESSION = "com.mahakal87.encodsp.action.UNREGISTER_SESSION"
        const val EXTRA_SESSION_ID = "session_id"
        private const val TAG = "EncoDSP-SystemAudio"
        private const val CHANNEL_ID = "encodsp-audio"
        private const val NOTIFICATION_ID = 1001
        private const val PEQ_BAND_COUNT = 16
        private val DEFAULT_PEQ_FREQUENCIES = listOf(
            31.5f, 63f, 125f, 250f, 500f, 1000f, 1600f, 2500f,
            4000f, 6000f, 7500f, 9000f, 11000f, 13000f, 16000f, 20000f,
        )
        @Volatile
        private var activeService: SystemAudioService? = null
        @Volatile
        private var cachedPeqBands: List<PeqBandValue> =
            DEFAULT_PEQ_FREQUENCIES.map { PeqBandValue(it, 0f, 0.707f) }

        internal fun updatePeqBands(bands: List<PeqBandValue>) {
            require(bands.size == PEQ_BAND_COUNT) {
                "System PEQ requires exactly $PEQ_BAND_COUNT bands."
            }
            val immutableBands = bands.toList()
            cachedPeqBands = immutableBands
            activeService?.applyPeqToActiveEffects(immutableBands)
        }
    }
}
