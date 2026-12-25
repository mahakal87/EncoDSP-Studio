package com.mahakal87.encodsp

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max

internal enum class MasteredAudioFormat(val extension: String) {
    FLAC("flac"),
    WAV("wav"),
    M4A("m4a"),
}

internal data class ExportEqBand(
    val frequencyHz: Float,
    val gainDb: Float,
    val q: Float,
)

internal data class MasteringParameters(
    val bands: List<ExportEqBand>,
    val stereoWidth: Float,
    val spatializerEnabled: Boolean,
    val targetLufs: Float = -16f,
)

internal object FfmpegMasteringExporter {
    suspend fun export(
        context: Context,
        inputUri: Uri,
        outputUri: Uri,
        outputFormat: MasteredAudioFormat,
        parameters: MasteringParameters,
    ): String = withContext(Dispatchers.IO) {
        val input = copyUriToCache(context, inputUri, "master-input")
        val output =
            File(context.cacheDir, "master-output-${System.nanoTime()}.${outputFormat.extension}")
        try {
            val prefixFilters = masteringFilters(parameters)
            val analysisFilter = (prefixFilters + "ebur128=peak=true" +
                "loudnorm=I=${format(parameters.targetLufs)}:TP=-1.0:LRA=11:print_format=json")
                .joinToString(",")
            val analysis = run(
                context,
                listOf(
                    "-hide_banner", "-nostdin", "-i", input.absolutePath,
                    "-af", analysisFilter, "-f", "null", "-",
                ),
            )
            val measured = parseLoudnormMeasurement(analysis)
            val normalize = "loudnorm=I=${format(parameters.targetLufs)}:TP=-1.0:LRA=11:" +
                "measured_I=${format(measured.inputI)}:" +
                "measured_TP=${format(measured.inputTruePeak)}:" +
                "measured_LRA=${format(measured.inputLra)}:" +
                "measured_thresh=${format(measured.threshold)}:" +
                "offset=${format(measured.offset)}:linear=true:print_format=summary"
            val filters = (prefixFilters + normalize).joinToString(",")
            val codecArguments = when (outputFormat) {
                MasteredAudioFormat.FLAC -> listOf("-c:a", "flac", "-compression_level", "8")
                MasteredAudioFormat.WAV -> listOf("-c:a", "pcm_s24le")
                MasteredAudioFormat.M4A -> listOf(
                    "-c:a", "aac", "-b:a", "320k", "-movflags", "+faststart",
                )
            }
            run(
                context,
                listOf(
                    "-hide_banner", "-nostdin", "-y", "-i", input.absolutePath,
                    "-vn", "-af", filters,
                ) + codecArguments + listOf(output.absolutePath),
            )
            context.contentResolver.openOutputStream(outputUri, "w")?.use { destination ->
                output.inputStream().use { source -> source.copyTo(destination) }
            } ?: throw IOException("The selected export destination could not be opened.")
            "Exported ${outputFormat.extension.uppercase(Locale.US)} · " +
                "${format(measured.inputI)} LUFS input → ${format(parameters.targetLufs)} LUFS"
        } finally {
            input.delete()
            output.delete()
        }
    }

    suspend fun decodeToFloatWav(
        context: Context,
        inputUri: Uri,
        output: File,
        sampleRate: Int = 44_100,
    ) = withContext(Dispatchers.IO) {
        val input = copyUriToCache(context, inputUri, "stem-input")
        try {
            run(
                context,
                listOf(
                    "-hide_banner", "-nostdin", "-y", "-i", input.absolutePath,
                    "-vn", "-ac", "2", "-ar", sampleRate.toString(),
                    "-c:a", "pcm_f32le", "-f", "wav", output.absolutePath,
                ),
            )
        } finally {
            input.delete()
        }
    }

    internal suspend fun execute(
        context: Context,
        arguments: List<String>,
    ): String = withContext(Dispatchers.IO) { run(context, arguments) }

    private fun masteringFilters(parameters: MasteringParameters): List<String> =
        buildList {
            parameters.bands.forEach { band ->
                if (max(0f, kotlin.math.abs(band.gainDb)) >= 0.05f) {
                    add(
                        "equalizer=f=${format(band.frequencyHz)}:" +
                            "t=q:w=${format(band.q)}:g=${format(band.gainDb)}",
                    )
                }
            }
            if (parameters.spatializerEnabled || parameters.stereoWidth != 1f) {
                add("stereotools=slev=${format(parameters.stereoWidth.coerceIn(0f, 1.8f))}")
            }
            add("alimiter=limit=0.9660509:attack=1:release=70")
        }

    private fun parseLoudnormMeasurement(output: String): LoudnormMeasurement {
        fun value(key: String): Double {
            val match = Regex("\"$key\"\\s*:\\s*\"(-?\\d+(?:\\.\\d+)?)\"")
                .find(output)
                ?: throw IOException("FFmpeg did not report the '$key' loudness measurement.")
            return match.groupValues[1].toDoubleOrNull()
                ?: throw IOException("FFmpeg returned an invalid '$key' loudness measurement.")
        }
        return LoudnormMeasurement(
            inputI = value("input_i"),
            inputTruePeak = value("input_tp"),
            inputLra = value("input_lra"),
            threshold = value("input_thresh"),
            offset = value("target_offset"),
        )
    }

    private fun run(context: Context, arguments: List<String>): String {
        val command = listOf(executable(context).absolutePath) + arguments
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (exception: IOException) {
            throw IOException("Could not launch the bundled FFmpeg 9.1 engine.", exception)
        }
        val tail = ArrayDeque<String>()
        process.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                if (tail.size == MAX_LOG_LINES) tail.removeFirst()
                tail.addLast(line)
            }
        }
        val exitCode = try {
            process.waitFor()
        } catch (exception: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw IOException("FFmpeg processing was interrupted.", exception)
        }
        val output = tail.joinToString("\n")
        if (exitCode != 0) {
            throw IOException("FFmpeg exited with code $exitCode: $output")
        }
        return output
    }

    private fun executable(context: Context): File {
        val binary = File(context.filesDir, "ffmpeg-9.1-arm64")
        if (binary.isFile) {
            if (binary.canExecute() || binary.setExecutable(true, true)) return binary
            throw IOException("The bundled FFmpeg engine is not executable.")
        }
        val temporary = File(context.filesDir, "ffmpeg-9.1-arm64.tmp")
        context.assets.open("ffmpeg").use { source ->
            temporary.outputStream().use { destination -> source.copyTo(destination) }
        }
        if (!temporary.setExecutable(true, true)) {
            temporary.delete()
            throw IOException("Android refused to mark the bundled FFmpeg engine executable.")
        }
        if (!temporary.renameTo(binary)) {
            temporary.delete()
            throw IOException("Could not install the bundled FFmpeg engine.")
        }
        return binary
    }

    private fun copyUriToCache(context: Context, uri: Uri, prefix: String): File {
        val file = File(context.cacheDir, "$prefix-${System.nanoTime()}")
        try {
            context.contentResolver.openInputStream(uri)?.use { source ->
                file.outputStream().use { destination -> source.copyTo(destination) }
            } ?: throw IOException("The selected local audio file could not be opened.")
        } catch (exception: IOException) {
            file.delete()
            throw exception
        } catch (exception: SecurityException) {
            file.delete()
            throw exception
        }
        return file
    }

    private fun format(value: Float): String = String.format(Locale.US, "%.4f", value)
    private fun format(value: Double): String = String.format(Locale.US, "%.4f", value)

    private data class LoudnormMeasurement(
        val inputI: Double,
        val inputTruePeak: Double,
        val inputLra: Double,
        val threshold: Double,
        val offset: Double,
    )

    private const val MAX_LOG_LINES = 200
}
