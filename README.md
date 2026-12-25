# EncoDSP Studio

EncoDSP Studio is an offline Android playback and mastering application.

## Build

Open this project in Android Studio or run:

```sh
./gradlew assembleRelease
```

The build compiles FFmpeg 9.1 from its upstream release archive for ARM64 and
packages it as an app-private executable asset. A network connection is needed
for the first build unless the FFmpeg archive is already cached; the installed
app does not need network access.

The app targets Android 10+ (`minSdk 29`, `targetSdk 36`) and builds only for
`arm64-v8a`. The release APK is written under `app/build/outputs/apk/release/`.
When all `ENCODSP_RELEASE_*` signing variables are set, the build uses that
keystore; otherwise it uses the Android debug key to produce an installable
release APK.

## Part 1A foundation

- Compose Material 3 AMOLED dashboard with no network permission.
- A user-started media-playback foreground service attempts the global
  `DynamicsProcessing` mix session and can attach effects to a registered
  app-owned playback session when the global session is unavailable.
  Android/ColorOS restricts access to other apps' playback session IDs for
  ordinary apps. The current SAF/Oboe playback UI does not register its
  session with this service, so its own audio is processed by the native DSP
  path instead.
- Oboe 1.11.2 JNI output path with planar, double-precision DSP processing,
  ARM64 NEON helpers, TPDF output dither, relaxed atomic controls, and a
  lock-free PCM producer/consumer ring for local file playback.
- CI builds and uploads the ARM64 release APK.

## Part 1B DSP

- Three LR4 crossover regions (120 Hz / 4 kHz), 16 atomic parametric EQ
  bands, and an optional 2048-tap partitioned-FFT linear-phase EQ.
- Automatic positive-EQ headroom, a 4× interpolated true-peak limiter with
  eight-frame lookahead (−0.3 dBFS ceiling), 10 ms DSP/raw crossfade, and
  short-term RMS A/B matching.
- Optional band-limited sub harmonics, de-mud, treble exciter, de-esser,
  resonance suppression, transient/detail shaping, loudness compensation,
  saturation, M/S width, and a generic ITD/ILD/pinna approximation.
- Interactive EQ response graph, band controls, AutoEq CSV/txt curve/filter
  import, feature switches, and five presets.

## Part 2 local studio

- SAF-selected local FLAC, WAV, MP3, and M4A files are decoded by Android's
  `MediaExtractor`/`MediaCodec`, converted to stereo float PCM, and queued in a lock-free
  single-producer/single-consumer ring. The Oboe callback resamples to its
  output rate and runs the existing 64-bit DSP processor. Playback includes
  Play/Pause and seek controls. Decoder support depends on the Android device;
  mono/stereo PCM decoder output is accepted.
- Local WAV impulse responses can be loaded and mixed through the native
  partitioned convolver.
- ONNX stem separation is an offline render for compatible local float32
  four-stem models, not real-time Demucs inference. Model compatibility and
  inference time depend on the model and device.
- FFmpeg 9.1 is built for ARM64 without network support and provides local
  EBU R128 analysis/normalization and FLAC, WAV, or M4A mastering exports.
- The dashboard includes spectrum, phase, peak, and approximate RMS-derived
  loudness displays. The live loudness estimate is not a full BS.1770 meter.
- A Quick Settings tile, audio-route monitoring, battery-optimization helper,
  and double-EQ reminder support playback lifecycle and device setup.

The Android system-mix effect remains platform-managed and may be denied by
the device. The current SAF playback UI uses the native Oboe path; the
Media3 `MediaSessionService` remains a separate ExoPlayer path and is not
started by those controls. The spatial stage is a generic approximation, not
a measured Enco-specific HRTF. `MediaSessionService` is not a
`LifecycleService` subclass.