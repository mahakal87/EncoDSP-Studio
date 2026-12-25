package com.mahakal87.encodsp

import java.nio.ByteBuffer

internal object NativeAudioEngine {
    init {
        System.loadLibrary("enco_dsp")
    }

    external fun start(): Boolean
    external fun stop()
    external fun sessionId(): Int
    external fun setOutputDevice(deviceId: Int): Int
    external fun setPcmInputSampleRate(sampleRate: Int)
    external fun enqueuePcm(buffer: ByteBuffer, frameCount: Int): Int
    external fun setPcmPlaybackEnabled(enabled: Boolean)
    external fun setPcmEndOfStream()
    external fun pcmFramesConsumed(): Long
    external fun isPcmDrained(): Boolean
    external fun stopPcmPlayback(): Long
    external fun setParameters(
        outputGainDb: Float,
        stereoWidth: Float,
        bypass: Boolean,
    )
    external fun setFeatureFlags(flags: Int)
    external fun setModuleLevels(
        subBass: Float,
        deMud: Float,
        air: Float,
        deEsser: Float,
        resonance: Float,
        transient: Float,
        upward: Float,
        warmth: Float,
    )
    external fun setSpatialDepth(depth: Float)
    external fun setDspEnabled(enabled: Boolean)
    external fun setEncoRouteActive(active: Boolean)
    external fun preparePlayback(sampleRate: Int): Boolean
    external fun processPlaybackBuffer(
        input: ByteBuffer,
        output: ByteBuffer,
        frameCount: Int,
        encoding: Int,
    ): Boolean
    external fun loadImpulseResponse(left: FloatArray, right: FloatArray): Boolean
    external fun clearImpulseResponse()
    external fun setImpulseWet(wet: Float)
    external fun setBand(index: Int, frequency: Float, gainDb: Float, q: Float): Boolean
    external fun setBands(
        frequencies: FloatArray,
        gains: FloatArray,
        qValues: FloatArray,
    ): Boolean
}
