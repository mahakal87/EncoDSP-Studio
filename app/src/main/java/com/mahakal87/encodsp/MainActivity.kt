package com.mahakal87.encodsp

import android.Manifest
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.TileService
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.mahakal87.encodsp.ui.theme.EncoDSPTheme
import java.io.IOException
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

private val AccentCyan = Color(0xFF00E5FF)
private val AccentViolet = Color(0xFF7C4DFF)
private val CardColor = Color(0xFF111114)
private val BorderColor = Color(0xFF222228)
private val DefaultBands = listOf(
    31.5f, 63f, 125f, 250f, 500f, 1000f, 1600f, 2500f,
    4000f, 6000f, 7500f, 9000f, 11000f, 13000f, 16000f, 20000f,
)

private object FeatureFlag {
    const val AUTO_HEADROOM = 1 shl 0
    const val LINEAR_PHASE_FIR = 1 shl 1
    const val TRUE_PEAK_LIMITER = 1 shl 2
    const val SUB_BASS = 1 shl 3
    const val DE_MUD = 1 shl 4
    const val AIR_EXCITER = 1 shl 5
    const val DE_ESSER = 1 shl 6
    const val RESONANCE = 1 shl 7
    const val TRANSIENT = 1 shl 8
    const val UPWARD_DETAIL = 1 shl 9
    const val FLETCHER_MUNSON = 1 shl 10
    const val WARMTH = 1 shl 11
    const val SPATIALIZER = 1 shl 12
}

internal class DspUiState {
    var isBypassed by mutableStateOf(false)
    var outputGainDb by mutableFloatStateOf(0f)
    var stereoWidth by mutableFloatStateOf(1f)
    var spatialDepth by mutableFloatStateOf(0.35f)
    var impulseWet by mutableFloatStateOf(0f)
    var subBassAmount by mutableFloatStateOf(0.25f)
    var deMudAmount by mutableFloatStateOf(0.25f)
    var airAmount by mutableFloatStateOf(0.2f)
    var deEsserAmount by mutableFloatStateOf(0.35f)
    var resonanceAmount by mutableFloatStateOf(0.3f)
    var transientAmount by mutableFloatStateOf(0.15f)
    var upwardAmount by mutableFloatStateOf(0.15f)
    var warmthAmount by mutableFloatStateOf(0.15f)
    var autoHeadroom by mutableStateOf(true)
    var linearPhaseFir by mutableStateOf(false)
    var truePeakLimiter by mutableStateOf(true)
    var subBassEnabled by mutableStateOf(false)
    var deMudEnabled by mutableStateOf(false)
    var airExciterEnabled by mutableStateOf(false)
    var deEsserEnabled by mutableStateOf(false)
    var resonanceEnabled by mutableStateOf(false)
    var transientEnabled by mutableStateOf(false)
    var upwardEnabled by mutableStateOf(false)
    var fletcherMunsonEnabled by mutableStateOf(false)
    var warmthEnabled by mutableStateOf(false)
    var spatializerEnabled by mutableStateOf(false)
    var activePreset by mutableStateOf("₹25K Flagship Reference")
    val bands = mutableStateListOf<PeqBandValue>().apply {
        DefaultBands.forEach { add(PeqBandValue(it, 0f, 0.707f)) }
    }

    fun featureFlags(): Int =
        (if (autoHeadroom) FeatureFlag.AUTO_HEADROOM else 0) or
            (if (linearPhaseFir) FeatureFlag.LINEAR_PHASE_FIR else 0) or
            (if (truePeakLimiter) FeatureFlag.TRUE_PEAK_LIMITER else 0) or
            (if (subBassEnabled) FeatureFlag.SUB_BASS else 0) or
            (if (deMudEnabled) FeatureFlag.DE_MUD else 0) or
            (if (airExciterEnabled) FeatureFlag.AIR_EXCITER else 0) or
            (if (deEsserEnabled) FeatureFlag.DE_ESSER else 0) or
            (if (resonanceEnabled) FeatureFlag.RESONANCE else 0) or
            (if (transientEnabled) FeatureFlag.TRANSIENT else 0) or
            (if (upwardEnabled) FeatureFlag.UPWARD_DETAIL else 0) or
            (if (fletcherMunsonEnabled) FeatureFlag.FLETCHER_MUNSON else 0) or
            (if (warmthEnabled) FeatureFlag.WARMTH else 0) or
            (if (spatializerEnabled) FeatureFlag.SPATIALIZER else 0)

    fun pushAll() {
        NativeAudioEngine.setParameters(outputGainDb, stereoWidth, isBypassed)
        NativeAudioEngine.setFeatureFlags(featureFlags())
        NativeAudioEngine.setModuleLevels(
            subBassAmount,
            deMudAmount,
            airAmount,
            deEsserAmount,
            resonanceAmount,
            transientAmount,
            upwardAmount,
            warmthAmount,
        )
        NativeAudioEngine.setSpatialDepth(spatialDepth)
        NativeAudioEngine.setImpulseWet(impulseWet)
        val currentBands = bands.toList()
        if (
            NativeAudioEngine.setBands(
                currentBands.map { it.frequencyHz }.toFloatArray(),
                currentBands.map { it.gainDb }.toFloatArray(),
                currentBands.map { it.q }.toFloatArray(),
            )
        ) {
            SystemAudioService.updatePeqBands(currentBands)
        }
    }

    fun pushFeatures() {
        NativeAudioEngine.setFeatureFlags(featureFlags())
    }

    fun pushBand(index: Int) {
        val band = bands[index]
        if (NativeAudioEngine.setBand(index, band.frequencyHz, band.gainDb, band.q)) {
            SystemAudioService.updatePeqBands(bands.toList())
        }
    }

    fun replaceBands(values: List<PeqBandValue>, sendToNative: Boolean = true): Boolean {
        require(values.size == 16)
        val accepted = if (sendToNative) {
            NativeAudioEngine.setBands(
                values.map { it.frequencyHz }.toFloatArray(),
                values.map { it.gainDb }.toFloatArray(),
                values.map { it.q }.toFloatArray(),
            )
        } else {
            true
        }
        if (!accepted) return false
        bands.indices.forEach { bands[it] = values[it] }
        activePreset = "Custom EQ"
        if (sendToNative) SystemAudioService.updatePeqBands(values)
        return true
    }
}

private data class StudioPreset(
    val name: String,
    val gains: List<Float>,
    val features: Int,
    val stereoWidth: Float = 1f,
    val spatialDepth: Float = 0.35f,
    val subBassAmount: Float = 0.25f,
    val airAmount: Float = 0.2f,
)

private val StudioPresets = listOf(
    StudioPreset(
        "₹25K Flagship Reference",
        listOf(-1f, 0f, 0.7f, 0.4f, 0f, -0.2f, 0f, 0.2f, 0f, 0.4f, 0.3f, 0.5f, 0.4f, 0.2f, 0f, -0.3f),
        FeatureFlag.AUTO_HEADROOM or FeatureFlag.TRUE_PEAK_LIMITER or
            FeatureFlag.DE_MUD or FeatureFlag.DE_ESSER or FeatureFlag.RESONANCE,
    ),
    StudioPreset(
        "Enco Sub-Bass Punch",
        listOf(2.5f, 2f, 1.2f, 0.3f, -0.5f, -0.3f, 0f, 0f, 0f, 0f, 0.2f, 0.3f, 0.2f, 0f, -0.4f, -0.5f),
        FeatureFlag.AUTO_HEADROOM or FeatureFlag.TRUE_PEAK_LIMITER or
            FeatureFlag.SUB_BASS or FeatureFlag.DE_MUD,
        subBassAmount = 0.55f,
    ),
    StudioPreset(
        "OPPO Alive-Style Spatial Stage",
        listOf(-0.5f, 0f, 0.2f, 0f, -0.2f, 0f, 0.2f, 0.4f, 0f, 0.4f, 0.6f, 0.5f, 0.3f, 0.2f, 0f, -0.3f),
        FeatureFlag.AUTO_HEADROOM or FeatureFlag.TRUE_PEAK_LIMITER or FeatureFlag.SPATIALIZER,
        stereoWidth = 1.25f,
        spatialDepth = 0.75f,
    ),
    StudioPreset(
        "Crystal Vocals & Dialogue",
        listOf(-0.5f, -0.3f, 0f, -0.4f, -0.2f, 0.3f, 0.8f, 1.2f, 0.8f, 0.3f, -0.5f, -0.4f, 0.2f, 0.3f, 0f, -0.5f),
        FeatureFlag.AUTO_HEADROOM or FeatureFlag.TRUE_PEAK_LIMITER or
            FeatureFlag.DE_ESSER or FeatureFlag.RESONANCE or FeatureFlag.UPWARD_DETAIL,
    ),
    StudioPreset(
        "47ms Gaming Footstep Clarity",
        listOf(-1f, -0.5f, 0f, -0.6f, -0.3f, 0f, 0.5f, 1f, 0.8f, 0.3f, 0.2f, 0f, 0f, 0f, -0.3f, -0.5f),
        FeatureFlag.AUTO_HEADROOM or FeatureFlag.TRUE_PEAK_LIMITER or
            FeatureFlag.DE_MUD or FeatureFlag.TRANSIENT or FeatureFlag.RESONANCE,
    ),
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            EncoDSPTheme {
                EncoDSPApp(
                    context = this,
                    onSystemEngineChanged = ::setSystemEngine,
                )
            }
        }
    }

    private fun setSystemEngine(enabled: Boolean) {
        val intent = Intent(this, SystemAudioService::class.java)
        if (enabled) {
            ContextCompat.startForegroundService(this, intent)
        } else {
            intent.action = SystemAudioService.ACTION_STOP
            startService(intent)
        }
    }
}

@Composable
private fun EncoDSPApp(
    context: Context,
    onSystemEngineChanged: (Boolean) -> Unit,
) {
    val dsp = remember { DspUiState() }
    val part2State = remember { Part2StudioState() }
    var showEqualizer by remember { mutableStateOf(false) }
    var importMessage by remember { mutableStateOf<String?>(null) }

    val autoEqPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            importMessage = try {
                val contents = context.contentResolver.openInputStream(uri)
                    ?.bufferedReader()
                    ?.use { it.readText() }
                    ?: throw IOException("The selected file could not be opened.")
                val imported = AutoEqImporter.parse(contents, dsp.bands.toList())
                check(dsp.replaceBands(imported)) { "The native EQ rejected the imported bands." }
                "AutoEq curve imported into 16 bands."
            } catch (exception: IOException) {
                "Import failed: ${exception.message ?: "could not read the file"}"
            } catch (exception: SecurityException) {
                "Import failed: access to the selected file was denied."
            } catch (exception: IllegalArgumentException) {
                "Import failed: ${exception.message ?: "unsupported AutoEq format"}"
                    } catch (exception: IllegalStateException) {
                        "Import failed: ${exception.message ?: "native EQ rejected the imported bands"}"
            }
        }
    }

    LaunchedEffect(Unit) {
        dsp.pushAll()
        val preferences = context.getSharedPreferences(
            LocalPlaybackService.PREFERENCES_NAME,
            Context.MODE_PRIVATE,
        )
        NativeAudioEngine.setDspEnabled(
            preferences.getBoolean(LocalPlaybackService.KEY_DSP_ENABLED, true),
        )
    }

    LaunchedEffect(dsp.activePreset) {
        context.getSharedPreferences(
            LocalPlaybackService.PREFERENCES_NAME,
            Context.MODE_PRIVATE,
        ).edit().putString(LocalPlaybackService.KEY_ACTIVE_PRESET, dsp.activePreset).apply()
        TileService.requestListeningState(
            context,
            ComponentName(context, StudioTileService::class.java),
        )
    }
    DisposableEffect(part2State) {
        onDispose(part2State::close)
    }

    if (showEqualizer) {
        EqualizerScreen(
            dsp = dsp,
            importMessage = importMessage,
            onBack = { showEqualizer = false },
            onImport = { autoEqPicker.launch("*/*") },
        )
    } else {
        Dashboard(
            context = context,
            dsp = dsp,
            part2State = part2State,
            onSystemEngineChanged = onSystemEngineChanged,
            onOpenEqualizer = {
                importMessage = null
                showEqualizer = true
            },
        )
    }
}

@Composable
private fun Dashboard(
    context: Context,
    dsp: DspUiState,
    part2State: Part2StudioState,
    onSystemEngineChanged: (Boolean) -> Unit,
    onOpenEqualizer: () -> Unit,
) {
    var systemEnabled by remember { mutableStateOf(false) }

    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            systemEnabled = true
            onSystemEngineChanged(true)
        }
    }

    fun toggleSystemEngine(enabled: Boolean) {
        if (!enabled) {
            systemEnabled = false
            onSystemEngineChanged(false)
        } else if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            systemEnabled = true
            onSystemEngineChanged(true)
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .windowInsetsPadding(WindowInsets.safeDrawing),
        color = Color.Black,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, top = 22.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        "ENCODSP  /  STUDIO",
                        color = AccentCyan,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 2.sp,
                    )
                    Text(
                        "Master your sound.",
                        color = Color.White,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "LOCAL AUDIO • NO CLOUD • NO TRACKING",
                        color = Color(0xFF85858D),
                        fontSize = 10.sp,
                        letterSpacing = 1.2.sp,
                    )
                }
            }

            item { BypassPill(dsp = dsp) }

            item {
                CardSurface {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionTitle("REFERENCE PRESETS", AccentViolet)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(StudioPresets.size) { index ->
                                val preset = StudioPresets[index]
                                FilterChip(
                                    selected = dsp.activePreset == preset.name,
                                    onClick = { applyPreset(dsp, preset) },
                                    label = { Text(preset.name, fontSize = 11.sp) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = AccentViolet,
                                        selectedLabelColor = Color.White,
                                        containerColor = Color(0xFF09090B),
                                        labelColor = Color(0xFFD7D7DC),
                                    ),
                                )
                            }
                        }
                        Text(
                            dsp.activePreset,
                            color = Color(0xFF92929A),
                            fontSize = 11.sp,
                        )
                    }
                }
            }

            item {
                CardSurface {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            SectionTitle("SYSTEM-MIX EFFECT", AccentCyan)
                            Text(
                                "Enhance connected playback",
                                color = Color.White,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                if (systemEnabled) "Foreground engine active" else "Waiting for you to enable",
                                color = Color(0xFF92929A),
                                fontSize = 12.sp,
                            )
                            Text(
                                "Android may restrict system effects; local tracks use the native DSP path.",
                                color = Color(0xFF777780),
                                fontSize = 11.sp,
                            )
                        }
                        Switch(
                            checked = systemEnabled,
                            onCheckedChange = ::toggleSystemEngine,
                            colors = studioSwitchColors(),
                        )
                    }
                }
            }

            item {
                CardSurface {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                SectionTitle("OPPO ENCO BUDS3 PRO", AccentViolet)
                                Text(
                                    if (systemEnabled) {
                                        "Watching Bluetooth audio routes"
                                    } else {
                                        "Enable system audio to watch routes"
                                    },
                                    color = Color(0xFF92929A),
                                    fontSize = 12.sp,
                                )
                            }
                            StatusDot(active = systemEnabled)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF09090B), RoundedCornerShape(12.dp))
                                .padding(13.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Spec("DRIVER", "12.4 mm titanium")
                            Spec("CODEC", "AAC / SBC")
                            Spec("LINK", "Bluetooth 5.4")
                        }
                    }
                }
            }

            item { Part2StudioPanels(context, dsp, part2State) }

            item {
                CardSurface {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SectionTitle("QUICK TUNING", AccentCyan)
                        StudioSlider(
                            "Output gain",
                            String.format(Locale.US, "%+.1f dB", dsp.outputGainDb),
                            dsp.outputGainDb,
                            -12f..12f,
                            AccentCyan,
                        ) {
                            dsp.outputGainDb = it
                            NativeAudioEngine.setParameters(dsp.outputGainDb, dsp.stereoWidth, dsp.isBypassed)
                        }
                        StudioSlider(
                            "M/S width",
                            "${(dsp.stereoWidth * 100).toInt()}%",
                            dsp.stereoWidth,
                            0f..1.8f,
                            AccentViolet,
                        ) {
                            dsp.stereoWidth = it
                            NativeAudioEngine.setParameters(dsp.outputGainDb, dsp.stereoWidth, dsp.isBypassed)
                        }
                        Button(
                            onClick = onOpenEqualizer,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF09090B),
                                contentColor = AccentCyan,
                            ),
                            border = BorderStroke(1.dp, BorderColor),
                        ) {
                            Text("OPEN 16-BAND EQ & DSP MODULES")
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("PRIVATE BY DESIGN", color = Color(0xFF6D6D75), fontSize = 10.sp)
                    Spacer(Modifier.width(7.dp))
                    Text("•", color = AccentCyan, fontSize = 12.sp)
                    Spacer(Modifier.width(7.dp))
                    Text(
                        "ALL PROCESSING STAYS ON DEVICE",
                        color = Color(0xFF6D6D75),
                        fontSize = 10.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun EqualizerScreen(
    dsp: DspUiState,
    importMessage: String?,
    onBack: () -> Unit,
    onImport: () -> Unit,
) {
    var selectedBand by remember { mutableIntStateOf(0) }
    val selected = dsp.bands[selectedBand]

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .windowInsetsPadding(WindowInsets.safeDrawing),
        color = Color.Black,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Button(
                    onClick = onBack,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CardColor,
                        contentColor = Color.White,
                    ),
                    border = BorderStroke(1.dp, BorderColor),
                ) {
                    Text("‹  STUDIO")
                }
                SectionTitle("16-BAND PEQ", AccentCyan)
            }

            CardSurface {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EqualizerGraph(
                        bands = dsp.bands,
                        selectedBand = selectedBand,
                        onSelectBand = { selectedBand = it },
                        onEditBand = { index, frequency, gain ->
                            val old = dsp.bands[index]
                            dsp.bands[index] = old.copy(frequencyHz = frequency, gainDb = gain)
                            dsp.pushBand(index)
                            dsp.activePreset = "Custom EQ"
                        },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("20 Hz", color = Color(0xFF777780), fontSize = 10.sp)
                        Text("1 kHz", color = Color(0xFF777780), fontSize = 10.sp)
                        Text("20 kHz", color = Color(0xFF777780), fontSize = 10.sp)
                    }
                    Text(
                        "Tap a node to select it, then drag to set frequency and gain.",
                        color = Color(0xFF92929A),
                        fontSize = 11.sp,
                    )
                }
            }

            CardSurface {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SectionTitle("BAND ${selectedBand + 1}", AccentViolet)
                    StudioSlider(
                        "Frequency",
                        formatFrequency(selected.frequencyHz),
                        frequencyToSlider(selected.frequencyHz),
                        0f..1f,
                        AccentCyan,
                    ) { slider ->
                        val frequency = sliderToFrequency(slider)
                        dsp.bands[selectedBand] = selected.copy(frequencyHz = frequency)
                        dsp.pushBand(selectedBand)
                        dsp.activePreset = "Custom EQ"
                    }
                    StudioSlider(
                        "Gain",
                        String.format(Locale.US, "%+.1f dB", selected.gainDb),
                        selected.gainDb,
                        -12f..12f,
                        AccentCyan,
                    ) { gain ->
                        dsp.bands[selectedBand] = selected.copy(gainDb = gain)
                        dsp.pushBand(selectedBand)
                        dsp.activePreset = "Custom EQ"
                    }
                    StudioSlider(
                        "Q-factor",
                        String.format(Locale.US, "%.2f", selected.q),
                        selected.q,
                        0.1f..10f,
                        AccentViolet,
                    ) { q ->
                        dsp.bands[selectedBand] = selected.copy(q = q)
                        dsp.pushBand(selectedBand)
                        dsp.activePreset = "Custom EQ"
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        dsp.bands.forEachIndexed { index, band ->
                            Button(
                                onClick = { selectedBand = index },
                                modifier = Modifier.weight(1f).height(32.dp),
                                contentPadding = PaddingValues(0.dp),
                                shape = RoundedCornerShape(8.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (index == selectedBand) AccentCyan else Color(0xFF09090B),
                                    contentColor = if (index == selectedBand) Color.Black else Color(0xFFB0B0B8),
                                ),
                            ) {
                                Text(
                                    (index + 1).toString(),
                                    fontSize = 8.sp,
                                )
                            }
                        }
                    }
                }
            }

            CardSurface {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionTitle("EQ MODE & HEADROOM", AccentCyan)
                    val positiveGain = maxOf(0f, dsp.bands.maxOf { it.gainDb })
                    Text(
                        if (dsp.autoHeadroom) {
                            "Auto Headroom: -${String.format(Locale.US, "%.1f", positiveGain)} dB • Limiter: -0.3 dBFS"
                        } else {
                            "Auto Headroom: MANUAL • Limiter: -0.3 dBFS"
                        },
                        color = AccentCyan,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                    )
                    FeatureToggle(
                        "Auto headroom",
                        "Disable for manual pre-gain override.",
                        dsp.autoHeadroom,
                    ) {
                        dsp.autoHeadroom = it
                        dsp.pushFeatures()
                    }
                    FeatureToggle(
                        "4× oversampled true-peak limiter",
                        "Immediate attack, 70 ms release, −0.3 dBFS ceiling.",
                        dsp.truePeakLimiter,
                    ) {
                        dsp.truePeakLimiter = it
                        dsp.pushFeatures()
                    }
                    FeatureToggle(
                        "Linear-phase partitioned FIR",
                        "2048-tap, 128-frame partitions; about 24 ms latency.",
                        dsp.linearPhaseFir,
                    ) {
                        dsp.linearPhaseFir = it
                        dsp.pushFeatures()
                    }
                    Button(
                        onClick = onImport,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF09090B),
                            contentColor = AccentViolet,
                        ),
                        border = BorderStroke(1.dp, BorderColor),
                    ) {
                        Text("IMPORT AUTOEQ .TXT / .CSV")
                    }
                    importMessage?.let {
                        Text(it, color = Color(0xFFB0B0B8), fontSize = 12.sp)
                    }
                }
            }

            CardSurface {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionTitle("HARDWARE CORRECTION", AccentViolet)
                    FeatureToggle("Sub-bass harmonics · 25–60 Hz", "Adds a low-level octave harmonic.", dsp.subBassEnabled) {
                        dsp.subBassEnabled = it
                        dsp.pushFeatures()
                    }
                    if (dsp.subBassEnabled) {
                        ModuleAmount("Synth amount", dsp.subBassAmount, AccentCyan) {
                            dsp.subBassAmount = it
                            pushModuleLevels(dsp)
                        }
                    }
                    FeatureToggle("Dynamic de-mud · 180–260 Hz", "Reduces the 220 Hz band when its envelope rises.", dsp.deMudEnabled) {
                        dsp.deMudEnabled = it
                        dsp.pushFeatures()
                    }
                    if (dsp.deMudEnabled) {
                        ModuleAmount("De-mud amount", dsp.deMudAmount, AccentCyan) {
                            dsp.deMudAmount = it
                            pushModuleLevels(dsp)
                        }
                    }
                    FeatureToggle("Air exciter · 8–16 kHz", "Adds harmonic detail in the upper-treble band.", dsp.airExciterEnabled) {
                        dsp.airExciterEnabled = it
                        dsp.pushFeatures()
                    }
                    if (dsp.airExciterEnabled) {
                        ModuleAmount("Air amount", dsp.airAmount, AccentCyan) {
                            dsp.airAmount = it
                            pushModuleLevels(dsp)
                        }
                    }
                    FeatureToggle("Dynamic de-esser · 6–7.5 kHz", "Envelope-controlled sibilance reduction.", dsp.deEsserEnabled) {
                        dsp.deEsserEnabled = it
                        dsp.pushFeatures()
                    }
                    if (dsp.deEsserEnabled) {
                        ModuleAmount("De-esser amount", dsp.deEsserAmount, AccentCyan) {
                            dsp.deEsserAmount = it
                            pushModuleLevels(dsp)
                        }
                    }
                    FeatureToggle("Adaptive resonance suppressor · 2.5–8 kHz", "Dynamic reduction centered near 4.5 kHz.", dsp.resonanceEnabled) {
                        dsp.resonanceEnabled = it
                        dsp.pushFeatures()
                    }
                    if (dsp.resonanceEnabled) {
                        ModuleAmount("Resonance amount", dsp.resonanceAmount, AccentCyan) {
                            dsp.resonanceAmount = it
                            pushModuleLevels(dsp)
                        }
                    }
                    FeatureToggle("Transient attack shaper", "Adds a restrained sample-to-sample attack component.", dsp.transientEnabled) {
                        dsp.transientEnabled = it
                        dsp.pushFeatures()
                    }
                    if (dsp.transientEnabled) {
                        ModuleAmount("Attack amount", dsp.transientAmount, AccentCyan) {
                            dsp.transientAmount = it
                            pushModuleLevels(dsp)
                        }
                    }
                    FeatureToggle("Upward micro-detail · below −35 dBFS", "Raises low-level detail; can also raise noise.", dsp.upwardEnabled) {
                        dsp.upwardEnabled = it
                        dsp.pushFeatures()
                    }
                    if (dsp.upwardEnabled) {
                        ModuleAmount("Detail amount", dsp.upwardAmount, AccentCyan) {
                            dsp.upwardAmount = it
                            pushModuleLevels(dsp)
                        }
                    }
                    FeatureToggle("Dynamic Fletcher–Munson", "Gentle level-dependent low/high compensation.", dsp.fletcherMunsonEnabled) {
                        dsp.fletcherMunsonEnabled = it
                        dsp.pushFeatures()
                    }
                    FeatureToggle("Tube / tape warmth", "Optional soft saturation.", dsp.warmthEnabled) {
                        dsp.warmthEnabled = it
                        dsp.pushFeatures()
                    }
                    if (dsp.warmthEnabled) {
                        ModuleAmount("Warmth amount", dsp.warmthAmount, AccentCyan) {
                            dsp.warmthAmount = it
                            pushModuleLevels(dsp)
                        }
                    }
                }
            }

            CardSurface {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionTitle("MID-SIDE & SPATIAL STAGE", AccentViolet)
                    StudioSlider(
                        "M/S width (bass below 120 Hz stays mono)",
                        "${(dsp.stereoWidth * 100).toInt()}%",
                        dsp.stereoWidth,
                        0f..1.8f,
                        AccentViolet,
                    ) {
                        dsp.stereoWidth = it
                        NativeAudioEngine.setParameters(dsp.outputGainDb, dsp.stereoWidth, dsp.isBypassed)
                    }
                    FeatureToggle(
                        "ITD / ILD binaural stage",
                        "Generic crossfeed and pinna approximation; not a measured HRTF.",
                        dsp.spatializerEnabled,
                    ) {
                        dsp.spatializerEnabled = it
                        dsp.pushFeatures()
                    }
                    if (dsp.spatializerEnabled) {
                        StudioSlider(
                            "Stage depth",
                            "${(dsp.spatialDepth * 100).toInt()}%",
                            dsp.spatialDepth,
                            0f..1f,
                            AccentCyan,
                        ) {
                            dsp.spatialDepth = it
                            NativeAudioEngine.setSpatialDepth(it)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BypassPill(dsp: DspUiState) {
    CardSurface {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF08080A))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            BypassSegment(
                modifier = Modifier.weight(1f),
                title = "A  DSP",
                selected = !dsp.isBypassed,
            ) {
                dsp.isBypassed = false
                NativeAudioEngine.setParameters(dsp.outputGainDb, dsp.stereoWidth, false)
            }
            BypassSegment(
                modifier = Modifier.weight(1f),
                title = "B  RAW",
                selected = dsp.isBypassed,
            ) {
                dsp.isBypassed = true
                NativeAudioEngine.setParameters(dsp.outputGainDb, dsp.stereoWidth, true)
            }
        }
    }
}

@Composable
private fun BypassSegment(
    modifier: Modifier,
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val background by animateColorAsState(
        if (selected) AccentCyan else Color.Transparent,
        label = "ab-bypass-color",
    )
    Button(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(11.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = background,
            contentColor = if (selected) Color.Black else Color(0xFFB0B0B8),
        ),
        contentPadding = PaddingValues(vertical = 12.dp),
    ) {
        Text(title, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
    }
}

@Composable
private fun EqualizerGraph(
    bands: List<PeqBandValue>,
    selectedBand: Int,
    onSelectBand: (Int) -> Unit,
    onEditBand: (Int, Float, Float) -> Unit,
) {
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(210.dp)
            .pointerInput(Unit) {
                detectTapGestures { position ->
                    onSelectBand(nearestBandIndex(bands, position.x, size.width.toFloat()))
                }
            }
            .pointerInput(Unit) {
                var activeBand = 0
                detectDragGestures(
                    onDragStart = { position ->
                        activeBand = nearestBandIndex(bands, position.x, size.width.toFloat())
                        onSelectBand(activeBand)
                    },
                    onDrag = { change, _ ->
                        val frequency = graphXToFrequency(change.position.x, size.width.toFloat())
                        val gain = graphYToGain(change.position.y, size.height.toFloat())
                        onEditBand(activeBand, frequency, gain)
                        change.consume()
                    },
                )
            },
    ) {
        drawRect(Color(0xFF09090B))
        val gridColor = Color(0xFF25252C)
        for (gain in -12..12 step 6) {
            val y = (12f - gain) / 24f * size.height
            drawLine(gridColor, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
        }
        val markFrequencies = listOf(20f, 100f, 1000f, 10000f, 20000f)
        markFrequencies.forEach { frequency ->
            val x = graphFrequencyToX(frequency, size.width)
            drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
        }
        val response = Path()
        val samples = 192
        for (index in 0..samples) {
            val fraction = index.toFloat() / samples
            val frequency = sliderToFrequency(fraction).toDouble()
            val gain = frequencyResponseDb(bands, frequency).coerceIn(-12.0, 12.0).toFloat()
            val point = Offset(graphFrequencyToX(frequency.toFloat(), size.width), graphGainToY(gain, size.height))
            if (index == 0) response.moveTo(point.x, point.y) else response.lineTo(point.x, point.y)
        }
        drawPath(response, AccentCyan, style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round))
        bands.forEachIndexed { index, band ->
            val center = Offset(
                graphFrequencyToX(band.frequencyHz, size.width),
                graphGainToY(band.gainDb, size.height),
            )
            drawCircle(
                color = if (index == selectedBand) Color.White else AccentViolet,
                radius = if (index == selectedBand) 5.dp.toPx() else 3.dp.toPx(),
                center = center,
            )
        }
    }
}

@Composable
private fun FeatureToggle(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier.weight(1f).padding(end = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(description, color = Color(0xFF85858D), fontSize = 11.sp)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, colors = studioSwitchColors())
    }
}

@Composable
private fun ModuleAmount(
    title: String,
    value: Float,
    accent: Color,
    onValueChange: (Float) -> Unit,
) {
    StudioSlider(
        title,
        String.format(Locale.US, "%.0f%%", value * 100f),
        value,
        0f..1f,
        accent,
        onValueChange,
    )
}

@Composable
private fun StudioSlider(
    title: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    tint: Color,
    onValueChange: (Float) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, color = Color(0xFFD7D7DC), fontSize = 13.sp)
            Text(valueText, color = tint, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = tint,
                activeTrackColor = tint,
                inactiveTrackColor = Color(0xFF303036),
            ),
        )
    }
}

@Composable
private fun CardSurface(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, BorderColor),
        colors = CardDefaults.cardColors(containerColor = CardColor),
    ) {
        Column(Modifier.padding(17.dp)) { content() }
    }
}

@Composable
private fun SectionTitle(title: String, color: Color) {
    Text(
        title,
        color = color,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.sp,
    )
}

@Composable
private fun StatusDot(active: Boolean) {
    val color by animateColorAsState(
        targetValue = if (active) AccentCyan else Color(0xFF4A4A52),
        label = "route-status",
    )
    Spacer(Modifier.size(9.dp).background(color, CircleShape))
}

@Composable
private fun Spec(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, color = Color(0xFF72727A), fontSize = 9.sp, letterSpacing = 1.sp)
        Text(value, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun studioSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = Color.Black,
    checkedTrackColor = AccentCyan,
    uncheckedThumbColor = Color(0xFF92929A),
    uncheckedTrackColor = Color(0xFF28282D),
    uncheckedBorderColor = BorderColor,
)

private fun applyPreset(dsp: DspUiState, preset: StudioPreset) {
    val newBands = DefaultBands.mapIndexed { index, frequency ->
        PeqBandValue(frequency, preset.gains[index], 0.707f)
    }
    dsp.replaceBands(newBands, sendToNative = false)
    dsp.activePreset = preset.name
    dsp.stereoWidth = preset.stereoWidth
    dsp.spatialDepth = preset.spatialDepth
    dsp.subBassAmount = preset.subBassAmount
    dsp.airAmount = preset.airAmount
    dsp.autoHeadroom = preset.features and FeatureFlag.AUTO_HEADROOM != 0
    dsp.linearPhaseFir = preset.features and FeatureFlag.LINEAR_PHASE_FIR != 0
    dsp.truePeakLimiter = preset.features and FeatureFlag.TRUE_PEAK_LIMITER != 0
    dsp.subBassEnabled = preset.features and FeatureFlag.SUB_BASS != 0
    dsp.deMudEnabled = preset.features and FeatureFlag.DE_MUD != 0
    dsp.airExciterEnabled = preset.features and FeatureFlag.AIR_EXCITER != 0
    dsp.deEsserEnabled = preset.features and FeatureFlag.DE_ESSER != 0
    dsp.resonanceEnabled = preset.features and FeatureFlag.RESONANCE != 0
    dsp.transientEnabled = preset.features and FeatureFlag.TRANSIENT != 0
    dsp.upwardEnabled = preset.features and FeatureFlag.UPWARD_DETAIL != 0
    dsp.fletcherMunsonEnabled = preset.features and FeatureFlag.FLETCHER_MUNSON != 0
    dsp.warmthEnabled = preset.features and FeatureFlag.WARMTH != 0
    dsp.spatializerEnabled = preset.features and FeatureFlag.SPATIALIZER != 0
    dsp.pushAll()
}

private fun pushModuleLevels(dsp: DspUiState) {
    NativeAudioEngine.setModuleLevels(
        dsp.subBassAmount,
        dsp.deMudAmount,
        dsp.airAmount,
        dsp.deEsserAmount,
        dsp.resonanceAmount,
        dsp.transientAmount,
        dsp.upwardAmount,
        dsp.warmthAmount,
    )
}

private fun frequencyToSlider(frequency: Float): Float =
    (ln(frequency.coerceIn(20f, 20000f).toDouble() / 20.0) / ln(1000.0)).toFloat()

private fun sliderToFrequency(value: Float): Float =
    (20.0 * 1000.0.pow(value.coerceIn(0f, 1f).toDouble())).toFloat()

private fun formatFrequency(frequency: Float): String =
    if (frequency >= 1000f) {
        String.format(Locale.US, "%.2f kHz", frequency / 1000f)
    } else {
        String.format(Locale.US, "%.1f Hz", frequency)
    }

private fun nearestBandIndex(bands: List<PeqBandValue>, x: Float, width: Float): Int {
    val frequency = graphXToFrequency(x, width)
    return bands.indices.minByOrNull { index ->
        abs(ln(bands[index].frequencyHz.toDouble()) - ln(frequency.toDouble()))
    } ?: 0
}

private fun graphXToFrequency(x: Float, width: Float): Float {
    if (width <= 0f) return 20f
    return sliderToFrequency((x / width).coerceIn(0f, 1f))
}

private fun graphYToGain(y: Float, height: Float): Float {
    if (height <= 0f) return 0f
    return (12f - y / height * 24f).coerceIn(-12f, 12f)
}

private fun graphFrequencyToX(frequency: Float, width: Float): Float =
    frequencyToSlider(frequency) * width

private fun graphGainToY(gain: Float, height: Float): Float =
    (12f - gain.coerceIn(-12f, 12f)) / 24f * height

private fun frequencyResponseDb(bands: List<PeqBandValue>, frequency: Double): Double {
    val sampleRate = 48000.0
    val omega = 2.0 * Math.PI * frequency / sampleRate
    val cosine = cos(omega)
    val sine = sin(omega)
    val cosine2 = cos(2.0 * omega)
    val sine2 = sin(2.0 * omega)
    var totalDb = 0.0
    bands.forEach { band ->
        val center = 2.0 * Math.PI * band.frequencyHz / sampleRate
        val alpha = sin(center) / (2.0 * band.q.coerceIn(0.1f, 10f))
        val amplitude = 10.0.pow(band.gainDb / 40.0)
        val b0 = 1.0 + alpha * amplitude
        val b1 = -2.0 * cos(center)
        val b2 = 1.0 - alpha * amplitude
        val a0 = 1.0 + alpha / amplitude
        val a1 = -2.0 * cos(center)
        val a2 = 1.0 - alpha / amplitude
        val numeratorReal = b0 + b1 * cosine + b2 * cosine2
        val numeratorImaginary = -b1 * sine - b2 * sine2
        val denominatorReal = a0 + a1 * cosine + a2 * cosine2
        val denominatorImaginary = -a1 * sine - a2 * sine2
        totalDb += 20.0 * log10(
            sqrt(numeratorReal * numeratorReal + numeratorImaginary * numeratorImaginary) /
                sqrt(denominatorReal * denominatorReal + denominatorImaginary * denominatorImaginary),
        )
    }
    return totalDb
}
