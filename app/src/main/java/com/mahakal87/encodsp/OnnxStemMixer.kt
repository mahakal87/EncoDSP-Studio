package com.mahakal87.encodsp

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.FloatBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.min

internal data class StemRenderResult(
    val modelName: String,
    val sampleRate: Int,
    val stemFiles: List<File>,
    val mixedFile: File,
)

internal class OnnxStemMixer {
    private class LoadedModel(
        val session: OrtSession,
        val inputName: String,
        val inputSamples: Int,
        val name: String,
        val file: File,
        var activeSeparations: Int = 0,
        var retired: Boolean = false,
    )

    private val environment = OrtEnvironment.getEnvironment()
    private val modelLock = Any()
    private var loadedModel: LoadedModel? = null
    @Volatile
    private var closed = false

    suspend fun loadModel(context: Context, modelUri: Uri): String = withContext(Dispatchers.IO) {
        val modelFile = copyUriToCache(context, modelUri)
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        var candidate: OrtSession? = null
        var installed = false
        try {
            val createdSession = environment.createSession(modelFile.absolutePath, options)
            candidate = createdSession
            val input = createdSession.inputInfo.entries.singleOrNull()
                ?: throw IOException("Choose a model with exactly one audio input tensor.")
            val tensorInfo = input.value.info as? TensorInfo
                ?: throw IOException("The selected model input is not a tensor.")
            val shape = tensorInfo.shape
            if (
                tensorInfo.type != OnnxJavaType.FLOAT ||
                shape.size != 3 ||
                shape[0] !in longArrayOf(1L, -1L) ||
                shape[1] !in longArrayOf(2L, -1L)
            ) {
                throw IOException("Expected a float32 Demucs input shaped [1, 2, samples].")
            }
            val requestedSamples = shape[2]
            val windowSamples = if (requestedSamples > 0L) {
                requestedSamples
            } else {
                DEFAULT_WINDOW_SAMPLES.toLong()
            }
            if (windowSamples !in MIN_WINDOW_SAMPLES.toLong()..MAX_WINDOW_SAMPLES.toLong()) {
                throw IOException("The model audio window must be between 1 and 15 seconds at 44.1 kHz.")
            }
            val oldModel = synchronized(modelLock) {
                if (closed) throw IOException("The stem mixer has been closed.")
                val old = loadedModel
                loadedModel = LoadedModel(
                    createdSession,
                    input.key,
                    windowSamples.toInt(),
                    modelFile.name,
                    modelFile,
                )
                old?.retired = true
                old?.takeIf { it.activeSeparations == 0 }
            }
            installed = true
            oldModel?.let(::releaseModelResources)
            "Loaded ${modelFile.name} · ${windowSamples / SAMPLE_RATE} s model window"
        } finally {
            if (!installed) {
                try {
                    candidate?.let(::closeSession)
                } finally {
                    modelFile.delete()
                }
            }
            options.close()
        }
    }

    suspend fun separate(
        context: Context,
        trackUri: Uri,
        stemGains: FloatArray,
        onProgress: (Int) -> Unit,
    ): StemRenderResult = withContext(Dispatchers.IO) {
        require(stemGains.size == STEM_COUNT)
        val activeModel = synchronized(modelLock) {
            if (closed) throw IOException("The stem mixer has been closed.")
            val current = loadedModel
                ?: throw IOException("Load a compatible local ONNX model first.")
            current.activeSeparations++
            current
        }
        try {
            val activeSession = activeModel.session
            val activeInputName = activeModel.inputName
            val decoded = File(context.cacheDir, "stem-decoded-${System.nanoTime()}.wav")
            val stemFiles = List(STEM_COUNT) { index ->
                File(context.cacheDir, "stem-${index}-${System.nanoTime()}.wav")
            }
            val mixed = File(context.cacheDir, "stem-mix-${System.nanoTime()}.wav")
            var completed = false
            try {
                FfmpegMasteringExporter.decodeToFloatWav(context, trackUri, decoded, SAMPLE_RATE)
                FloatWavReader(decoded).use { reader ->
                    val inputShape = longArrayOf(1, 2, activeModel.inputSamples.toLong())
                    val planar = FloatArray(activeModel.inputSamples * 2)
                    val stemWriters = stemFiles.map { FloatWavWriter(it, reader.sampleRate) }
                    val mixedWriter = FloatWavWriter(mixed, reader.sampleRate)
                    try {
                        val totalFrames = reader.frameCount
                        var completedFrames = 0L
                        while (completedFrames < totalFrames) {
                            val frames = min(
                                activeModel.inputSamples.toLong(),
                                totalFrames - completedFrames,
                            ).toInt()
                            val interleaved = reader.readFrames(frames)
                            planar.fill(0f)
                            for (frame in 0 until frames) {
                                planar[frame] = interleaved[frame * 2]
                                planar[activeModel.inputSamples + frame] = interleaved[frame * 2 + 1]
                            }

                            OnnxTensor.createTensor(
                                environment,
                                FloatBuffer.wrap(planar),
                                inputShape,
                            ).use { inputTensor ->
                                activeSession.run(mapOf(activeInputName to inputTensor)).use { result ->
                                    val outputStems = readOutputStems(activeSession, result)
                                    val outputFrames = min(frames, outputStems.first().size / 2)
                                    for (stem in 0 until STEM_COUNT) {
                                        stemWriters[stem].writeInterleaved(
                                            outputStems[stem],
                                            outputFrames,
                                        )
                                    }
                                    val mix = FloatArray(outputFrames * 2)
                                    for (frame in 0 until outputFrames) {
                                        for (stem in 0 until STEM_COUNT) {
                                            val gain = stemGains[stem].coerceIn(0f, 2f)
                                            mix[frame * 2] +=
                                                outputStems[stem][frame * 2] * gain
                                            mix[frame * 2 + 1] +=
                                                outputStems[stem][frame * 2 + 1] * gain
                                        }
                                    }
                                    mixedWriter.writeInterleaved(mix, outputFrames)
                                }
                            }
                            completedFrames += frames
                            onProgress(
                                (completedFrames * 100 / totalFrames.coerceAtLeast(1L)).toInt(),
                            )
                        }
                    } finally {
                        stemWriters.forEach(FloatWavWriter::close)
                        mixedWriter.close()
                    }
                }
                completed = true
                StemRenderResult(activeModel.name, SAMPLE_RATE, stemFiles, mixed)
            } finally {
                decoded.delete()
                if (!completed) {
                    stemFiles.forEach(File::delete)
                    mixed.delete()
                }
            }
        } finally {
            releaseModel(activeModel)
        }
    }

    suspend fun remix(
        source: StemRenderResult,
        stemGains: FloatArray,
    ): File = withContext(Dispatchers.IO) {
        require(stemGains.size == STEM_COUNT)
        val readers = source.stemFiles.map(::FloatWavReader)
        val outputFile = File(source.mixedFile.parentFile, "stem-remix-${System.nanoTime()}.wav")
        val writer = FloatWavWriter(outputFile, source.sampleRate)
        try {
            val framesAvailable = readers.minOf(FloatWavReader::frameCount)
            var completedFrames = 0L
            while (completedFrames < framesAvailable) {
                val frames = min(8192L, framesAvailable - completedFrames)
                    .toInt()
                val stemSamples = readers.map { it.readFrames(frames) }
                val mix = FloatArray(frames * 2)
                for (frame in 0 until frames) {
                    for (stem in 0 until STEM_COUNT) {
                        val gain = stemGains[stem].coerceIn(0f, 2f)
                        mix[frame * 2] += stemSamples[stem][frame * 2] * gain
                        mix[frame * 2 + 1] += stemSamples[stem][frame * 2 + 1] * gain
                    }
                }
                writer.writeInterleaved(mix, frames)
                completedFrames += frames
            }
            outputFile
        } catch (exception: IOException) {
            outputFile.delete()
            throw exception
        } finally {
            readers.forEach(FloatWavReader::close)
            writer.close()
        }
    }

    fun close() {
        val modelToClose = synchronized(modelLock) {
            closed = true
            val current = loadedModel
            loadedModel = null
            current?.retired = true
            current?.takeIf { it.activeSeparations == 0 }
        }
        modelToClose?.let(::releaseModelResources)
    }

    private fun releaseModel(model: LoadedModel) {
        val modelToClose = synchronized(modelLock) {
            model.activeSeparations--
            check(model.activeSeparations >= 0)
            model.takeIf { model.retired && model.activeSeparations == 0 }
        }
        modelToClose?.let(::releaseModelResources)
    }

    private fun releaseModelResources(model: LoadedModel) {
        try {
            closeSession(model.session)
        } finally {
            model.file.delete()
        }
    }

    private fun closeSession(session: OrtSession) {
        try {
            session.close()
        } catch (exception: OrtException) {
            Log.e(TAG, "Could not release the ONNX model session.", exception)
        }
    }

    private fun readOutputStems(
        activeSession: OrtSession,
        result: OrtSession.Result,
    ): List<FloatArray> {
        val outputNames = activeSession.outputNames.toList()
        if (outputNames.size == 1) {
            val output = result.get(outputNames.single()).orElseThrow {
                IOException("The model did not return its four-stem tensor.")
            } as? OnnxTensor ?: throw IOException("The model output is not a float tensor.")
            val info = output.info as? TensorInfo
                ?: throw IOException("The model output tensor has invalid metadata.")
            val dimensions = info.shape
            if (
                info.type != OnnxJavaType.FLOAT ||
                dimensions.size != 4 ||
                dimensions[1] != STEM_COUNT.toLong() ||
                dimensions[2] != 2L
            ) {
                throw IOException("Expected a float32 four-stem output shaped [1, 4, 2, samples].")
            }
            val buffer = output.floatBuffer
                ?: throw IOException("The ONNX output tensor is not float32.")
            val samples = dimensions[3].toInt()
            return List(STEM_COUNT) { stem ->
                FloatArray(samples * 2) { index ->
                    val channel = index % 2
                    val frame = index / 2
                    buffer.get(stem * 2 * samples + channel * samples + frame)
                }
            }
        }

        if (outputNames.size != STEM_COUNT) {
            throw IOException("Expected one four-stem output or four separate stem outputs.")
        }
        val orderedNames = STEM_LABELS.map { label ->
            outputNames.firstOrNull { it.contains(label, ignoreCase = true) }
        }.let { named ->
            if (named.all { it != null }) named.filterNotNull() else outputNames
        }
        return orderedNames.map { name ->
            val output = result.get(name).orElseThrow {
                IOException("The model omitted its '$name' stem output.")
            } as? OnnxTensor ?: throw IOException("Stem output '$name' is not a tensor.")
            val info = output.info as? TensorInfo
                ?: throw IOException("Stem output '$name' has invalid metadata.")
            if (info.type != OnnxJavaType.FLOAT || info.shape.size !in 2..3) {
                throw IOException("Stem output '$name' must be float32 stereo audio.")
            }
            val buffer = output.floatBuffer
                ?: throw IOException("Stem output '$name' is not float32.")
            val samples = info.shape.last().toInt()
            val channels = if (info.shape.size == 3) info.shape[1].toInt() else 1
            if (channels != 2) throw IOException("Stem output '$name' must contain stereo audio.")
            FloatArray(samples * 2) { index ->
                val channel = index % 2
                val frame = index / 2
                buffer.get(channel * samples + frame)
            }
        }
    }

    private fun copyUriToCache(context: Context, uri: Uri): File {
        val model = File(context.cacheDir, "demucs-${System.nanoTime()}.onnx")
        try {
            context.contentResolver.openInputStream(uri)?.use { source ->
                model.outputStream().use { destination -> source.copyTo(destination) }
            } ?: throw IOException("The selected ONNX model could not be opened.")
        } catch (exception: IOException) {
            model.delete()
            throw exception
        } catch (exception: SecurityException) {
            model.delete()
            throw exception
        }
        return model
    }

    private class FloatWavReader(file: File) : AutoCloseable {
        private val input = RandomAccessFile(file, "r")
        val sampleRate: Int
        val frameCount: Long

        init {
            if (readFourCc() != "RIFF") throw IOException("Decoded audio is not a RIFF WAV file.")
            readUInt32()
            if (readFourCc() != "WAVE") throw IOException("Decoded audio is not a WAVE file.")
            var channels = 0
            var bitsPerSample = 0
            var format = 0
            var rate = 0
            var dataBytes = -1L
            while (input.filePointer + 8 <= input.length()) {
                val chunk = readFourCc()
                val size = readUInt32()
                val chunkEnd = input.filePointer + size
                when (chunk) {
                    "fmt " -> {
                        format = readUInt16()
                        channels = readUInt16()
                        rate = readUInt32().toInt()
                        input.seek(input.filePointer + 6)
                        bitsPerSample = readUInt16()
                    }
                    "data" -> {
                        dataBytes = size
                        break
                    }
                }
                input.seek(chunkEnd + (size and 1L))
            }
            if (format != 3 || channels != 2 || bitsPerSample != 32 || rate <= 0 || dataBytes < 0) {
                throw IOException("Decoded audio is not stereo float32 WAV.")
            }
            sampleRate = rate
            frameCount = dataBytes / 8
        }

        fun readFrames(frames: Int): FloatArray {
            val bytes = ByteArray(frames * 8)
            input.readFully(bytes)
            val view = java.nio.ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            return FloatArray(frames * 2) { view.get() }
        }

        private fun readFourCc(): String {
            val bytes = ByteArray(4)
            input.readFully(bytes)
            return String(bytes, Charsets.US_ASCII)
        }

        private fun readUInt16(): Int =
            input.readUnsignedByte() or (input.readUnsignedByte() shl 8)

        private fun readUInt32(): Long =
            input.readUnsignedByte().toLong() or
                (input.readUnsignedByte().toLong() shl 8) or
                (input.readUnsignedByte().toLong() shl 16) or
                (input.readUnsignedByte().toLong() shl 24)

        override fun close() = input.close()
    }

    private class FloatWavWriter(file: File, sampleRate: Int) : AutoCloseable {
        private val output = RandomAccessFile(file, "rw")
        private var framesWritten = 0L

        init {
            output.setLength(0)
            output.writeBytes("RIFF")
            writeUInt32(0)
            output.writeBytes("WAVEfmt ")
            writeUInt32(16)
            writeUInt16(3)
            writeUInt16(2)
            writeUInt32(sampleRate.toLong())
            writeUInt32(sampleRate.toLong() * 8)
            writeUInt16(8)
            writeUInt16(32)
            output.writeBytes("data")
            writeUInt32(0)
        }

        fun writeInterleaved(samples: FloatArray, frames: Int) {
            for (index in 0 until frames * 2) {
                val bits = java.lang.Float.floatToIntBits(samples[index])
                output.write(bits and 0xff)
                output.write((bits ushr 8) and 0xff)
                output.write((bits ushr 16) and 0xff)
                output.write((bits ushr 24) and 0xff)
            }
            framesWritten += frames
        }

        override fun close() {
            val dataBytes = framesWritten * 8
            output.seek(4)
            writeUInt32(dataBytes + 36)
            output.seek(40)
            writeUInt32(dataBytes)
            output.close()
        }

        private fun writeUInt16(value: Int) {
            output.write(value and 0xff)
            output.write((value ushr 8) and 0xff)
        }

        private fun writeUInt32(value: Long) {
            repeat(4) { shift -> output.write(((value ushr (8 * shift)) and 0xff).toInt()) }
        }

    }

    private companion object {
        val STEM_LABELS = listOf("vocals", "drums", "bass", "other")
        const val TAG = "EncoDSP-ONNX"
        const val STEM_COUNT = 4
        const val SAMPLE_RATE = 44_100
        const val DEFAULT_WINDOW_SAMPLES = SAMPLE_RATE * 6
        const val MIN_WINDOW_SAMPLES = SAMPLE_RATE
        const val MAX_WINDOW_SAMPLES = SAMPLE_RATE * 15
    }
}
