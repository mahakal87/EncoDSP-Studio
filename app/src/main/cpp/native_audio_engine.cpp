#include <jni.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <memory>
#include <mutex>
#include <thread>
#include <utility>

#include <android/log.h>
#include <oboe/Oboe.h>
#include "dsp_processor.h"

namespace {

constexpr char kLogTag[] = "EncoDSP-Native";
constexpr int32_t kRequestedSampleRate = 48000;
constexpr int32_t kMaxCallbackFrames = 2048;
constexpr uint64_t kPcmRingCapacityFrames = 1U << 18U;
constexpr uint64_t kPcmRingMask = kPcmRingCapacityFrames - 1U;
static_assert(std::atomic<uint64_t>::is_always_lock_free);
static_assert(std::atomic<uint32_t>::is_always_lock_free);
static_assert((kPcmRingCapacityFrames & kPcmRingMask) == 0U);

encodsp::RealtimeParameters gParameters;
std::mutex gEngineMutex;
std::unique_ptr<class NativeAudioEngine> gEngine;
int32_t gRequestedOutputDeviceId = 0;
std::mutex gPlaybackProcessorMutex;
std::unique_ptr<encodsp::DspProcessor> gPlaybackProcessorOwner;
std::atomic<encodsp::DspProcessor*> gPlaybackProcessor{nullptr};
std::atomic<uint32_t> gDspReaders{0};
std::mutex gImpulseResponseMutex;
std::unique_ptr<encodsp::ImpulseResponseData> gImpulseResponseOwner;

class DspReadGuard final {
public:
    DspReadGuard() {
        gDspReaders.fetch_add(1, std::memory_order_seq_cst);
    }

    ~DspReadGuard() {
        gDspReaders.fetch_sub(1, std::memory_order_seq_cst);
    }

    DspReadGuard(const DspReadGuard&) = delete;
    DspReadGuard& operator=(const DspReadGuard&) = delete;
};

void waitForDspReaders() {
    while (gDspReaders.load(std::memory_order_seq_cst) != 0) {
        std::this_thread::yield();
    }
}

void setDenormalsAreZero() {
#if defined(__aarch64__)
    uint64_t fpcr = 0;
    asm volatile("mrs %0, fpcr" : "=r"(fpcr));
    fpcr |= (1ULL << 24U) | (1ULL << 25U);
    asm volatile("msr fpcr, %0" : : "r"(fpcr));
#endif
}

class NativeAudioEngine final : public oboe::AudioStreamCallback {
public:
    bool start() {
        if (mStream) return true;

        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(2)
            ->setSampleRate(kRequestedSampleRate)
            ->setSessionId(oboe::SessionId::Allocate)
            ->setCallback(this);
        if (mRequestedDeviceId > 0) {
            builder.setDeviceId(mRequestedDeviceId);
        }

        oboe::Result openResult = builder.openStream(mStream);
        if (openResult != oboe::Result::OK && mRequestedDeviceId > 0) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag,
                                "Could not open requested output device %d; retrying default",
                                mRequestedDeviceId);
            mRequestedDeviceId = 0;
            builder.setDeviceId(0);
            openResult = builder.openStream(mStream);
        }
        if (openResult != oboe::Result::OK) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag, "openStream failed: %s",
                                oboe::convertToText(openResult));
            return false;
        }

        __android_log_print(ANDROID_LOG_INFO, kLogTag, "Opened device %d at %d Hz",
                            mStream->getDeviceId(), mStream->getSampleRate());
        const oboe::Result hintResult =
            mStream->notifyWorkloadIncrease(true, false, "EncoDSP low-latency DSP");
        if (hintResult != oboe::Result::OK &&
            hintResult != oboe::Result::ErrorUnavailable &&
            hintResult != oboe::Result::ErrorUnimplemented) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag, "ADPF workload hint: %s",
                                oboe::convertToText(hintResult));
        }

        const oboe::Result startResult = mStream->requestStart();
        if (startResult != oboe::Result::OK) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag, "requestStart failed: %s",
                                oboe::convertToText(startResult));
            mStream->close();
            mStream.reset();
            return false;
        }
        return true;
    }

    void stop() {
        if (!mStream) return;
        mStream->requestStop();
        mStream->close();
        mStream.reset();
    }

    int32_t sessionId() const {
        return mStream ? static_cast<int32_t>(mStream->getSessionId()) : 0;
    }

    int32_t setOutputDevice(int32_t deviceId) {
        if (mRequestedDeviceId == deviceId) return sessionId();
        if (!mStream) {
            mRequestedDeviceId = deviceId;
            return 0;
        }
        stop();
        mRequestedDeviceId = deviceId;
        return start() ? sessionId() : 0;
    }

    void setPcmInputSampleRate(int32_t sampleRate) {
        if (sampleRate >= 8000 && sampleRate <= 192000) {
            mPcmInputSampleRate.store(sampleRate, std::memory_order_relaxed);
        }
    }

    int32_t enqueuePcm(const float* samples, int32_t frameCount) {
        if (samples == nullptr || frameCount <= 0 ||
            static_cast<uint64_t>(frameCount) > kPcmRingCapacityFrames) {
            return 0;
        }
        const uint64_t writeFrame = mPcmWriteFrame.load(std::memory_order_relaxed);
        const uint64_t readFrame = mPcmReadFrame.load(std::memory_order_acquire);
        const uint64_t bufferedFrames = writeFrame - readFrame;
        if (bufferedFrames > kPcmRingCapacityFrames ||
            static_cast<uint64_t>(frameCount) > kPcmRingCapacityFrames - bufferedFrames) {
            return 0;
        }
        for (int32_t frame = 0; frame < frameCount; ++frame) {
            const uint64_t ringFrame =
                (writeFrame + static_cast<uint64_t>(frame)) & kPcmRingMask;
            mPcmRing[ringFrame * 2U] = samples[frame * 2];
            mPcmRing[ringFrame * 2U + 1U] = samples[frame * 2 + 1];
        }
        mPcmWriteFrame.store(
            writeFrame + static_cast<uint64_t>(frameCount),
            std::memory_order_release);
        return frameCount;
    }

    void setPcmPlaybackEnabled(bool enabled) {
        mPcmPlaybackEnabled.store(enabled, std::memory_order_release);
    }

    void setPcmEndOfStream() {
        mPcmEndOfStream.store(true, std::memory_order_release);
    }

    uint64_t pcmFramesConsumed() const {
        return mPcmFramesConsumed.load(std::memory_order_acquire);
    }

    bool isPcmDrained() const {
        return mPcmEndOfStream.load(std::memory_order_acquire) &&
            mPcmReadFrame.load(std::memory_order_acquire) >=
                mPcmWriteFrame.load(std::memory_order_acquire);
    }

    uint64_t stopPcmPlayback() {
        setPcmPlaybackEnabled(false);
        stop();
        return pcmFramesConsumed();
    }

    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* stream,
        void* audioData,
        int32_t numFrames) override {
        setDenormalsAreZero();
        auto* output = static_cast<float*>(audioData);

        alignas(32) double inputLeft[kMaxCallbackFrames]{};
        alignas(32) double inputRight[kMaxCallbackFrames]{};
        alignas(32) double outputLeft[kMaxCallbackFrames]{};
        alignas(32) double outputRight[kMaxCallbackFrames]{};

        if (!mPcmPlaybackEnabled.load(std::memory_order_acquire)) {
            std::fill_n(output, static_cast<size_t>(numFrames) * 2U, 0.0F);
            return oboe::DataCallbackResult::Continue;
        }

        const double resampleRatio =
            static_cast<double>(mPcmInputSampleRate.load(std::memory_order_relaxed)) /
            static_cast<double>(stream->getSampleRate());
        for (int32_t offset = 0; offset < numFrames; offset += kMaxCallbackFrames) {
            const int32_t frames = std::min(kMaxCallbackFrames, numFrames - offset);
            std::fill_n(inputLeft, frames, 0.0);
            std::fill_n(inputRight, frames, 0.0);
            uint64_t readFrame = mPcmReadFrame.load(std::memory_order_relaxed);
            const uint64_t writeFrame = mPcmWriteFrame.load(std::memory_order_acquire);
            const bool endOfStream = mPcmEndOfStream.load(std::memory_order_acquire);
            uint64_t consumedFrames = 0;
            for (int32_t frame = 0; frame < frames; ++frame) {
                const uint64_t sourceFrame =
                    readFrame + static_cast<uint64_t>(mPcmResamplePosition);
                if (sourceFrame >= writeFrame ||
                    (sourceFrame + 1U >= writeFrame && !endOfStream)) {
                    break;
                }
                const uint64_t firstIndex = (sourceFrame & kPcmRingMask) * 2U;
                const uint64_t secondFrame = sourceFrame + 1U < writeFrame
                    ? sourceFrame + 1U
                    : sourceFrame;
                const uint64_t secondIndex = (secondFrame & kPcmRingMask) * 2U;
                const double fraction =
                    mPcmResamplePosition -
                    static_cast<double>(static_cast<uint64_t>(mPcmResamplePosition));
                inputLeft[frame] = static_cast<double>(
                    mPcmRing[firstIndex] +
                    (mPcmRing[secondIndex] - mPcmRing[firstIndex]) * fraction);
                inputRight[frame] = static_cast<double>(
                    mPcmRing[firstIndex + 1U] +
                    (mPcmRing[secondIndex + 1U] - mPcmRing[firstIndex + 1U]) * fraction);

                mPcmResamplePosition += resampleRatio;
                const uint64_t advance =
                    static_cast<uint64_t>(mPcmResamplePosition);
                if (advance > 0) {
                    const uint64_t availableFrames = writeFrame - readFrame;
                    const uint64_t consumed = std::min(advance, availableFrames);
                    readFrame += consumed;
                    consumedFrames += consumed;
                    mPcmResamplePosition -= static_cast<double>(consumed);
                    if (consumed < advance) mPcmResamplePosition = 0.0;
                }
            }
            mPcmReadFrame.store(readFrame, std::memory_order_release);
            mPcmFramesConsumed.fetch_add(consumedFrames, std::memory_order_relaxed);
            {
                DspReadGuard readerGuard;
                mProcessor.process(
                    inputLeft,
                    inputRight,
                    outputLeft,
                    outputRight,
                    frames,
                    gParameters);
            }
            for (int32_t frame = 0; frame < frames; ++frame) {
                output[(offset + frame) * 2] = static_cast<float>(outputLeft[frame]);
                output[(offset + frame) * 2 + 1] = static_cast<float>(outputRight[frame]);
            }
        }
        return oboe::DataCallbackResult::Continue;
    }

private:
    std::shared_ptr<oboe::AudioStream> mStream;
    int32_t mRequestedDeviceId = 0;
    encodsp::DspProcessor mProcessor{kRequestedSampleRate, gParameters};
    std::vector<float> mPcmRing =
        std::vector<float>(kPcmRingCapacityFrames * 2U, 0.0F);
    std::atomic<uint64_t> mPcmWriteFrame{0};
    std::atomic<uint64_t> mPcmReadFrame{0};
    std::atomic<uint64_t> mPcmFramesConsumed{0};
    std::atomic<int32_t> mPcmInputSampleRate{kRequestedSampleRate};
    std::atomic<bool> mPcmPlaybackEnabled{false};
    std::atomic<bool> mPcmEndOfStream{false};
    double mPcmResamplePosition = 0.0;
};

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_start(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (!gEngine) gEngine = std::make_unique<NativeAudioEngine>();
    gEngine->setOutputDevice(gRequestedOutputDeviceId);
    if (!gEngine->start()) {
        gEngine.reset();
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_stop(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (gEngine) {
        gEngine->stop();
        gEngine.reset();
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_sessionId(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    return gEngine ? gEngine->sessionId() : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_setOutputDevice(
    JNIEnv*,
    jobject,
    jint deviceId) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    gRequestedOutputDeviceId = deviceId;
    return gEngine ? gEngine->setOutputDevice(deviceId) : 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_setPcmInputSampleRate(
    JNIEnv*,
    jobject,
    jint sampleRate) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (gEngine) gEngine->setPcmInputSampleRate(sampleRate);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_enqueuePcm(
    JNIEnv* env,
    jobject,
    jobject pcmBuffer,
    jint frameCount) {
    if (pcmBuffer == nullptr || frameCount <= 0) return 0;
    auto* samples = static_cast<const float*>(env->GetDirectBufferAddress(pcmBuffer));
    const jlong requiredBytes = static_cast<jlong>(frameCount) * 2 * sizeof(float);
    if (samples == nullptr || env->GetDirectBufferCapacity(pcmBuffer) < requiredBytes) {
        return 0;
    }
    std::lock_guard<std::mutex> lock(gEngineMutex);
    return gEngine ? gEngine->enqueuePcm(samples, frameCount) : 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_setPcmPlaybackEnabled(
    JNIEnv*,
    jobject,
    jboolean enabled) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (gEngine) gEngine->setPcmPlaybackEnabled(enabled == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_setPcmEndOfStream(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (gEngine) gEngine->setPcmEndOfStream();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_pcmFramesConsumed(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    return gEngine ? static_cast<jlong>(gEngine->pcmFramesConsumed()) : 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_isPcmDrained(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    return gEngine && gEngine->isPcmDrained() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_stopPcmPlayback(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (!gEngine) return 0;
    const uint64_t consumedFrames = gEngine->stopPcmPlayback();
    gEngine.reset();
    return static_cast<jlong>(consumedFrames);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_setParameters(
    JNIEnv*,
    jobject,
    jfloat outputGainDb,
    jfloat stereoWidth,
    jboolean bypass) {
    gParameters.outputGainDb.store(outputGainDb, std::memory_order_relaxed);
    gParameters.stereoWidth.store(stereoWidth, std::memory_order_relaxed);
    gParameters.isBypassed.store(bypass == JNI_TRUE, std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_setFeatureFlags(JNIEnv*, jobject, jint flags) {
    gParameters.features.store(static_cast<uint32_t>(flags), std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_setModuleLevels(
    JNIEnv*,
    jobject,
    jfloat subBass,
    jfloat deMud,
    jfloat air,
    jfloat deEsser,
    jfloat resonance,
    jfloat transient,
    jfloat upward,
    jfloat warmth) {
    gParameters.subBassAmount.store(subBass, std::memory_order_relaxed);
    gParameters.deMudAmount.store(deMud, std::memory_order_relaxed);
    gParameters.airAmount.store(air, std::memory_order_relaxed);
    gParameters.deEsserAmount.store(deEsser, std::memory_order_relaxed);
    gParameters.resonanceAmount.store(resonance, std::memory_order_relaxed);
    gParameters.transientAmount.store(transient, std::memory_order_relaxed);
    gParameters.upwardAmount.store(upward, std::memory_order_relaxed);
    gParameters.warmthAmount.store(warmth, std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_setSpatialDepth(
    JNIEnv*,
    jobject,
    jfloat depth) {
    gParameters.spatialDepth.store(depth, std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_setDspEnabled(
    JNIEnv*,
    jobject,
    jboolean enabled) {
    gParameters.dspEnabled.store(enabled == JNI_TRUE, std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_setEncoRouteActive(
    JNIEnv*,
    jobject,
    jboolean active) {
    gParameters.deviceRouteBypass.store(active != JNI_TRUE, std::memory_order_relaxed);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_preparePlayback(
    JNIEnv*,
    jobject,
    jint sampleRate) {
    if (sampleRate < 8000 || sampleRate > 192000) return JNI_FALSE;
    auto processor = std::make_unique<encodsp::DspProcessor>(sampleRate, gParameters);
    std::unique_ptr<encodsp::DspProcessor> previousProcessor;
    {
        std::lock_guard<std::mutex> lock(gPlaybackProcessorMutex);
        previousProcessor = std::move(gPlaybackProcessorOwner);
        gPlaybackProcessorOwner = std::move(processor);
        gPlaybackProcessor.store(gPlaybackProcessorOwner.get(), std::memory_order_seq_cst);
    }
    waitForDspReaders();
    previousProcessor.reset();
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_processPlaybackBuffer(
    JNIEnv* env,
    jobject,
    jobject inputBuffer,
    jobject outputBuffer,
    jint frameCount,
    jint encoding) {
    constexpr jint kPcm16Bit = 2;
    constexpr jint kPcmFloat = 4;
    if (frameCount < 0 || (encoding != kPcm16Bit && encoding != kPcmFloat)) {
        return JNI_FALSE;
    }
    DspReadGuard readerGuard;
    auto* processor = gPlaybackProcessor.load(std::memory_order_seq_cst);
    auto* input = static_cast<uint8_t*>(env->GetDirectBufferAddress(inputBuffer));
    auto* output = static_cast<uint8_t*>(env->GetDirectBufferAddress(outputBuffer));
    const jlong bytesPerSample = encoding == kPcmFloat ? sizeof(float) : sizeof(int16_t);
    const jlong requiredBytes = static_cast<jlong>(frameCount) * 2 * bytesPerSample;
    if (processor == nullptr || input == nullptr || output == nullptr ||
        env->GetDirectBufferCapacity(inputBuffer) < requiredBytes ||
        env->GetDirectBufferCapacity(outputBuffer) < requiredBytes) {
        return JNI_FALSE;
    }

    constexpr int32_t kBlockFrames = 2048;
    alignas(32) std::array<double, kBlockFrames> inputLeft{};
    alignas(32) std::array<double, kBlockFrames> inputRight{};
    alignas(32) std::array<double, kBlockFrames> outputLeft{};
    alignas(32) std::array<double, kBlockFrames> outputRight{};
    const int32_t sampleStride = static_cast<int32_t>(2 * bytesPerSample);
    for (int32_t offset = 0; offset < frameCount; offset += kBlockFrames) {
        const int32_t frames = std::min(kBlockFrames, frameCount - offset);
        for (int32_t frame = 0; frame < frames; ++frame) {
            const int32_t sampleOffset = (offset + frame) * sampleStride;
            if (encoding == kPcmFloat) {
                inputLeft[frame] = static_cast<const float*>(static_cast<void*>(input + sampleOffset))[0];
                inputRight[frame] =
                    static_cast<const float*>(static_cast<void*>(input + sampleOffset))[1];
            } else {
                const auto* samples = reinterpret_cast<const int16_t*>(input + sampleOffset);
                inputLeft[frame] = static_cast<double>(samples[0]) / 32768.0;
                inputRight[frame] = static_cast<double>(samples[1]) / 32768.0;
            }
        }
        processor->process(
            inputLeft.data(),
            inputRight.data(),
            outputLeft.data(),
            outputRight.data(),
            frames,
            gParameters);
        for (int32_t frame = 0; frame < frames; ++frame) {
            const int32_t sampleOffset = (offset + frame) * sampleStride;
            if (encoding == kPcmFloat) {
                auto* samples = reinterpret_cast<float*>(output + sampleOffset);
                samples[0] = static_cast<float>(outputLeft[frame]);
                samples[1] = static_cast<float>(outputRight[frame]);
            } else {
                auto* samples = reinterpret_cast<int16_t*>(output + sampleOffset);
                samples[0] = static_cast<int16_t>(
                    std::lrint(std::clamp(outputLeft[frame], -1.0, 1.0) * 32767.0));
                samples[1] = static_cast<int16_t>(
                    std::lrint(std::clamp(outputRight[frame], -1.0, 1.0) * 32767.0));
            }
        }
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_loadImpulseResponse(
    JNIEnv* env,
    jobject,
    jfloatArray left,
    jfloatArray right) {
    if (left == nullptr || right == nullptr) return JNI_FALSE;
    const jsize frameCount = env->GetArrayLength(left);
    if (frameCount <= 0 || frameCount > encodsp::kMaxImpulseResponseFrames ||
        env->GetArrayLength(right) != frameCount) {
        return JNI_FALSE;
    }
    std::array<jfloat, encodsp::kMaxImpulseResponseFrames> leftSamples{};
    std::array<jfloat, encodsp::kMaxImpulseResponseFrames> rightSamples{};
    env->GetFloatArrayRegion(left, 0, frameCount, leftSamples.data());
    env->GetFloatArrayRegion(right, 0, frameCount, rightSamples.data());
    if (env->ExceptionCheck()) return JNI_FALSE;
    auto impulse = encodsp::buildImpulseResponse(
        leftSamples.data(),
        rightSamples.data(),
        frameCount);
    std::unique_ptr<encodsp::ImpulseResponseData> previousImpulse;
    {
        std::lock_guard<std::mutex> lock(gImpulseResponseMutex);
        previousImpulse = std::move(gImpulseResponseOwner);
        gImpulseResponseOwner = std::move(impulse);
        gParameters.impulseResponse.store(
            gImpulseResponseOwner.get(),
            std::memory_order_seq_cst);
        gParameters.impulseRevision.fetch_add(1, std::memory_order_seq_cst);
    }
    waitForDspReaders();
    previousImpulse.reset();
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_clearImpulseResponse(JNIEnv*, jobject) {
    std::unique_ptr<encodsp::ImpulseResponseData> previousImpulse;
    {
        std::lock_guard<std::mutex> lock(gImpulseResponseMutex);
        previousImpulse = std::move(gImpulseResponseOwner);
        gParameters.impulseResponse.store(nullptr, std::memory_order_seq_cst);
        gParameters.impulseRevision.fetch_add(1, std::memory_order_seq_cst);
    }
    waitForDspReaders();
    previousImpulse.reset();
}

extern "C" JNIEXPORT void JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_setImpulseWet(
    JNIEnv*,
    jobject,
    jfloat wet) {
    gParameters.impulseWet.store(
        std::clamp(static_cast<double>(wet), 0.0, 1.0),
        std::memory_order_relaxed);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_setBand(
    JNIEnv*,
    jobject,
    jint index,
    jfloat frequency,
    jfloat gainDb,
    jfloat q) {
    if (index < 0 || index >= encodsp::kPeqBandCount) return JNI_FALSE;
    auto& band = gParameters.bands[static_cast<size_t>(index)];
    band.frequencyHz.store(std::clamp(static_cast<double>(frequency), 20.0, 20000.0),
                           std::memory_order_relaxed);
    band.gainDb.store(std::clamp(static_cast<double>(gainDb), -12.0, 12.0),
                      std::memory_order_relaxed);
    band.q.store(std::clamp(static_cast<double>(q), 0.1, 10.0),
                 std::memory_order_relaxed);
    gParameters.eqRevision.fetch_add(1, std::memory_order_release);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_mahakal87_encodsp_NativeAudioEngine_setBands(
    JNIEnv* env,
    jobject,
    jfloatArray frequencies,
    jfloatArray gains,
    jfloatArray qs) {
    if (frequencies == nullptr || gains == nullptr || qs == nullptr ||
        env->GetArrayLength(frequencies) != encodsp::kPeqBandCount ||
        env->GetArrayLength(gains) != encodsp::kPeqBandCount ||
        env->GetArrayLength(qs) != encodsp::kPeqBandCount) {
        return JNI_FALSE;
    }
    std::array<jfloat, encodsp::kPeqBandCount> frequencyValues{};
    std::array<jfloat, encodsp::kPeqBandCount> gainValues{};
    std::array<jfloat, encodsp::kPeqBandCount> qValues{};
    env->GetFloatArrayRegion(frequencies, 0, encodsp::kPeqBandCount, frequencyValues.data());
    env->GetFloatArrayRegion(gains, 0, encodsp::kPeqBandCount, gainValues.data());
    env->GetFloatArrayRegion(qs, 0, encodsp::kPeqBandCount, qValues.data());
    if (env->ExceptionCheck()) return JNI_FALSE;
    for (int index = 0; index < encodsp::kPeqBandCount; ++index) {
        auto& band = gParameters.bands[index];
        band.frequencyHz.store(
            std::clamp(static_cast<double>(frequencyValues[index]), 20.0, 20000.0),
            std::memory_order_relaxed);
        band.gainDb.store(
            std::clamp(static_cast<double>(gainValues[index]), -12.0, 12.0),
            std::memory_order_relaxed);
        band.q.store(
            std::clamp(static_cast<double>(qValues[index]), 0.1, 10.0),
            std::memory_order_relaxed);
    }
    gParameters.eqRevision.fetch_add(1, std::memory_order_release);
    return JNI_TRUE;
}
