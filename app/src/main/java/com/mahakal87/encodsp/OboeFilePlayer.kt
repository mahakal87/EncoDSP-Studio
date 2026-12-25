package com.mahakal87.encodsp

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.ceil

internal class OboeFilePlayer {
    @Volatile
    var isPlaying = false
        private set

    @Volatile
    var isPrepared = false
        private set

    @Volatile
    private var storedPositionMs = 0L

    val positionMs: Long
        get() = if (isPlaying) {
            positionFor(NativeAudioEngine.pcmFramesConsumed())
        } else {
            storedPositionMs
        }

    @Volatile
    var durationMs = 0L
        private set

    @Volatile
    var error: String? = null
        private set

    private val operationMutex = Mutex()
    private val playbackScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var appContext: Context? = null
    private var trackUri: Uri? = null
    private var trackName = "Local audio"
    private var audioManager: AudioManager? = null
    @Volatile
    private var sampleRate = 48_000
    private var startPositionMs = 0L
    private var startConsumedFrames = 0L
    @Volatile
    private var decodeGeneration = 0L
    private var decodeJob: Job? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            updateOutputRoute()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            updateOutputRoute()
        }
    }

    suspend fun open(
        context: Context,
        uri: Uri,
        displayName: String,
    ) = operationMutex.withLock {
        appContext?.let { OboePlaybackServiceBridge.stop(it, this) }
        NativeAudioEngine.setPcmPlaybackEnabled(false)
        stopDecoder()
        NativeAudioEngine.stopPcmPlayback()
        isPlaying = false
        isPrepared = false
        trackUri = null
        storedPositionMs = 0L
        durationMs = 0L
        error = null
        val requestGeneration = decodeGeneration
        val info = withContext(Dispatchers.IO) { readTrackInfo(context.applicationContext, uri) }
        if (requestGeneration != decodeGeneration) return@withLock
        appContext = context.applicationContext
        trackName = displayName
        trackUri = uri
        registerRouteCallback(context.applicationContext)
        sampleRate = info.sampleRate
        PlaybackMetrics.configure(info.sampleRate)
        durationMs = info.durationMs
        storedPositionMs = 0L
        startPositionMs = 0L
        error = null
        isPrepared = true
        startPlaybackLocked()
    }

    suspend fun play() = operationMutex.withLock {
        if (!isPrepared || isPlaying) return@withLock
        if (durationMs > 0 && positionMs >= durationMs) storedPositionMs = 0L
        startPositionMs = positionMs
        error = null
        startPlaybackLocked()
    }

    suspend fun pause() = operationMutex.withLock {
        if (!isPlaying) return@withLock
        isPlaying = false
        NativeAudioEngine.setPcmPlaybackEnabled(false)
        stopDecoder()
        val consumedFrames = NativeAudioEngine.stopPcmPlayback()
        storedPositionMs = positionFor(consumedFrames)
        appContext?.let { OboePlaybackServiceBridge.stop(it, this) }
    }

    suspend fun seekTo(position: Long) = operationMutex.withLock {
        if (!isPrepared) return@withLock
        val resumePlayback = isPlaying
        isPlaying = false
        NativeAudioEngine.setPcmPlaybackEnabled(false)
        stopDecoder()
        NativeAudioEngine.stopPcmPlayback()
        storedPositionMs =
            position.coerceIn(0L, durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
        startPositionMs = storedPositionMs
        if (resumePlayback) startPlaybackLocked(requestFocus = false)
    }

    fun close() {
        isPlaying = false
        isPrepared = false
        decodeGeneration++
        decodeJob?.cancel()
        decodeJob = null
        NativeAudioEngine.stopPcmPlayback()
        appContext?.let { OboePlaybackServiceBridge.stop(it, this) }
        audioManager?.unregisterAudioDeviceCallback(deviceCallback)
        audioManager = null
        playbackScope.cancel()
    }

    internal fun handleAudioFocusLoss() {
        playbackScope.launch {
            operationMutex.withLock {
                if (!isPlaying) return@withLock
                isPlaying = false
                NativeAudioEngine.setPcmPlaybackEnabled(false)
                stopDecoder()
                val consumedFrames = NativeAudioEngine.stopPcmPlayback()
                storedPositionMs = positionFor(consumedFrames)
            }
        }
    }

    internal fun handleAudioFocusGain() {
        playbackScope.launch {
            operationMutex.withLock {
                if (isPrepared && !isPlaying) {
                    startPositionMs = storedPositionMs
                    try {
                        startPlaybackLocked(requestFocus = false)
                    } catch (exception: RuntimeException) {
                        error = "Playback failed: ${exception.message ?: "Oboe output unavailable"}"
                        appContext?.let { OboePlaybackServiceBridge.stop(it, this@OboeFilePlayer) }
                    }
                }
            }
        }
    }

    private suspend fun startPlaybackLocked(requestFocus: Boolean = true) {
        val context = appContext ?: throw IllegalStateException("No local audio file is selected.")
        val uri = trackUri ?: throw IllegalStateException("No local audio file is selected.")
        if (
            requestFocus &&
            !OboePlaybackServiceBridge.start(context, this, trackName)
        ) {
            throw IllegalStateException("Audio focus is unavailable.")
        }
        try {
            check(NativeAudioEngine.start()) { "Could not open the low-latency Oboe output stream." }
        } catch (exception: RuntimeException) {
            OboePlaybackServiceBridge.stop(context, this)
            throw exception
        }
        NativeAudioEngine.setPcmInputSampleRate(sampleRate)
        NativeAudioEngine.setPcmPlaybackEnabled(true)
        startConsumedFrames = NativeAudioEngine.pcmFramesConsumed()
        isPlaying = true
        val generation = ++decodeGeneration
        val targetPositionMs = startPositionMs
        decodeJob = playbackScope.launch {
            try {
                decodeTrack(context, uri, targetPositionMs, generation)
                if (generation == decodeGeneration) {
                    storedPositionMs = durationMs.takeIf { it > 0 } ?: positionFor(
                        NativeAudioEngine.pcmFramesConsumed(),
                    )
                    isPlaying = false
                    NativeAudioEngine.stopPcmPlayback()
                    OboePlaybackServiceBridge.stop(context, this@OboeFilePlayer)
                    decodeJob = null
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: IOException) {
                failPlayback(generation, exception.message ?: "Could not decode this audio file.")
            } catch (exception: SecurityException) {
                failPlayback(generation, "Access to the selected audio file was denied.")
            } catch (exception: IllegalArgumentException) {
                failPlayback(generation, exception.message ?: "This audio format is unsupported.")
            } catch (exception: IllegalStateException) {
                failPlayback(generation, exception.message ?: "The audio decoder or Oboe stream failed.")
            }
        }
    }

    private suspend fun failPlayback(generation: Long, message: String) {
        if (generation != decodeGeneration) return
        withContext(Dispatchers.Main.immediate) {
            if (generation == decodeGeneration) {
                isPlaying = false
                error = "Playback failed: $message"
                NativeAudioEngine.stopPcmPlayback()
                appContext?.let { OboePlaybackServiceBridge.stop(it, this@OboeFilePlayer) }
                decodeJob = null
            }
        }
    }

    private fun registerRouteCallback(context: Context) {
        if (audioManager == null) {
            audioManager = context.getSystemService(AudioManager::class.java).also { manager ->
                manager.registerAudioDeviceCallback(
                    deviceCallback,
                    Handler(Looper.getMainLooper()),
                )
            }
        }
        updateOutputRoute()
    }

    private fun updateOutputRoute() {
        val manager = audioManager ?: return
        val hasBluetoothPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                appContext ?: return,
                android.Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED
        val enco = if (hasBluetoothPermission) {
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { device ->
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
                    (device.productName.contains("Enco Buds3 Pro", ignoreCase = true) ||
                        device.productName.contains("ETEK1", ignoreCase = true))
            }
        } else {
            null
        }
        NativeAudioEngine.setEncoRouteActive(enco != null)
        NativeAudioEngine.setOutputDevice(enco?.id ?: 0)
    }

    private suspend fun stopDecoder() {
        decodeGeneration++
        decodeJob?.cancelAndJoin()
        decodeJob = null
    }

    private fun positionFor(consumedFrames: Long): Long {
        val playedFrames = (consumedFrames - startConsumedFrames).coerceAtLeast(0L)
        return startPositionMs + playedFrames * 1000L / sampleRate
    }

    private suspend fun decodeTrack(
        context: Context,
        uri: Uri,
        targetPositionMs: Long,
        generation: Long,
    ) = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("audio/") == true
            } ?: throw IOException("No decodable audio track was found.")
            extractor.selectTrack(trackIndex)
            val inputFormat = extractor.getTrackFormat(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IOException("The audio track has no decoder MIME type.")
            if (targetPositionMs > 0) {
                extractor.seekTo(targetPositionMs * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                decodeRawTrack(extractor, inputFormat, targetPositionMs * 1000L, generation)
                return@withContext
            }
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()

            var outputSampleRate = inputFormat.integerOr(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
            var outputChannels = inputFormat.integerOr(MediaFormat.KEY_CHANNEL_COUNT, 2)
            var outputEncoding = AudioFormat.ENCODING_PCM_16BIT
            var inputEnded = false
            var outputEnded = false
            val bufferInfo = MediaCodec.BufferInfo()
            val targetPositionUs = targetPositionMs * 1000L

            while (!outputEnded) {
                currentCoroutineContext().ensureActive()
                if (generation != decodeGeneration) throw CancellationException()

                if (!inputEnded) {
                    val inputIndex = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = decoder.getInputBuffer(inputIndex)
                            ?: throw IOException("The decoder did not provide an input buffer.")
                        inputBuffer.clear()
                        val size = extractor.readSampleData(inputBuffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(
                                inputIndex,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputEnded = true
                        } else {
                            decoder.queueInputBuffer(
                                inputIndex,
                                0,
                                size,
                                extractor.sampleTime.coerceAtLeast(0L),
                                0,
                            )
                            extractor.advance()
                        }
                    }
                }

                when (val outputIndex = decoder.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val format = decoder.outputFormat
                        outputSampleRate = format.integerOr(
                            MediaFormat.KEY_SAMPLE_RATE,
                            outputSampleRate,
                        )
                        outputChannels = format.integerOr(
                            MediaFormat.KEY_CHANNEL_COUNT,
                            outputChannels,
                        )
                        outputEncoding = format.integerOr(
                            MediaFormat.KEY_PCM_ENCODING,
                            AudioFormat.ENCODING_PCM_16BIT,
                        )
                        requireSupportedPcm(outputSampleRate, outputChannels, outputEncoding)
                        sampleRate = outputSampleRate
                        PlaybackMetrics.configure(outputSampleRate)
                        NativeAudioEngine.setPcmInputSampleRate(outputSampleRate)
                    }
                    else -> if (outputIndex >= 0) {
                        val outputBuffer = decoder.getOutputBuffer(outputIndex)
                        if (bufferInfo.size > 0 && outputBuffer != null) {
                            outputSampleRate = decoder.outputFormat.integerOr(
                                MediaFormat.KEY_SAMPLE_RATE,
                                outputSampleRate,
                            )
                            outputChannels = decoder.outputFormat.integerOr(
                                MediaFormat.KEY_CHANNEL_COUNT,
                                outputChannels,
                            )
                            outputEncoding = decoder.outputFormat.integerOr(
                                MediaFormat.KEY_PCM_ENCODING,
                                outputEncoding,
                            )
                            requireSupportedPcm(outputSampleRate, outputChannels, outputEncoding)
                            sampleRate = outputSampleRate
                            NativeAudioEngine.setPcmInputSampleRate(outputSampleRate)
                            enqueueDecodedPcm(
                                outputBuffer,
                                bufferInfo,
                                targetPositionUs,
                                outputSampleRate,
                                outputChannels,
                                outputEncoding,
                                generation,
                            )
                        }
                        outputEnded =
                            bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        decoder.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }

            NativeAudioEngine.setPcmEndOfStream()
            while (generation == decodeGeneration && !NativeAudioEngine.isPcmDrained()) {
                currentCoroutineContext().ensureActive()
                delay(DRAIN_POLL_MS)
            }
        } finally {
            decoder?.release()
            extractor.release()
        }
    }

    private suspend fun decodeRawTrack(
        extractor: MediaExtractor,
        format: MediaFormat,
        targetPositionUs: Long,
        generation: Long,
    ) {
        val rate = format.integerOr(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
        val channels = format.integerOr(MediaFormat.KEY_CHANNEL_COUNT, 2)
        val encoding = format.integerOr(
            MediaFormat.KEY_PCM_ENCODING,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        requireSupportedPcm(rate, channels, encoding)
        sampleRate = rate
        PlaybackMetrics.configure(rate)
        NativeAudioEngine.setPcmInputSampleRate(rate)

        val rawBuffer = ByteBuffer.allocateDirect(RAW_PCM_BUFFER_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
        val bufferInfo = MediaCodec.BufferInfo()
        while (generation == decodeGeneration) {
            currentCoroutineContext().ensureActive()
            rawBuffer.clear()
            val size = extractor.readSampleData(rawBuffer, 0)
            if (size < 0) break
            bufferInfo.set(0, size, extractor.sampleTime.coerceAtLeast(0L), 0)
            enqueueDecodedPcm(
                rawBuffer,
                bufferInfo,
                targetPositionUs,
                rate,
                channels,
                encoding,
                generation,
            )
            extractor.advance()
        }
        if (generation != decodeGeneration) throw CancellationException()
        NativeAudioEngine.setPcmEndOfStream()
        while (generation == decodeGeneration && !NativeAudioEngine.isPcmDrained()) {
            currentCoroutineContext().ensureActive()
            delay(DRAIN_POLL_MS)
        }
    }

    private suspend fun enqueueDecodedPcm(
        outputBuffer: ByteBuffer,
        bufferInfo: MediaCodec.BufferInfo,
        targetPositionUs: Long,
        rate: Int,
        channels: Int,
        encoding: Int,
        generation: Long,
    ) {
        val bytesPerSample = when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            AudioFormat.ENCODING_PCM_32BIT -> 4
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> throw IOException("The decoded PCM sample format is unsupported.")
        }
        val bytesPerFrame = channels * bytesPerSample
        if (bufferInfo.size % bytesPerFrame != 0) {
            throw IOException("The decoder returned a partial PCM frame.")
        }
        val source = outputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        source.position(bufferInfo.offset)
        source.limit(bufferInfo.offset + bufferInfo.size)
        val pcm = source.slice().order(ByteOrder.LITTLE_ENDIAN)
        val totalFrames = bufferInfo.size / bytesPerFrame
        val framesToSkip = if (bufferInfo.presentationTimeUs < targetPositionUs) {
            ceil(
                (targetPositionUs - bufferInfo.presentationTimeUs).toDouble() *
                    rate / 1_000_000.0,
            ).toInt().coerceIn(0, totalFrames)
        } else {
            0
        }
        val remainingFrames = totalFrames - framesToSkip
        if (remainingFrames <= 0) return

        val samples = FloatArray(remainingFrames * 2)
        for (frame in 0 until remainingFrames) {
            val sourceFrame = frame + framesToSkip
            val sourceOffset = sourceFrame * bytesPerFrame
            val left = pcmSample(pcm, sourceOffset, encoding)
            val right = if (channels == 1) {
                left
            } else {
                pcmSample(pcm, sourceOffset + bytesPerSample, encoding)
            }
            samples[frame * 2] = left
            samples[frame * 2 + 1] = right
        }

        val buffer = ByteBuffer.allocateDirect(remainingFrames * 2 * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
        buffer.asFloatBuffer().put(samples)
        buffer.position(0)
        buffer.limit(remainingFrames * 2 * Float.SIZE_BYTES)
        PlaybackMetrics.consume(
            buffer.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN),
            C.ENCODING_PCM_FLOAT,
        )
        while (generation == decodeGeneration) {
            currentCoroutineContext().ensureActive()
            if (NativeAudioEngine.enqueuePcm(buffer, remainingFrames) == remainingFrames) return
            delay(ENQUEUE_RETRY_MS)
        }
        throw CancellationException()
    }

    private fun pcmSample(buffer: ByteBuffer, offset: Int, encoding: Int): Float {
        val value = when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> buffer.getFloat(offset)
            AudioFormat.ENCODING_PCM_8BIT -> ((buffer.get(offset).toInt() and 0xff) - 128) / 128f
            AudioFormat.ENCODING_PCM_16BIT -> buffer.getShort(offset) / 32768f
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                val packed = (buffer.get(offset).toInt() and 0xff) or
                    ((buffer.get(offset + 1).toInt() and 0xff) shl 8) or
                    ((buffer.get(offset + 2).toInt() and 0xff) shl 16)
                val signed = (packed shl 8) shr 8
                signed / 8_388_608f
            }
            AudioFormat.ENCODING_PCM_32BIT -> buffer.getInt(offset) / 2_147_483_648f
            else -> throw IOException("The decoded PCM sample format is unsupported.")
        }
        return value.takeIf(Float::isFinite)?.coerceIn(-1f, 1f) ?: 0f
    }

    private fun requireSupportedPcm(rate: Int, channels: Int, encoding: Int) {
        if (rate !in 8000..192000) throw IOException("Unsupported decoded sample rate: $rate Hz.")
        if (channels !in 1..2) throw IOException("Only mono and stereo tracks are supported.")
        if (
            encoding != AudioFormat.ENCODING_PCM_8BIT &&
            encoding != AudioFormat.ENCODING_PCM_16BIT &&
            encoding != AudioFormat.ENCODING_PCM_24BIT_PACKED &&
            encoding != AudioFormat.ENCODING_PCM_32BIT &&
            encoding != AudioFormat.ENCODING_PCM_FLOAT
        ) {
            throw IOException("The decoded PCM sample format is unsupported.")
        }
    }

    private fun readTrackInfo(context: Context, uri: Uri): TrackInfo {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val format = (0 until extractor.trackCount)
                .map(extractor::getTrackFormat)
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: throw IOException("No decodable audio track was found.")
            val rate = format.integerOr(MediaFormat.KEY_SAMPLE_RATE, 48_000)
            if (rate !in 8000..192000) throw IOException("Unsupported audio sample rate: $rate Hz.")
            val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION) / 1000L
            } else {
                0L
            }
            return TrackInfo(rate, duration)
        } finally {
            extractor.release()
        }
    }

    private fun MediaFormat.integerOr(key: String, fallback: Int): Int =
        if (containsKey(key)) getInteger(key) else fallback

    private data class TrackInfo(
        val sampleRate: Int,
        val durationMs: Long,
    )

    private companion object {
        const val CODEC_TIMEOUT_US = 10_000L
        const val DRAIN_POLL_MS = 10L
        const val ENQUEUE_RETRY_MS = 2L
        const val RAW_PCM_BUFFER_BYTES = 512 * 1024
    }
}
