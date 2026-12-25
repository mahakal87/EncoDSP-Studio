package com.mahakal87.encodsp

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class PlaybackAudioProcessor : BaseAudioProcessor() {
    private var inputEncoding = C.ENCODING_INVALID
    private var inputSampleRate = 48_000

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (
            inputAudioFormat.channelCount != 2 ||
            (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
                inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT)
        ) {
            inputEncoding = C.ENCODING_INVALID
            return AudioProcessor.AudioFormat.NOT_SET
        }
        inputEncoding = inputAudioFormat.encoding
        inputSampleRate = inputAudioFormat.sampleRate
        check(NativeAudioEngine.preparePlayback(inputSampleRate)) {
            "Native DSP rejected playback sample rate $inputSampleRate."
        }
        PlaybackMetrics.configure(inputSampleRate)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val byteCount = inputBuffer.remaining()
        if (byteCount == 0) return
        val bytesPerFrame = if (inputEncoding == C.ENCODING_PCM_FLOAT) 8 else 4
        check(byteCount % bytesPerFrame == 0) {
            "Media3 provided a partial stereo PCM frame."
        }

        val outputBuffer = replaceOutputBuffer(byteCount).order(ByteOrder.LITTLE_ENDIAN)
        val source = inputBuffer.slice().order(ByteOrder.LITTLE_ENDIAN)
        val processed = NativeAudioEngine.processPlaybackBuffer(
            source,
            outputBuffer,
            byteCount / bytesPerFrame,
            inputEncoding,
        )
        if (!processed) {
            outputBuffer.put(source)
            android.util.Log.e(TAG, "Native playback DSP rejected a direct PCM buffer.")
        }
        inputBuffer.position(inputBuffer.limit())
        outputBuffer.position(byteCount)
        outputBuffer.flip()
        PlaybackMetrics.consume(outputBuffer, inputEncoding)
    }

    override fun onReset() {
        inputEncoding = C.ENCODING_INVALID
        inputSampleRate = 48_000
        PlaybackMetrics.reset()
    }

    private companion object {
        const val TAG = "EncoDSP-AudioProcessor"
    }
}
