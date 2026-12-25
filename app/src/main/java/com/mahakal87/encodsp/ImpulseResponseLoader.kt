package com.mahakal87.encodsp

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.floor
import kotlin.math.min

internal data class ImpulseResponse(
    val left: FloatArray,
    val right: FloatArray,
    val sampleRate: Int,
)

internal object ImpulseResponseLoader {
    suspend fun load(context: Context, uri: Uri): ImpulseResponse = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("The selected impulse response could not be opened.")
        DataInputStream(BufferedInputStream(input)).use { stream ->
            if (stream.readFourCc() != "RIFF") throw IOException("Impulse response must be a RIFF WAV file.")
            stream.readUInt32()
            if (stream.readFourCc() != "WAVE") throw IOException("Impulse response must be a WAVE file.")

            var format = 0
            var channels = 0
            var sampleRate = 0
            var blockAlign = 0
            var bitsPerSample = 0
            var dataSize = -1L
            var dataOffsetFound = false
            while (!dataOffsetFound) {
                val chunk = stream.readFourCc()
                val chunkSize = stream.readUInt32()
                when (chunk) {
                    "fmt " -> {
                        if (chunkSize < 16L) throw IOException("WAV format chunk is incomplete.")
                        format = stream.readUInt16()
                        channels = stream.readUInt16()
                        sampleRate = stream.readUInt32().toInt()
                        stream.readUInt32()
                        blockAlign = stream.readUInt16()
                        bitsPerSample = stream.readUInt16()
                        stream.skipFully(chunkSize - 16L)
                    }
                    "data" -> {
                        dataSize = chunkSize
                        dataOffsetFound = true
                    }
                    else -> stream.skipFully(chunkSize)
                }
                if (!dataOffsetFound && chunkSize and 1L != 0L) stream.skipFully(1)
            }

            val bytesPerSample = bitsPerSample / 8
            if (
                format !in setOf(1, 3) ||
                channels !in 1..2 ||
                sampleRate !in 8_000..192_000 ||
                bitsPerSample !in setOf(8, 16, 24, 32) ||
                (format == 3 && bitsPerSample != 32) ||
                blockAlign != channels * bytesPerSample ||
                dataSize < blockAlign
            ) {
                throw IOException("Supported IR files are mono/stereo PCM or float32 WAV.")
            }

            val maxInputFrames =
                (MAX_IR_FRAMES.toLong() * sampleRate / TARGET_SAMPLE_RATE + 2).coerceAtLeast(1)
            val frameCount = min(dataSize / blockAlign, maxInputFrames).toInt()
            val sampleCount = frameCount * channels
            val samples = FloatArray(sampleCount)
            repeat(sampleCount) { index ->
                samples[index] = readSample(stream, format, bitsPerSample)
            }
            val outputFrames = min(
                MAX_IR_FRAMES,
                (frameCount.toLong() * TARGET_SAMPLE_RATE / sampleRate).toInt(),
            ).coerceAtLeast(1)
            val left = FloatArray(outputFrames)
            val right = FloatArray(outputFrames)
            for (frame in 0 until outputFrames) {
                val sourcePosition = frame.toDouble() * sampleRate / TARGET_SAMPLE_RATE
                val first = floor(sourcePosition).toInt().coerceAtMost(frameCount - 1)
                val second = (first + 1).coerceAtMost(frameCount - 1)
                val blend = (sourcePosition - first).toFloat()
                left[frame] = interpolate(samples[first * channels], samples[second * channels], blend)
                right[frame] = if (channels == 1) {
                    left[frame]
                } else {
                    interpolate(
                        samples[first * channels + 1],
                        samples[second * channels + 1],
                        blend,
                    )
                }
            }
            ImpulseResponse(left, right, TARGET_SAMPLE_RATE)
        }
    }

    private fun readSample(stream: DataInputStream, format: Int, bits: Int): Float =
        if (format == 3) {
            val sample = Float.fromBits(java.lang.Integer.reverseBytes(stream.readInt()))
            if (sample.isFinite()) sample.coerceIn(-1f, 1f) else 0f
        } else {
            when (bits) {
                8 -> (stream.readUnsignedByte() - 128) / 128f
                16 -> stream.readUInt16().toShort() / 32768f
                24 -> {
                    val value = stream.readUnsignedByte() or
                        (stream.readUnsignedByte() shl 8) or
                        (stream.readUnsignedByte() shl 16)
                    val signed = if ((value and 0x800000) != 0) value or -0x1000000 else value
                    signed / 8_388_608f
                }
                32 -> java.lang.Integer.reverseBytes(stream.readInt()).toFloat() / 2_147_483_648f
                else -> throw IOException("Unsupported WAV sample depth.")
            }.coerceIn(-1f, 1f)
        }

    private fun interpolate(first: Float, second: Float, fraction: Float): Float =
        first + (second - first) * fraction

    private fun DataInputStream.readFourCc(): String {
        val bytes = ByteArray(4)
        readFully(bytes)
        return String(bytes, Charsets.US_ASCII)
    }

    private fun DataInputStream.readUInt16(): Int =
        readUnsignedByte() or (readUnsignedByte() shl 8)

    private fun DataInputStream.readUInt32(): Long =
        readUnsignedByte().toLong() or
            (readUnsignedByte().toLong() shl 8) or
            (readUnsignedByte().toLong() shl 16) or
            (readUnsignedByte().toLong() shl 24)

    private fun DataInputStream.skipFully(count: Long) {
        var remaining = count
        while (remaining > 0) {
            val skipped = skip(remaining)
            if (skipped == 0L) {
                if (read() == -1) throw IOException("Unexpected end of WAV file.")
                remaining--
            } else {
                remaining -= skipped
            }
        }
    }

    private const val TARGET_SAMPLE_RATE = 48_000
    private const val MAX_IR_FRAMES = 8192
}
