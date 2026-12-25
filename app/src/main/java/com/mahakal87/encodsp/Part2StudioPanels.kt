package com.mahakal87.encodsp

import ai.onnxruntime.OrtException
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.service.quicksettings.TileService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Part2Cyan = Color(0xFF00E5FF)
private val Part2Violet = Color(0xFF7C4DFF)
private val Part2Card = Color(0xFF111114)
private val Part2Border = Color(0xFF222228)
private val StemNames = listOf("Vocals", "Drums", "Bass", "Other")

internal class Part2StudioState {
    val stemMixer = OnnxStemMixer()
    val localPlayer = OboeFilePlayer()
    val stemGains = mutableStateListOf(1f, 1f, 1f, 1f)
    var trackUri by mutableStateOf<Uri?>(null)
    var trackName by mutableStateOf("No local track selected")
    var modelName by mutableStateOf<String?>(null)
    var modelMessage by mutableStateOf<String?>(null)
    var irName by mutableStateOf<String?>(null)
    var irMessage by mutableStateOf<String?>(null)
    var irLoaded by mutableStateOf(false)
    var stemResult by mutableStateOf<StemRenderResult?>(null)
    var mixedStemFile by mutableStateOf<File?>(null)
    var isSeparating by mutableStateOf(false)
    var separationProgress by mutableIntStateOf(0)
    var isExporting by mutableStateOf(false)
    var exportMessage by mutableStateOf<String?>(null)
    var playbackMessage by mutableStateOf<String?>(null)

    fun close() {
        localPlayer.close()
        stemMixer.close()
    }
}

@Composable
internal fun Part2StudioPanels(
    context: Context,
    dsp: DspUiState,
    state: Part2StudioState,
) {
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var playbackIsActive by remember { mutableStateOf(false) }
    var playbackIsPrepared by remember { mutableStateOf(false) }
    var playbackError by remember { mutableStateOf<String?>(null) }
    var playbackPositionMs by remember { mutableIntStateOf(0) }
    var playbackDurationMs by remember { mutableIntStateOf(0) }
    var seekProgress by remember { mutableFloatStateOf(0f) }
    var isSeeking by remember { mutableStateOf(false) }
    val routeLabel = "Android output · Oboe low-latency"
    var dspEnabled by remember {
        mutableStateOf(
            context.getSharedPreferences(
                LocalPlaybackService.PREFERENCES_NAME,
                Context.MODE_PRIVATE,
            ).getBoolean(LocalPlaybackService.KEY_DSP_ENABLED, true),
        )
    }
    var metrics by remember { mutableStateOf(PlaybackMetrics.snapshot()) }
    var batteryMessage by remember { mutableStateOf<String?>(null) }
    val pendingExportFormat = remember { mutableStateOf(MasteredAudioFormat.FLAC) }

    val trackPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = try {
                queryDisplayName(context, uri)
            } catch (exception: SecurityException) {
                state.playbackMessage = "Playback failed: access to the selected file was denied."
                null
            } catch (exception: IllegalArgumentException) {
                state.playbackMessage = "Playback failed: the selected file reference is invalid."
                null
            }
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (_: SecurityException) {
                state.playbackMessage = "The file provider did not allow a persistent read grant."
            } catch (_: IllegalArgumentException) {
                state.playbackMessage = "The file provider returned an invalid persistent grant."
            }
            if (name != null) startLocalPlayback(context, state, uri, name, scope)
        }
    }

    val irPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                state.irMessage = "Loading WAV impulse response…"
                try {
                    val impulse = ImpulseResponseLoader.load(context, uri)
                    val loaded = withContext(Dispatchers.Default) {
                        NativeAudioEngine.loadImpulseResponse(impulse.left, impulse.right)
                    }
                    if (!loaded) throw IOException("The native convolver rejected this WAV.")
                    state.irLoaded = true
                    state.irName = queryDisplayName(context, uri)
                    state.irMessage = "Loaded ${impulse.left.size} frames at ${impulse.sampleRate} Hz."
                } catch (exception: IOException) {
                    state.irMessage = "IR load failed: ${exception.message ?: "invalid WAV"}"
                } catch (exception: SecurityException) {
                    state.irMessage = "IR load failed: local file access was denied."
                } catch (exception: IllegalStateException) {
                    state.irMessage = "IR load failed: ${exception.message ?: "native engine error"}"
                } catch (exception: IllegalArgumentException) {
                    state.irMessage = "IR load failed: the selected file reference is invalid."
                }
            }
        }
    }

    val modelPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                state.modelMessage = "Loading local ONNX model…"
                try {
                    state.modelMessage = state.stemMixer.loadModel(context, uri)
                    state.modelName = queryDisplayName(context, uri)
                    state.stemResult = null
                    state.mixedStemFile = null
                } catch (exception: IOException) {
                    state.modelMessage = "Model load failed: ${exception.message ?: "unsupported model"}"
                } catch (exception: OrtException) {
                    state.modelMessage = "Model load failed: ${exception.message ?: "ONNX Runtime error"}"
                } catch (exception: SecurityException) {
                    state.modelMessage = "Model load failed: local file access was denied."
                } catch (exception: IllegalArgumentException) {
                    state.modelMessage = "Model load failed: the selected file reference is invalid."
                }
            }
        }
    }

    val exportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val outputUri = result.data?.data
        val inputUri = state.trackUri
        if (result.resultCode == Activity.RESULT_OK && outputUri != null && inputUri != null) {
            scope.launch {
                state.isExporting = true
                state.exportMessage = "Analyzing EBU R128 loudness…"
                try {
                    state.exportMessage = FfmpegMasteringExporter.export(
                        context,
                        inputUri,
                        outputUri,
                        pendingExportFormat.value,
                        MasteringParameters(
                            bands = dsp.bands.map {
                                ExportEqBand(it.frequencyHz, it.gainDb, it.q)
                            },
                            stereoWidth = dsp.stereoWidth,
                            spatializerEnabled = dsp.spatializerEnabled,
                        ),
                    )
                } catch (exception: IOException) {
                    state.exportMessage = "Export failed: ${exception.message ?: "FFmpeg error"}"
                } catch (exception: SecurityException) {
                    state.exportMessage = "Export failed: permission to a selected file was denied."
                } finally {
                    state.isExporting = false
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            playbackIsActive = state.localPlayer.isPlaying
            playbackIsPrepared = state.localPlayer.isPrepared
            playbackError = state.localPlayer.error ?: state.playbackMessage
            playbackPositionMs = state.localPlayer.positionMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            playbackDurationMs = state.localPlayer.durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            dspEnabled = context.getSharedPreferences(
                LocalPlaybackService.PREFERENCES_NAME,
                Context.MODE_PRIVATE,
            ).getBoolean(LocalPlaybackService.KEY_DSP_ENABLED, true)
            metrics = PlaybackMetrics.snapshot()
            if (!isSeeking && playbackDurationMs > 0) {
                seekProgress = playbackPositionMs.toFloat() / playbackDurationMs
            }
            withFrameNanos { }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Part2Card {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Part2Heading("LOCAL PLAYBACK & DEVICE ROUTING", Part2Cyan)
                Text(state.trackName, color = Color.White, fontSize = 14.sp)
                Text(routeLabel, color = Color(0xFF92929A), fontSize = 11.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Part2Button("OPEN LOCAL TRACK", Modifier.weight(1f)) {
                        trackPicker.launch(
                            arrayOf(
                                "audio/flac",
                                "audio/x-flac",
                                "audio/wav",
                                "audio/x-wav",
                                "audio/mpeg",
                                "audio/mp4",
                            ),
                        )
                    }
                    Part2Button(if (playbackIsActive) "PAUSE" else "PLAY", Modifier.weight(1f)) {
                        scope.launch {
                            try {
                                if (playbackIsActive) {
                                    state.localPlayer.pause()
                                } else {
                                    state.localPlayer.play()
                                }
                                state.playbackMessage = null
                            } catch (exception: IllegalStateException) {
                                state.playbackMessage =
                                    "Playback failed: ${exception.message ?: "Oboe output unavailable"}"
                            }
                        }
                    }
                }
                Slider(
                    value = seekProgress.coerceIn(0f, 1f),
                    onValueChange = {
                        seekProgress = it
                        isSeeking = true
                    },
                    onValueChangeFinished = {
                        if (playbackDurationMs > 0) {
                            val seekToMs = (seekProgress * playbackDurationMs).toLong()
                            scope.launch {
                                try {
                                    state.localPlayer.seekTo(seekToMs)
                                    state.playbackMessage = null
                                } catch (exception: IllegalStateException) {
                                    state.playbackMessage =
                                        "Seek failed: ${exception.message ?: "decoder unavailable"}"
                                } finally {
                                    isSeeking = false
                                }
                            }
                        } else {
                            isSeeking = false
                        }
                    },
                    enabled = playbackIsPrepared && playbackDurationMs > 0,
                    colors = SliderDefaults.colors(
                        thumbColor = Part2Cyan,
                        activeTrackColor = Part2Cyan,
                        inactiveTrackColor = Part2Border,
                    ),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(formatPlaybackTime(playbackPositionMs), color = Color(0xFF92929A), fontSize = 10.sp)
                    Text(formatPlaybackTime(playbackDurationMs), color = Color(0xFF92929A), fontSize = 10.sp)
                }
                Button(
                    onClick = {
                        val enabled = !dspEnabled
                        dspEnabled = enabled
                        context.getSharedPreferences(
                            LocalPlaybackService.PREFERENCES_NAME,
                            Context.MODE_PRIVATE,
                        ).edit().putBoolean(LocalPlaybackService.KEY_DSP_ENABLED, enabled).apply()
                        NativeAudioEngine.setDspEnabled(enabled)
                        requestTileRefresh(context)
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (dspEnabled) Color(0xFF123037) else Color(0xFF25252B),
                        contentColor = if (dspEnabled) Part2Cyan else Color.White,
                    ),
                ) {
                    Text("DSP ${if (dspEnabled) "ON" else "OFF"} · QUICK SETTINGS TILE")
                }
                playbackError?.let { Text(it, color = Color(0xFFFF7777), fontSize = 11.sp) }
                Text(
                    "Local FLAC / WAV / MP3 / M4A · Android PCM decode → lock-free ring → Oboe 64-bit DSP.",
                    color = Color(0xFF777780),
                    fontSize = 10.sp,
                )
            }
        }

        VisualizerCard(metrics)

        Part2Card {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Part2Heading("IMPULSE RESPONSE CONVOLVER", Part2Violet)
                Text(
                    state.irName ?: "No WAV impulse response loaded",
                    color = Color(0xFFB0B0B8),
                    fontSize = 12.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Part2Button("LOAD LOCAL WAV IR", Modifier.weight(1f)) {
                        irPicker.launch(arrayOf("audio/wav", "audio/x-wav", "*/*"))
                    }
                    if (state.irLoaded) {
                        Part2Button("CLEAR", Modifier.weight(0.45f)) {
                            NativeAudioEngine.clearImpulseResponse()
                            state.irLoaded = false
                            state.irName = null
                            state.irMessage = "Impulse response cleared."
                        }
                    }
                }
                if (state.irLoaded) {
                    Part2ValueSlider("Wet / Dry", dsp.impulseWet, 0f..1f, Part2Violet) {
                        dsp.impulseWet = it
                        NativeAudioEngine.setImpulseWet(it)
                    }
                }
                state.irMessage?.let { Text(it, color = Color(0xFF92929A), fontSize = 11.sp) }
                Text(
                    "Partitioned 128-frame overlap-save · 48 kHz · up to 8,192 IR frames.",
                    color = Color(0xFF777780),
                    fontSize = 10.sp,
                )
            }
        }

        Part2Card {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Part2Heading("ON-DEVICE FOUR-STEM MIXER", Part2Cyan)
                Text(
                    "Load a local quantized ONNX model with float32 [1,2,N] input and four stereo outputs.",
                    color = Color(0xFF92929A),
                    fontSize = 11.sp,
                )
                Part2Button("LOAD LOCAL ONNX MODEL", Modifier.fillMaxWidth()) {
                    modelPicker.launch(arrayOf("application/octet-stream", "application/onnx", "*/*"))
                }
                state.modelName?.let { Text(it, color = Color.White, fontSize = 12.sp) }
                state.modelMessage?.let { Text(it, color = Color(0xFF92929A), fontSize = 11.sp) }
                if (state.isSeparating) {
                    Text(
                        "Separating stems · ${state.separationProgress}%",
                        color = Part2Cyan,
                        fontSize = 11.sp,
                    )
                }
                Part2Button(
                    if (state.isSeparating) "SEPARATING…" else "SEPARATE CURRENT LOCAL TRACK",
                    Modifier.fillMaxWidth(),
                    enabled = !state.isSeparating && state.trackUri != null && state.modelName != null,
                ) {
                    val track = state.trackUri ?: return@Part2Button
                    state.isSeparating = true
                    state.separationProgress = 0
                    scope.launch {
                        try {
                            val result = state.stemMixer.separate(
                                context,
                                track,
                                state.stemGains.toFloatArray(),
                            ) { progress ->
                                mainHandler.post { state.separationProgress = progress }
                            }
                            state.stemResult = result
                            state.mixedStemFile = result.mixedFile
                            state.modelMessage = "Four local stems rendered · ${result.sampleRate} Hz."
                        } catch (exception: IOException) {
                            state.modelMessage = "Stem separation failed: ${exception.message ?: "invalid model/audio"}"
                        } catch (exception: OrtException) {
                            state.modelMessage = "Stem separation failed: ${exception.message ?: "ONNX inference error"}"
                        } catch (exception: SecurityException) {
                            state.modelMessage = "Stem separation failed: local file access was denied."
                        } finally {
                            state.isSeparating = false
                        }
                    }
                }
                state.stemResult?.let { result ->
                    StemNames.forEachIndexed { index, name ->
                        Part2ValueSlider(
                            name,
                            state.stemGains[index],
                            0f..2f,
                            if (index % 2 == 0) Part2Cyan else Part2Violet,
                        ) { state.stemGains[index] = it }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Part2Button("RENDER STEM MIX", Modifier.weight(1f)) {
                            scope.launch {
                                try {
                                    val oldMix = state.mixedStemFile
                                    val newMix = state.stemMixer.remix(result, state.stemGains.toFloatArray())
                                    state.mixedStemFile = newMix
                                    if (oldMix != null && oldMix != result.mixedFile) oldMix.delete()
                                    state.modelMessage = "Stem mix rendered locally."
                                } catch (exception: IOException) {
                                    state.modelMessage = "Stem mix failed: ${exception.message ?: "WAV I/O error"}"
                                }
                            }
                        }
                        Part2Button("PLAY MIX", Modifier.weight(0.75f)) {
                            state.mixedStemFile?.let { mix ->
                                startLocalPlayback(
                                    context,
                                    state,
                                    Uri.fromFile(mix),
                                    "Demucs stem mix",
                                    scope,
                                )
                            }
                        }
                    }
                }
                Text(
                    "Inference is an offline render, not real-time Demucs; the generated stem mixer is local.",
                    color = Color(0xFF777780),
                    fontSize = 10.sp,
                )
            }
        }

        Part2Card {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Part2Heading("BATCH MASTERING EXPORT", Part2Violet)
                Text(
                    "FFmpeg 9.1 · EBU R128 two-pass loudness analysis · local FLAC, WAV, or 320 kb/s M4A.",
                    color = Color(0xFF92929A),
                    fontSize = 11.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MasteredAudioFormat.entries.forEach { format ->
                        Part2Button(format.extension.uppercase(Locale.US), Modifier.weight(1f)) {
                            pendingExportFormat.value = format
                            val mime = when (format) {
                                MasteredAudioFormat.FLAC -> "audio/flac"
                                MasteredAudioFormat.WAV -> "audio/wav"
                                MasteredAudioFormat.M4A -> "audio/mp4"
                            }
                            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
                                .addCategory(Intent.CATEGORY_OPENABLE)
                                .setType(mime)
                                .putExtra(
                                    Intent.EXTRA_TITLE,
                                    "EncoDSP_Master.${format.extension}",
                                )
                            exportPicker.launch(intent)
                        }
                    }
                }
                if (state.isExporting) {
                    Text("Rendering offline…", color = Part2Cyan, fontSize = 11.sp)
                }
                state.exportMessage?.let { Text(it, color = Color(0xFF92929A), fontSize = 11.sp) }
            }
        }

        Part2Card {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Part2Heading("COLOROS 17 DEVICE CARE", Part2Violet)
                Text(
                    "For background playback, allow background activity and lock EncoDSP in Recents.",
                    color = Color(0xFF92929A),
                    fontSize = 11.sp,
                )
                Part2Button("BATTERY PROTECTION SETTINGS", Modifier.fillMaxWidth()) {
                    val powerManager = context.getSystemService(PowerManager::class.java)
                    if (powerManager.isIgnoringBatteryOptimizations(context.packageName)) {
                        batteryMessage = "Battery optimization exemption is already enabled."
                    } else {
                        try {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:${context.packageName}"),
                                ),
                            )
                        } catch (exception: ActivityNotFoundException) {
                            batteryMessage = "Battery optimization settings are unavailable on this device."
                        }
                    }
                }
                batteryMessage?.let {
                    Text(it, color = Color(0xFF92929A), fontSize = 11.sp)
                }
                Text(
                    "Avoid double EQ: set OPPO Alive Audio and Enco Master EQ to Off / Original Sound.",
                    color = Color(0xFF85858D),
                    fontSize = 10.sp,
                )
            }
        }
    }
}

@Composable
private fun VisualizerCard(metrics: PlaybackMetricsSnapshot) {
    Part2Card {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Part2Heading("LIVE PLAYBACK METERS", Part2Cyan)
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(90.dp)
                    .background(Color(0xFF09090B), RoundedCornerShape(10.dp)),
            ) {
                val gap = 2.dp.toPx()
                val barWidth = (size.width - gap * (metrics.spectrum.size + 1)) /
                    metrics.spectrum.size
                metrics.spectrum.forEachIndexed { index, level ->
                    val height = size.height * level.coerceIn(0f, 1f)
                    drawRoundRect(
                        color = if (index % 4 == 0) Part2Violet else Part2Cyan,
                        topLeft = Offset(gap + index * (barWidth + gap), size.height - height),
                        size = Size(barWidth.coerceAtLeast(1f), height),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()),
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "ST LUFS est. ${String.format(Locale.US, "%.1f", metrics.shortTermLufs)}",
                    color = Color.White,
                    fontSize = 11.sp,
                )
                Text(
                    "PEAK ${String.format(Locale.US, "%.1f", metrics.truePeakDbfs)} dBFS",
                    color = Part2Cyan,
                    fontSize = 11.sp,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("L", color = Color(0xFF85858D), fontSize = 10.sp)
                Canvas(
                    modifier = Modifier
                        .weight(1f)
                        .height(20.dp)
                        .padding(horizontal = 8.dp),
                ) {
                    val center = size.width / 2
                    drawLine(
                        Color(0xFF303036),
                        Offset(0f, size.height / 2),
                        Offset(size.width, size.height / 2),
                    )
                    val dotX = center + metrics.phaseCorrelation.coerceIn(-1f, 1f) * center
                    drawLine(
                        Part2Violet,
                        Offset(center, size.height / 2),
                        Offset(dotX, size.height / 2),
                        strokeWidth = 4.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                    drawCircle(Part2Cyan, 4.dp.toPx(), Offset(dotX, size.height / 2))
                }
                Text("R", color = Color(0xFF85858D), fontSize = 10.sp)
                Text(
                    "  PHASE ${String.format(Locale.US, "%+.2f", metrics.phaseCorrelation)}",
                    color = Color(0xFF92929A),
                    fontSize = 10.sp,
                )
            }
            Text(
                "Spectrum and short-term loudness estimate are measured from the live PCM path.",
                color = Color(0xFF777780),
                fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun Part2ValueSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    color: Color,
    onChange: (Float) -> Unit,
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, color = Color(0xFFD7D7DC), fontSize = 12.sp)
            Text(
                String.format(Locale.US, "%.0f%%", value * 100f),
                color = color,
                fontSize = 11.sp,
            )
        }
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = color,
                activeTrackColor = color,
                inactiveTrackColor = Color(0xFF303036),
            ),
        )
    }
}

@Composable
private fun Part2Button(
    label: String,
    modifier: Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 8.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0xFF09090B),
            contentColor = Part2Cyan,
            disabledContainerColor = Color(0xFF09090B),
            disabledContentColor = Color(0xFF66666E),
        ),
        shape = RoundedCornerShape(10.dp),
    ) {
        Text(label, fontSize = 10.sp, maxLines = 1)
    }
}

@Composable
private fun Part2Card(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Part2Border),
        colors = CardDefaults.cardColors(containerColor = Part2Card),
    ) {
        Column(Modifier.padding(16.dp)) { content() }
    }
}

@Composable
private fun Part2Heading(text: String, color: Color) {
    Text(text, color = color, fontSize = 11.sp, letterSpacing = 0.8.sp)
}

private fun startLocalPlayback(
    context: Context,
    state: Part2StudioState,
    uri: Uri,
    name: String,
    scope: CoroutineScope,
) {
    state.trackUri = uri
    state.trackName = name
    state.playbackMessage = null
    scope.launch {
        try {
            state.localPlayer.open(context, uri, name)
        } catch (exception: IOException) {
            state.playbackMessage = "Playback failed: ${exception.message ?: "invalid audio file"}"
        } catch (exception: SecurityException) {
            state.playbackMessage = "Playback failed: access to the selected file was denied."
        } catch (exception: IllegalStateException) {
            state.playbackMessage = "Playback failed: ${exception.message ?: "Oboe output unavailable"}"
        } catch (exception: IllegalArgumentException) {
            state.playbackMessage = "Playback failed: ${exception.message ?: "unsupported audio format"}"
        }
    }
}

private fun formatPlaybackTime(milliseconds: Int): String {
    val seconds = milliseconds.coerceAtLeast(0) / 1000
    return String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60)
}

private fun queryDisplayName(context: Context, uri: Uri): String {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) cursor.getString(index)?.let { return it }
            }
        }
    return uri.lastPathSegment ?: "Local audio"
}

private fun requestTileRefresh(context: Context) {
        TileService.requestListeningState(
            context,
            ComponentName(context, StudioTileService::class.java),
        )
}
