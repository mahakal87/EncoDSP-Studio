package com.mahakal87.encodsp

import androidx.media3.common.C
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

internal data class PlaybackMetricsSnapshot(
    val spectrum: FloatArray,
    val phaseCorrelation: Float,
    val shortTermLufs: Float,
    val truePeakDbfs: Float,
)

internal object PlaybackMetrics {
    private const val FFT_SIZE = 1024
    private const val SPECTRUM_BANDS = 64
    private const val MIN_FREQUENCY = 25.0
    private const val MAX_FREQUENCY = 20_000.0

    private val publishedSpectrum = AtomicIntegerArray(SPECTRUM_BANDS)
    private val publishedPhase = AtomicInteger(java.lang.Float.floatToIntBits(0f))
    private val publishedLufs = AtomicInteger(java.lang.Float.floatToIntBits(-70f))
    private val publishedPeak = AtomicInteger(java.lang.Float.floatToIntBits(-70f))
    private val fftReal = DoubleArray(FFT_SIZE)
    private val fftImaginary = DoubleArray(FFT_SIZE)
    private val cosTable = DoubleArray(FFT_SIZE / 2) { cos(2.0 * PI * it / FFT_SIZE) }
    private val sinTable = DoubleArray(FFT_SIZE / 2) { sin(2.0 * PI * it / FFT_SIZE) }
    private var sampleRate = 48_000
    private var windowPosition = 0
    private var meanSquare = 1.0e-7
    private var crossPower = 0.0
    private var leftPower = 1.0e-7
    private var rightPower = 1.0e-7
    private var peak = 0.0

    @Synchronized
    fun configure(rate: Int) {
        sampleRate = rate.coerceAtLeast(8_000)
        windowPosition = 0
        meanSquare = 1.0e-7
        crossPower = 0.0
        leftPower = 1.0e-7
        rightPower = 1.0e-7
        peak = 0.0
    }

    fun reset() {
        configure(48_000)
        for (index in 0 until SPECTRUM_BANDS) {
            publishedSpectrum.set(index, java.lang.Float.floatToIntBits(0f))
        }
        publishedPhase.set(java.lang.Float.floatToIntBits(0f))
        publishedLufs.set(java.lang.Float.floatToIntBits(-70f))
        publishedPeak.set(java.lang.Float.floatToIntBits(-70f))
    }

    fun consume(buffer: ByteBuffer, encoding: Int) {
        val source = buffer.order(ByteOrder.LITTLE_ENDIAN)
        val frameBytes = if (encoding == C.ENCODING_PCM_FLOAT) 8 else 4
        val frames = source.remaining() / frameBytes
        val start = source.position()
        val rate = sampleRate.toDouble()
        val rmsAlpha = 1.0 - kotlin.math.exp(-1.0 / (rate * 3.0))
        val correlationAlpha = 1.0 - kotlin.math.exp(-1.0 / (rate * 0.5))
        var maximumPeak = 0.0

        for (frame in 0 until frames) {
            val byteIndex = start + frame * frameBytes
            val left: Double
            val right: Double
            if (encoding == C.ENCODING_PCM_FLOAT) {
                left = source.getFloat(byteIndex).toDouble()
                right = source.getFloat(byteIndex + 4).toDouble()
            } else {
                left = source.getShort(byteIndex).toDouble() / 32768.0
                right = source.getShort(byteIndex + 2).toDouble() / 32768.0
            }

            val leftSquare = left * left
            val rightSquare = right * right
            val mid = (left + right) * 0.5
            fftReal[windowPosition] = mid * (
                0.5 - 0.5 * cos(2.0 * PI * windowPosition / (FFT_SIZE - 1))
            )
            fftImaginary[windowPosition] = 0.0
            windowPosition++
            meanSquare += ((leftSquare + rightSquare) * 0.5 - meanSquare) * rmsAlpha
            leftPower += (leftSquare - leftPower) * correlationAlpha
            rightPower += (rightSquare - rightPower) * correlationAlpha
            crossPower += (left * right - crossPower) * correlationAlpha
            maximumPeak = max(maximumPeak, max(abs(left), abs(right)))

            if (windowPosition == FFT_SIZE) {
                publishSpectrum()
                windowPosition = 0
            }
        }
        peak = max(maximumPeak, peak * 0.88)
        val correlation = crossPower / sqrt(max(leftPower * rightPower, 1.0e-14))
        val lufs = if (meanSquare > 1.0e-14) {
            (-0.691 + 10.0 * log10(meanSquare)).coerceIn(-70.0, 6.0)
        } else {
            -70.0
        }
        publishedPhase.set(java.lang.Float.floatToIntBits(correlation.toFloat().coerceIn(-1f, 1f)))
        publishedLufs.set(java.lang.Float.floatToIntBits(lufs.toFloat()))
        publishedPeak.set(
            java.lang.Float.floatToIntBits(
                (20.0 * log10(max(peak, 1.0e-7))).coerceIn(-70.0, 6.0).toFloat(),
            ),
        )
    }

    fun snapshot(): PlaybackMetricsSnapshot {
        val spectrum = FloatArray(SPECTRUM_BANDS) { index ->
            Float.fromBits(publishedSpectrum.get(index))
        }
        return PlaybackMetricsSnapshot(
            spectrum,
            Float.fromBits(publishedPhase.get()),
            Float.fromBits(publishedLufs.get()),
            Float.fromBits(publishedPeak.get()),
        )
    }

    private fun publishSpectrum() {
        var reversed = 0
        for (index in 1 until FFT_SIZE) {
            var bit = FFT_SIZE shr 1
            while (reversed and bit != 0) {
                reversed = reversed xor bit
                bit = bit shr 1
            }
            reversed = reversed xor bit
            if (index < reversed) {
                val real = fftReal[index]
                fftReal[index] = fftReal[reversed]
                fftReal[reversed] = real
                val imaginary = fftImaginary[index]
                fftImaginary[index] = fftImaginary[reversed]
                fftImaginary[reversed] = imaginary
            }
        }

        var length = 2
        while (length <= FFT_SIZE) {
            val half = length / 2
            val stride = FFT_SIZE / length
            for (start in 0 until FFT_SIZE step length) {
                for (index in 0 until half) {
                    val twiddle = index * stride
                    val even = start + index
                    val odd = even + half
                    val oddReal = fftReal[odd] * cosTable[twiddle] +
                        fftImaginary[odd] * sinTable[twiddle]
                    val oddImaginary = fftImaginary[odd] * cosTable[twiddle] -
                        fftReal[odd] * sinTable[twiddle]
                    val evenReal = fftReal[even]
                    val evenImaginary = fftImaginary[even]
                    fftReal[even] = evenReal + oddReal
                    fftImaginary[even] = evenImaginary + oddImaginary
                    fftReal[odd] = evenReal - oddReal
                    fftImaginary[odd] = evenImaginary - oddImaginary
                }
            }
            length *= 2
        }

        val nyquist = sampleRate / 2.0
        val maximum = min(MAX_FREQUENCY, nyquist).coerceAtLeast(MIN_FREQUENCY + 1.0)
        for (band in 0 until SPECTRUM_BANDS) {
            val lowHz = MIN_FREQUENCY *
                (maximum / MIN_FREQUENCY).pow(band.toDouble() / SPECTRUM_BANDS)
            val highHz = MIN_FREQUENCY *
                (maximum / MIN_FREQUENCY).pow((band + 1.0) / SPECTRUM_BANDS)
            val lowBin = max(1, (lowHz * FFT_SIZE / sampleRate).toInt())
            val highBin = max(lowBin + 1, ceil(highHz * FFT_SIZE / sampleRate).toInt())
            var magnitude = 0.0
            for (bin in lowBin until min(highBin, FFT_SIZE / 2)) {
                magnitude = max(magnitude, hypot(fftReal[bin], fftImaginary[bin]) / FFT_SIZE)
            }
            val decibels = 20.0 * log10(max(magnitude, 1.0e-6))
            val level = ((decibels + 72.0) / 72.0).coerceIn(0.0, 1.0)
            publishedSpectrum.set(band, java.lang.Float.floatToIntBits(level.toFloat()))
        }
    }
}
