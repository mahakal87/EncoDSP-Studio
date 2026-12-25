#include "dsp_processor.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <memory>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <thread>
#include <unistd.h>
#include <utility>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace encodsp {
namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kSqrtHalf = 0.70710678118654752440;
constexpr double kLimiterCeiling = 0.9660508789898133;
constexpr double kDitherScale = 1.0 / 16777216.0;
constexpr int kFirLatencyFrames = kFirBlockSize + kFirSize / 2;
static_assert(std::atomic<double>::is_always_lock_free);

enum class FilterType {
    LowPass,
    HighPass,
    BandPass,
    Peaking,
    Notch,
};

DspProcessor::BiquadCoefficients designBiquad(
    FilterType type,
    double sampleRate,
    double frequency,
    double q,
    double gainDb = 0.0) {
    const double safeFrequency = std::clamp(frequency, 10.0, sampleRate * 0.48);
    const double safeQ = std::clamp(q, 0.1, 10.0);
    const double omega = 2.0 * kPi * safeFrequency / sampleRate;
    const double cosine = std::cos(omega);
    const double alpha = std::sin(omega) / (2.0 * safeQ);
    double b0 = 0.0;
    double b1 = 0.0;
    double b2 = 0.0;
    double a0 = 1.0;
    double a1 = 0.0;
    double a2 = 0.0;

    switch (type) {
        case FilterType::LowPass:
            b0 = (1.0 - cosine) * 0.5;
            b1 = 1.0 - cosine;
            b2 = b0;
            a0 = 1.0 + alpha;
            a1 = -2.0 * cosine;
            a2 = 1.0 - alpha;
            break;
        case FilterType::HighPass:
            b0 = (1.0 + cosine) * 0.5;
            b1 = -(1.0 + cosine);
            b2 = b0;
            a0 = 1.0 + alpha;
            a1 = -2.0 * cosine;
            a2 = 1.0 - alpha;
            break;
        case FilterType::BandPass:
            b0 = alpha;
            b1 = 0.0;
            b2 = -alpha;
            a0 = 1.0 + alpha;
            a1 = -2.0 * cosine;
            a2 = 1.0 - alpha;
            break;
        case FilterType::Peaking: {
            const double amplitude = std::pow(10.0, gainDb / 40.0);
            b0 = 1.0 + alpha * amplitude;
            b1 = -2.0 * cosine;
            b2 = 1.0 - alpha * amplitude;
            a0 = 1.0 + alpha / amplitude;
            a1 = -2.0 * cosine;
            a2 = 1.0 - alpha / amplitude;
            break;
        }
        case FilterType::Notch:
            b0 = 1.0;
            b1 = -2.0 * cosine;
            b2 = 1.0;
            a0 = 1.0 + alpha;
            a1 = -2.0 * cosine;
            a2 = 1.0 - alpha;
            break;
    }

    return {
        b0 / a0,
        b1 / a0,
        b2 / a0,
        a1 / a0,
        a2 / a0,
    };
}

double followEnvelope(double envelope, double sample, double attack, double release) {
    const double magnitude = std::abs(sample);
    return envelope + (magnitude - envelope) * (magnitude > envelope ? attack : release);
}

template <size_t Size>
void fft(
    std::array<DspProcessor::Complex, Size>& values,
    const std::array<DspProcessor::Complex, Size / 2>& twiddle,
    bool inverse) {
    for (size_t index = 1, reversed = 0; index < Size; ++index) {
        size_t bit = Size >> 1U;
        for (; (reversed & bit) != 0; bit >>= 1U) reversed ^= bit;
        reversed ^= bit;
        if (index < reversed) std::swap(values[index], values[reversed]);
    }

    for (size_t length = 2; length <= Size; length <<= 1U) {
        const size_t half = length >> 1U;
        const size_t stride = Size / length;
        for (size_t start = 0; start < Size; start += length) {
            for (size_t index = 0; index < half; ++index) {
                const auto factor = twiddle[index * stride];
                const double factorImaginary = inverse ? -factor.imaginary : factor.imaginary;
                const auto even = values[start + index];
                const auto odd = values[start + index + half];
                const double oddReal =
                    odd.real * factor.real - odd.imaginary * factorImaginary;
                const double oddImaginary =
                    odd.real * factorImaginary + odd.imaginary * factor.real;
                values[start + index] = {even.real + oddReal, even.imaginary + oddImaginary};
                values[start + index + half] = {
                    even.real - oddReal,
                    even.imaginary - oddImaginary,
                };
            }
        }
    }

    if (inverse) {
        constexpr double scale = 1.0 / static_cast<double>(Size);
        for (auto& value : values) {
            value.real *= scale;
            value.imaginary *= scale;
        }
    }
}

void applyMidSideWidth(
    const double* inputLeft,
    const double* inputRight,
    double* outputLeft,
    double* outputRight,
    int32_t frameCount,
    double width) {
    int32_t frame = 0;
#if defined(__aarch64__)
    const float64x2_t widthVector = vdupq_n_f64(width);
    for (; frame + 1 < frameCount; frame += 2) {
        const float64x2_t left = vld1q_f64(inputLeft + frame);
        const float64x2_t right = vld1q_f64(inputRight + frame);
        const float64x2_t mid = vmulq_n_f64(vaddq_f64(left, right), 0.5);
        const float64x2_t side = vmulq_f64(vmulq_n_f64(vsubq_f64(left, right), 0.5), widthVector);
        vst1q_f64(outputLeft + frame, vaddq_f64(mid, side));
        vst1q_f64(outputRight + frame, vsubq_f64(mid, side));
    }
#endif
    for (; frame < frameCount; ++frame) {
        const double mid = (inputLeft[frame] + inputRight[frame]) * 0.5;
        const double side = (inputLeft[frame] - inputRight[frame]) * 0.5 * width;
        outputLeft[frame] = mid + side;
        outputRight[frame] = mid - side;
    }
}

}  // namespace

std::unique_ptr<ImpulseResponseData> buildImpulseResponse(
    const float* inputLeft,
    const float* inputRight,
    int32_t frameCount) {
    auto impulse = std::make_unique<ImpulseResponseData>();
    impulse->partitionCount = std::min(
        (frameCount + kFirBlockSize - 1) / kFirBlockSize,
        kImpulseResponsePartitionCount);
    std::array<DspComplex, kFirFftSize / 2> twiddle{};
    for (int index = 0; index < kFirFftSize / 2; ++index) {
        const double angle = 2.0 * kPi * index / kFirFftSize;
        twiddle[index] = {std::cos(angle), -std::sin(angle)};
    }
    const std::array<const float*, 2> inputChannels{inputLeft, inputRight};
    for (int channel = 0; channel < 2; ++channel) {
        for (int partition = 0; partition < impulse->partitionCount; ++partition) {
            std::array<DspComplex, kFirFftSize> spectrum{};
            const int firstFrame = partition * kFirBlockSize;
            const int partitionFrames = std::min(kFirBlockSize, frameCount - firstFrame);
            for (int frame = 0; frame < partitionFrames; ++frame) {
                spectrum[frame].real = inputChannels[channel][firstFrame + frame];
            }
            fft(spectrum, twiddle, false);
            impulse->filters[channel][partition] = spectrum;
        }
    }
    return impulse;
}

RealtimeParameters::RealtimeParameters() {
    for (int index = 0; index < kPeqBandCount; ++index) {
        bands[index].frequencyHz.store(kDefaultFrequencies[index], std::memory_order_relaxed);
        bands[index].gainDb.store(0.0, std::memory_order_relaxed);
        bands[index].q.store(0.707, std::memory_order_relaxed);
    }
}

void buildEqSnapshot(
    EqSnapshot& snapshot,
    const RealtimeParameters& parameters,
    double sampleRate,
    uint32_t revision,
    uint64_t generation,
    bool buildFir) {
    snapshot.maxPositiveGainDb = 0.0;
    for (int band = 0; band < kPeqBandCount; ++band) {
        const double frequency = parameters.bands[band].frequencyHz.load(std::memory_order_relaxed);
        const double gain = parameters.bands[band].gainDb.load(std::memory_order_relaxed);
        const double q = parameters.bands[band].q.load(std::memory_order_relaxed);
        snapshot.bandGainsDb[band] = gain;
        snapshot.maxPositiveGainDb = std::max(snapshot.maxPositiveGainDb, gain);
        snapshot.peqCoefficients[band] = designBiquad(
            FilterType::Peaking,
            sampleRate,
            frequency,
            q,
            gain);
    }
    snapshot.revision = revision;
    snapshot.generation = generation;

    if (!buildFir) return;

    static const std::array<DspComplex, kFirSize / 2> firTwiddle = [] {
        std::array<DspComplex, kFirSize / 2> twiddle{};
        for (int index = 0; index < kFirSize / 2; ++index) {
            const double angle = 2.0 * kPi * index / kFirSize;
            twiddle[index] = {std::cos(angle), -std::sin(angle)};
        }
        return twiddle;
    }();
    static const std::array<DspComplex, kFirFftSize / 2> partitionTwiddle = [] {
        std::array<DspComplex, kFirFftSize / 2> twiddle{};
        for (int index = 0; index < kFirFftSize / 2; ++index) {
            const double angle = 2.0 * kPi * index / kFirFftSize;
            twiddle[index] = {std::cos(angle), -std::sin(angle)};
        }
        return twiddle;
    }();

    std::array<DspComplex, kFirSize> spectrum{};
    for (int bin = 0; bin <= kFirSize / 2; ++bin) {
        const double omega = 2.0 * kPi * bin / kFirSize;
        const double cosine = std::cos(omega);
        const double sine = std::sin(omega);
        const double cosine2 = 2.0 * cosine * cosine - 1.0;
        const double sine2 = 2.0 * sine * cosine;
        double magnitude = 1.0;
        for (const auto& coefficients : snapshot.peqCoefficients) {
            const double numeratorReal =
                coefficients.b0 + coefficients.b1 * cosine + coefficients.b2 * cosine2;
            const double numeratorImaginary =
                -coefficients.b1 * sine - coefficients.b2 * sine2;
            const double denominatorReal =
                1.0 + coefficients.a1 * cosine + coefficients.a2 * cosine2;
            const double denominatorImaginary =
                -coefficients.a1 * sine - coefficients.a2 * sine2;
            const double denominator = std::hypot(denominatorReal, denominatorImaginary);
            if (denominator > 1.0e-12) {
                magnitude *= std::hypot(numeratorReal, numeratorImaginary) / denominator;
            }
        }
        spectrum[bin].real = magnitude;
        if (bin > 0 && bin < kFirSize / 2) {
            spectrum[kFirSize - bin].real = magnitude;
        }
    }

    fft(spectrum, firTwiddle, true);
    for (int tap = 0; tap < kFirSize; ++tap) {
        const int centeredTap = (tap + kFirSize / 2) % kFirSize;
        const double window = 0.42 -
            0.5 * std::cos(2.0 * kPi * tap / (kFirSize - 1)) +
            0.08 * std::cos(4.0 * kPi * tap / (kFirSize - 1));
        const double coefficient = spectrum[centeredTap].real * window;
        const int partition = tap / kFirBlockSize;
        const int partitionTap = tap % kFirBlockSize;
        snapshot.firCoefficients[partition][partitionTap] = {coefficient, 0.0};
    }
    for (auto& partition : snapshot.firCoefficients) {
        fft(partition, partitionTwiddle, false);
    }
    snapshot.firRevision = revision;
}

uint32_t DspProcessor::acquireEqSnapshot() const {
    while (true) {
        const uint32_t index = mActiveEqSnapshot.load(std::memory_order_seq_cst);
        mEqSnapshotReaders[index].fetch_add(1, std::memory_order_seq_cst);
        if (index == mActiveEqSnapshot.load(std::memory_order_seq_cst)) return index;
        mEqSnapshotReaders[index].fetch_sub(1, std::memory_order_seq_cst);
    }
}

void DspProcessor::releaseEqSnapshot(uint32_t index) const {
    mEqSnapshotReaders[index].fetch_sub(1, std::memory_order_seq_cst);
}

DspProcessor::SnapshotReadGuard::SnapshotReadGuard(const DspProcessor& processor)
    : mProcessor(processor), mIndex(processor.acquireEqSnapshot()) {}

DspProcessor::SnapshotReadGuard::~SnapshotReadGuard() {
    mProcessor.releaseEqSnapshot(mIndex);
}

const EqSnapshot& DspProcessor::SnapshotReadGuard::snapshot() const {
    return mProcessor.mEqSnapshots[mIndex];
}

double DspProcessor::BiquadState::process(
    double input,
    const BiquadCoefficients& coefficients) {
    const double output = coefficients.b0 * input + z1;
    z1 = coefficients.b1 * input - coefficients.a1 * output + z2;
    z2 = coefficients.b2 * input - coefficients.a2 * output;
    return output;
}

DspProcessor::DspProcessor(int32_t sampleRate, const RealtimeParameters& parameters)
    : mSampleRate(std::max(sampleRate, 8000)),
      mParameters(parameters) {
    for (int index = 0; index < kFirFftSize / 2; ++index) {
        const double angle = 2.0 * kPi * index / kFirFftSize;
        mTwiddle256[index] = {std::cos(angle), -std::sin(angle)};
    }

    const std::array<std::pair<FilterType, double>, 12> crossoverDesign{
        std::pair{FilterType::LowPass, 120.0}, std::pair{FilterType::LowPass, 120.0},
        std::pair{FilterType::HighPass, 120.0}, std::pair{FilterType::HighPass, 120.0},
        std::pair{FilterType::LowPass, 4000.0}, std::pair{FilterType::LowPass, 4000.0},
        std::pair{FilterType::HighPass, 4000.0}, std::pair{FilterType::HighPass, 4000.0},
        std::pair{FilterType::LowPass, 400.0}, std::pair{FilterType::LowPass, 400.0},
        std::pair{FilterType::HighPass, 400.0}, std::pair{FilterType::HighPass, 400.0},
    };
    for (size_t index = 0; index < crossoverDesign.size(); ++index) {
        mCrossoverCoefficients[index] = designBiquad(
            crossoverDesign[index].first,
            mSampleRate,
            crossoverDesign[index].second,
            kSqrtHalf);
    }

    mFeatureCoefficients = {
        designBiquad(FilterType::BandPass, mSampleRate, 42.0, 1.1),
        designBiquad(FilterType::BandPass, mSampleRate, 220.0, 1.6),
        designBiquad(FilterType::BandPass, mSampleRate, 12000.0, 0.75),
        designBiquad(FilterType::BandPass, mSampleRate, 6750.0, 2.2),
        designBiquad(FilterType::BandPass, mSampleRate, 4500.0, 1.0),
        designBiquad(FilterType::BandPass, mSampleRate, 2200.0, 0.8),
        designBiquad(FilterType::Notch, mSampleRate, 7600.0, 2.4),
    };

    for (int phase = 0; phase < 4; ++phase) {
        double sum = 0.0;
        for (int tap = 0; tap < 8; ++tap) {
            double coefficient = 0.0;
            if (phase == 0) {
                coefficient = tap == 0 ? 1.0 : 0.0;
            } else {
                const double fraction = static_cast<double>(phase) / 4.0;
                const double x = static_cast<double>(tap) - (3.5 - fraction);
                const double sinc = std::abs(x) < 1.0e-12
                    ? 1.0
                    : std::sin(kPi * x) / (kPi * x);
                const double window = 0.42 -
                    0.5 * std::cos(2.0 * kPi * tap / 7.0) +
                    0.08 * std::cos(4.0 * kPi * tap / 7.0);
                coefficient = sinc * window;
            }
            mTruePeakCoefficients[phase][tap] = coefficient;
            sum += coefficient;
        }
        if (std::abs(sum) > 1.0e-12) {
            for (double& coefficient : mTruePeakCoefficients[phase]) {
                coefficient /= sum;
            }
        }
    }
    mLimiterRelease = std::exp(-1.0 / (mSampleRate * 0.070));
    mEqWorker = std::thread(&DspProcessor::runEqWorker, this);
}

DspProcessor::~DspProcessor() {
    {
        std::lock_guard<std::mutex> lock(mEqWorkerMutex);
        mStopEqWorker = true;
    }
    mEqWorkerCondition.notify_one();
    if (mEqWorker.joinable()) mEqWorker.join();
}

bool DspProcessor::publishEqSnapshot(uint32_t revision, bool buildFir) {
    const uint32_t active = mActiveEqSnapshot.load(std::memory_order_seq_cst);
    const uint32_t inactive = 1U - active;
    while (mEqSnapshotReaders[inactive].load(std::memory_order_seq_cst) != 0) {
        {
            std::lock_guard<std::mutex> lock(mEqWorkerMutex);
            if (mStopEqWorker) return false;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }

    auto& snapshot = mEqSnapshots[inactive];
    if (!buildFir) {
        snapshot.firCoefficients = mEqSnapshots[active].firCoefficients;
        snapshot.firRevision = mEqSnapshots[active].firRevision;
    }
    const uint64_t generation = mEqSnapshotGeneration.fetch_add(
        1, std::memory_order_relaxed) + 1;
    buildEqSnapshot(
        snapshot,
        mParameters,
        static_cast<double>(mSampleRate),
        revision,
        generation,
        buildFir);

    const bool stillCurrent =
        mParameters.eqRevision.load(std::memory_order_acquire) == revision &&
        ((mParameters.features.load(std::memory_order_relaxed) & LinearPhaseFir) != 0) ==
            buildFir;
    if (!stillCurrent) return false;

    mActiveEqSnapshot.store(inactive, std::memory_order_seq_cst);
    return true;
}

void DspProcessor::runEqWorker() {
#if defined(__ANDROID__)
    setpriority(PRIO_PROCESS, static_cast<id_t>(syscall(SYS_gettid)), 10);
#endif
    uint32_t builtRevision = ~uint32_t{0};
    bool builtFir = false;

    while (true) {
        std::unique_lock<std::mutex> lock(mEqWorkerMutex);
        mEqWorkerCondition.wait_for(
            lock,
            std::chrono::milliseconds(5),
            [this] { return mStopEqWorker; });
        if (mStopEqWorker) return;
        lock.unlock();

        uint32_t revision = mParameters.eqRevision.load(std::memory_order_acquire);
        bool buildFir =
            (mParameters.features.load(std::memory_order_relaxed) & LinearPhaseFir) != 0;
        if (revision == builtRevision && buildFir == builtFir) continue;

        while (true) {
            lock.lock();
            mEqWorkerCondition.wait_for(
                lock,
                std::chrono::milliseconds(12),
                [this] { return mStopEqWorker; });
            if (mStopEqWorker) return;
            lock.unlock();

            const uint32_t latestRevision =
                mParameters.eqRevision.load(std::memory_order_acquire);
            const bool latestFir =
                (mParameters.features.load(std::memory_order_relaxed) & LinearPhaseFir) != 0;
            if (latestRevision == revision && latestFir == buildFir) break;
            revision = latestRevision;
            buildFir = latestFir;
        }

        if (publishEqSnapshot(revision, buildFir)) {
            builtRevision = revision;
            builtFir = buildFir;
        }
    }
}

double DspProcessor::runCrossoverPair(int firstFilter, int channel, double input) {
    input = mCrossoverStates[firstFilter][channel].process(
        input, mCrossoverCoefficients[firstFilter]);
    return mCrossoverStates[firstFilter + 1][channel].process(
        input, mCrossoverCoefficients[firstFilter + 1]);
}

double DspProcessor::runPeq(
    int channel,
    double input,
    const std::array<BiquadCoefficients, kPeqBandCount>& coefficients) {
    for (int band = 0; band < kPeqBandCount; ++band) {
        input = mPeqStates[band][channel].process(input, coefficients[band]);
    }
    return input;
}

double DspProcessor::runFeatureFilter(int filter, int channel, double input) {
    return mFeatureStates[filter][channel].process(input, mFeatureCoefficients[filter]);
}

void DspProcessor::processFirBlock(const EqSnapshot& eq) {
    for (int channel = 0; channel < 2; ++channel) {
        std::array<Complex, kFirFftSize> inputSpectrum{};
        for (int frame = 0; frame < kFirBlockSize; ++frame) {
            inputSpectrum[frame].real = mFirPreviousInput[channel][frame];
            inputSpectrum[frame + kFirBlockSize].real = mFirInputBlock[channel][frame];
            mFirPreviousInput[channel][frame] = mFirInputBlock[channel][frame];
        }
        fft256(inputSpectrum, false);
        mFirInputSpectra[channel][mFirHistoryIndex] = inputSpectrum;

        std::array<Complex, kFirFftSize> result{};
        const int partitionsToMix =
            std::min(mFirValidPartitions + 1, kFirPartitionCount);
        for (int partition = 0; partition < partitionsToMix; ++partition) {
            const int history = (mFirHistoryIndex + kFirPartitionCount - partition) %
                kFirPartitionCount;
            const auto& input = mFirInputSpectra[channel][history];
            const auto& filter = eq.firCoefficients[partition];
            for (int bin = 0; bin < kFirFftSize; ++bin) {
                result[bin].real +=
                    input[bin].real * filter[bin].real -
                    input[bin].imaginary * filter[bin].imaginary;
                result[bin].imaginary +=
                    input[bin].real * filter[bin].imaginary +
                    input[bin].imaginary * filter[bin].real;
            }
        }
        fft256(result, true);
        for (int frame = 0; frame < kFirBlockSize; ++frame) {
            mFirOutput[channel][frame] = result[frame + kFirBlockSize].real;
        }
    }
    mFirHistoryIndex = (mFirHistoryIndex + 1) % kFirPartitionCount;
    mFirValidPartitions = std::min(mFirValidPartitions + 1, kFirPartitionCount);
    mFirReady = true;
}

void DspProcessor::processImpulseResponseBlock(const ImpulseResponseData& impulse) {
    for (int channel = 0; channel < 2; ++channel) {
        std::array<Complex, kFirFftSize> inputSpectrum{};
        for (int frame = 0; frame < kFirBlockSize; ++frame) {
            inputSpectrum[frame].real = mImpulsePreviousInput[channel][frame];
            inputSpectrum[frame + kFirBlockSize].real = mImpulseInputBlock[channel][frame];
            mImpulsePreviousInput[channel][frame] = mImpulseInputBlock[channel][frame];
        }
        fft256(inputSpectrum, false);
        mImpulseInputSpectra[channel][mImpulseHistoryIndex] = inputSpectrum;

        std::array<Complex, kFirFftSize> result{};
        const int partitionsToMix =
            std::min(mImpulseValidPartitions + 1, impulse.partitionCount);
        for (int partition = 0; partition < partitionsToMix; ++partition) {
            const int history =
                (mImpulseHistoryIndex + kImpulseResponsePartitionCount - partition) %
                kImpulseResponsePartitionCount;
            const auto& input = mImpulseInputSpectra[channel][history];
            const auto& filter = impulse.filters[channel][partition];
            for (int bin = 0; bin < kFirFftSize; ++bin) {
                result[bin].real +=
                    input[bin].real * filter[bin].real -
                    input[bin].imaginary * filter[bin].imaginary;
                result[bin].imaginary +=
                    input[bin].real * filter[bin].imaginary +
                    input[bin].imaginary * filter[bin].real;
            }
        }
        fft256(result, true);
        for (int frame = 0; frame < kFirBlockSize; ++frame) {
            mImpulseOutput[channel][frame] = result[frame + kFirBlockSize].real;
        }
    }
    mImpulseHistoryIndex =
        (mImpulseHistoryIndex + 1) % kImpulseResponsePartitionCount;
    mImpulseValidPartitions =
        std::min(mImpulseValidPartitions + 1, impulse.partitionCount);
}

void DspProcessor::processImpulseResponse(
    double inputLeft,
    double inputRight,
    double& dryLeft,
    double& dryRight,
    double& wetLeft,
    double& wetRight,
    const ImpulseResponseData* impulse) {
    if (impulse == nullptr) {
        dryLeft = inputLeft;
        dryRight = inputRight;
        wetLeft = inputLeft;
        wetRight = inputRight;
        return;
    }
    mImpulseDryDelay[0][mImpulseDryDelayIndex] = inputLeft;
    mImpulseDryDelay[1][mImpulseDryDelayIndex] = inputRight;
    const int dryReadIndex =
        (mImpulseDryDelayIndex + kImpulseDryDelayFrames * 2 - kImpulseDryDelayFrames) %
        (kImpulseDryDelayFrames * 2);
    dryLeft = mImpulseDryDelay[0][dryReadIndex];
    dryRight = mImpulseDryDelay[1][dryReadIndex];
    wetLeft = mImpulseOutput[0][mImpulseFill];
    wetRight = mImpulseOutput[1][mImpulseFill];
    mImpulseInputBlock[0][mImpulseFill] = inputLeft;
    mImpulseInputBlock[1][mImpulseFill] = inputRight;

    mImpulseDryDelayIndex =
        (mImpulseDryDelayIndex + 1) % (kImpulseDryDelayFrames * 2);
    if (++mImpulseFill == kFirBlockSize) {
        processImpulseResponseBlock(*impulse);
        mImpulseFill = 0;
    }
}

void DspProcessor::fft256(std::array<Complex, kFirFftSize>& values, bool inverse) const {
    fft(values, mTwiddle256, inverse);
}

double DspProcessor::truePeak(int channel, double sample) {
    mLimiterHistory[channel][mLimiterHistoryIndex] = sample;
    double peak = std::abs(sample);
    for (int phase = 1; phase < 4; ++phase) {
        double interpolated = 0.0;
        for (int tap = 0; tap < 8; ++tap) {
            const int historyIndex = (mLimiterHistoryIndex + 8 - tap) % 8;
            interpolated +=
                mLimiterHistory[channel][historyIndex] * mTruePeakCoefficients[phase][tap];
        }
        peak = std::max(peak, std::abs(interpolated));
    }
    return peak;
}

double DspProcessor::nextDither() {
    mRandomState ^= mRandomState << 13U;
    mRandomState ^= mRandomState >> 17U;
    mRandomState ^= mRandomState << 5U;
    const uint32_t first = mRandomState;
    mRandomState ^= mRandomState << 13U;
    mRandomState ^= mRandomState >> 17U;
    mRandomState ^= mRandomState << 5U;
    const uint32_t second = mRandomState;
    return (static_cast<double>(first) - static_cast<double>(second)) *
        (kDitherScale / 4294967296.0);
}

void DspProcessor::process(
    const double* inputLeft,
    const double* inputRight,
    double* outputLeft,
    double* outputRight,
    int32_t frameCount,
    const RealtimeParameters& parameters) {
    const SnapshotReadGuard eqSnapshot(*this);
    const EqSnapshot& eq = eqSnapshot.snapshot();
    const uint32_t features = parameters.features.load(std::memory_order_relaxed);
    const uint64_t impulseRevision =
        parameters.impulseRevision.load(std::memory_order_seq_cst);
    const auto* impulse = parameters.impulseResponse.load(std::memory_order_seq_cst);
    if (impulseRevision != mObservedImpulseRevision) {
        mObservedImpulseRevision = impulseRevision;
        mImpulseFill = 0;
        mImpulseHistoryIndex = 0;
        mImpulseValidPartitions = 0;
        mImpulseDryDelayIndex = 0;
        mImpulsePreviousInput = {};
        mImpulseOutput = {};
        mImpulseDryDelay = {};
    }
    const auto isEnabled = [features](Feature feature) {
        return (features & static_cast<uint32_t>(feature)) != 0;
    };
    const bool firEnabled = isEnabled(LinearPhaseFir);
    if (firEnabled != mFirModeEnabled) {
        mFirModeEnabled = firEnabled;
        if (firEnabled) {
            mFirFill = 0;
            mFirHistoryIndex = 0;
            mFirValidPartitions = 0;
            mFirReady = false;
            mFirPreviousInput = {};
            mFirOutput = {};
        }
    }
    const bool firSnapshotReady = firEnabled && eq.firRevision == eq.revision;
    const double outputGain = std::pow(
        10.0,
        parameters.outputGainDb.load(std::memory_order_relaxed) / 20.0);
    const double width = std::clamp(
        parameters.stereoWidth.load(std::memory_order_relaxed), 0.0, 1.8);
    const double bassDcCoefficient = 1.0 - std::exp(-2.0 * kPi * 25.0 / mSampleRate);
    for (int32_t frame = 0; frame < frameCount; ++frame) {
        const std::array<double, 2> input{inputLeft[frame], inputRight[frame]};
        std::array<double, 2> low{};
        std::array<double, 2> midLow{};
        std::array<double, 2> midHigh{};
        std::array<double, 2> high{};
        for (int channel = 0; channel < 2; ++channel) {
            low[channel] = runCrossoverPair(0, channel, input[channel]);
            const double remainder = runCrossoverPair(2, channel, input[channel]);
            const double mid = runCrossoverPair(4, channel, remainder);
            high[channel] = runCrossoverPair(6, channel, remainder);
            midLow[channel] = runCrossoverPair(8, channel, mid);
            midHigh[channel] = runCrossoverPair(10, channel, mid);
        }
        const double lowMono = (low[0] + low[1]) * 0.5;
        mBedLeft[frame] = lowMono + midLow[0];
        mBedRight[frame] = lowMono + midLow[1];
        mUpperLeft[frame] = midHigh[0] + high[0];
        mUpperRight[frame] = midHigh[1] + high[1];
    }
    applyMidSideWidth(
        mUpperLeft.data(),
        mUpperRight.data(),
        mUpperLeft.data(),
        mUpperRight.data(),
        frameCount,
        width);
    const double preGainDb = isEnabled(AutoHeadroom) ? eq.maxPositiveGainDb : 0.0;
    const double autoPreGain = std::pow(10.0, -std::max(0.0, preGainDb) / 20.0);
    const double subBassAmount =
        parameters.subBassAmount.load(std::memory_order_relaxed);
    const double deMudAmount = parameters.deMudAmount.load(std::memory_order_relaxed);
    const double airAmount = parameters.airAmount.load(std::memory_order_relaxed);
    const double deEsserAmount = parameters.deEsserAmount.load(std::memory_order_relaxed);
    const double resonanceAmount =
        parameters.resonanceAmount.load(std::memory_order_relaxed);
    const double transientAmount =
        parameters.transientAmount.load(std::memory_order_relaxed);
    const double upwardAmount = parameters.upwardAmount.load(std::memory_order_relaxed);
    const double warmthAmount = parameters.warmthAmount.load(std::memory_order_relaxed);
    const double spatialDepth =
        std::clamp(parameters.spatialDepth.load(std::memory_order_relaxed), 0.0, 1.0);
    const bool bypassTarget =
        parameters.isBypassed.load(std::memory_order_relaxed) ||
        !parameters.dspEnabled.load(std::memory_order_relaxed) ||
        parameters.deviceRouteBypass.load(std::memory_order_relaxed);
    const double crossfadeStep = 1.0 / (mSampleRate * 0.010);
    const double envelopeAttack = 1.0 - std::exp(-1.0 / (mSampleRate * 0.008));
    const double envelopeRelease = 1.0 - std::exp(-1.0 / (mSampleRate * 0.080));
    const double rmsAlpha = 1.0 - std::exp(-1.0 / (mSampleRate * 0.300));

    for (int32_t frame = 0; frame < frameCount; ++frame) {
        const double rawLeft = inputLeft[frame];
        const double rawRight = inputRight[frame];
        std::array<double, 2> filtered{
            mBedLeft[frame] + mUpperLeft[frame],
            mBedRight[frame] + mUpperRight[frame],
        };

        if (isEnabled(SubBassSynth)) {
            const double subLeft = runFeatureFilter(0, 0, filtered[0]);
            const double subRight = runFeatureFilter(0, 1, filtered[1]);
            const double sub = (subLeft + subRight) * 0.5;
            const double rectified = std::abs(sub);
            mSubDc[0] += bassDcCoefficient * (rectified - mSubDc[0]);
            const double harmonic = (rectified - mSubDc[0]) * subBassAmount;
            filtered[0] += harmonic;
            filtered[1] += harmonic;
        }

        if (isEnabled(DynamicDeMud)) {
            for (int channel = 0; channel < 2; ++channel) {
                const double mud = runFeatureFilter(1, channel, filtered[channel]);
                mMudEnvelope[channel] = followEnvelope(
                    mMudEnvelope[channel], mud, envelopeAttack, envelopeRelease);
                const double reduction = std::clamp(
                    (mMudEnvelope[channel] - 0.06) * 3.0 * deMudAmount,
                    0.0,
                    0.65);
                filtered[channel] -= mud * reduction;
            }
        }

        if (isEnabled(AirExciter)) {
            for (int channel = 0; channel < 2; ++channel) {
                const double air = runFeatureFilter(2, channel, filtered[channel]);
                filtered[channel] += air * std::abs(air) * (airAmount * 5.0);
            }
        }

        if (isEnabled(DynamicDeEsser)) {
            for (int channel = 0; channel < 2; ++channel) {
                const double sibilance = runFeatureFilter(3, channel, filtered[channel]);
                mSibilanceEnvelope[channel] = followEnvelope(
                    mSibilanceEnvelope[channel],
                    sibilance,
                    envelopeAttack,
                    envelopeRelease);
                const double reduction = std::clamp(
                    (mSibilanceEnvelope[channel] - 0.025) * 8.0 * deEsserAmount,
                    0.0,
                    0.75);
                filtered[channel] -= sibilance * reduction;
            }
        }

        if (isEnabled(ResonanceSuppressor)) {
            for (int channel = 0; channel < 2; ++channel) {
                const double resonance = runFeatureFilter(4, channel, filtered[channel]);
                mResonanceEnvelope[channel] = followEnvelope(
                    mResonanceEnvelope[channel],
                    resonance,
                    envelopeAttack,
                    envelopeRelease);
                const double reduction = std::clamp(
                    (mResonanceEnvelope[channel] - 0.04) * 5.0 * resonanceAmount,
                    0.0,
                    0.55);
                filtered[channel] -= resonance * reduction;
            }
        }

        const double vocalLeft = runFeatureFilter(5, 0, filtered[0]);
        const double vocalRight = runFeatureFilter(5, 1, filtered[1]);
        const double vocalPresence = (vocalLeft + vocalRight) * 0.5 * 0.06;
        filtered[0] += vocalPresence;
        filtered[1] += vocalPresence;

        for (int channel = 0; channel < 2; ++channel) {
            double sample = filtered[channel];
            if (isEnabled(TransientShaper)) {
                sample += (sample - mPreviousSample[channel]) * transientAmount;
            }
            mPreviousSample[channel] = filtered[channel];

            if (isEnabled(UpwardDetail)) {
                const double magnitude = std::abs(sample);
                constexpr double kDetailThreshold = 0.0177827941;
                if (magnitude < kDetailThreshold) {
                    sample += std::copysign(
                        (kDetailThreshold - magnitude) * upwardAmount,
                        sample);
                }
            }

            if (isEnabled(FletcherMunson)) {
                const double level = std::sqrt(mInputMeanSquare);
                const double compensation = std::clamp((0.12 - level) * 0.8, 0.0, 0.08);
                const double lowHigh = channel == 0
                    ? mBedLeft[frame] + mUpperLeft[frame] * 0.5
                    : mBedRight[frame] + mUpperRight[frame] * 0.5;
                sample += lowHigh * compensation;
            }

            if (isEnabled(TubeTapeWarmth)) {
                const double drive = 1.0 + warmthAmount * 4.0;
                const double driven = std::clamp(sample * drive, -3.0, 3.0);
                sample = driven * (27.0 + driven * driven) /
                    (27.0 + 9.0 * driven * driven) / drive;
            }
            filtered[channel] = sample;
        }

        const double iirLeft = runPeq(0, filtered[0], eq.peqCoefficients);
        const double iirRight = runPeq(1, filtered[1], eq.peqCoefficients);
        const bool processFir = firSnapshotReady || mFirMix > 0.0;
        const double firLeft = processFir ? mFirOutput[0][mFirFill] : 0.0;
        const double firRight = processFir ? mFirOutput[1][mFirFill] : 0.0;
        if (processFir) {
            mFirInputBlock[0][mFirFill] = filtered[0];
            mFirInputBlock[1][mFirFill] = filtered[1];
        }
        mRawDelay[0][mAlignmentDelayIndex] = rawLeft;
        mRawDelay[1][mAlignmentDelayIndex] = rawRight;
        const int impulseLatency = impulse == nullptr ? 0 : kImpulseDryDelayFrames;
        const int iirRawIndex = (mAlignmentDelayIndex + kFirSize - impulseLatency) % kFirSize;
        const int firRawIndex =
            (mAlignmentDelayIndex + kFirSize - kFirLatencyFrames - impulseLatency) % kFirSize;
        const double alignedIirRawLeft = impulse == nullptr
            ? rawLeft
            : mRawDelay[0][iirRawIndex];
        const double alignedIirRawRight = impulse == nullptr
            ? rawRight
            : mRawDelay[1][iirRawIndex];
        const double alignedFirRawLeft = mRawDelay[0][firRawIndex];
        const double alignedFirRawRight = mRawDelay[1][firRawIndex];
        const double firMixTarget = firSnapshotReady && mFirReady ? 1.0 : 0.0;
        mFirMix += std::clamp(firMixTarget - mFirMix, -crossfadeStep, crossfadeStep);
        const double peqLeft =
            iirLeft * (1.0 - mFirMix) + firLeft * mFirMix;
        const double peqRight =
            iirRight * (1.0 - mFirMix) + firRight * mFirMix;

        double dryImpulseLeft = peqLeft;
        double dryImpulseRight = peqRight;
        double wetImpulseLeft = peqLeft;
        double wetImpulseRight = peqRight;
        processImpulseResponse(
            peqLeft,
            peqRight,
            dryImpulseLeft,
            dryImpulseRight,
            wetImpulseLeft,
            wetImpulseRight,
            impulse);
        const double impulseWet = std::clamp(
            parameters.impulseWet.load(std::memory_order_relaxed),
            0.0,
            1.0);
        const double convolvedLeft =
            dryImpulseLeft * (1.0 - impulseWet) + wetImpulseLeft * impulseWet;
        const double convolvedRight =
            dryImpulseRight * (1.0 - impulseWet) + wetImpulseRight * impulseWet;

        double processedLeft = convolvedLeft * outputGain * autoPreGain;
        double processedRight = convolvedRight * outputGain * autoPreGain;
        const double rawMean =
            (rawLeft * rawLeft + rawRight * rawRight) * 0.5;
        const double processedMean =
            (processedLeft * processedLeft + processedRight * processedRight) * 0.5;
        mInputMeanSquare += (rawMean - mInputMeanSquare) * rmsAlpha;
        mProcessedMeanSquare += (processedMean - mProcessedMeanSquare) * rmsAlpha;
        const double loudnessMatch =
            mInputMeanSquare > 1.0e-9 && mProcessedMeanSquare > 1.0e-9
                ? std::clamp(
                    std::sqrt(mInputMeanSquare / mProcessedMeanSquare),
                    0.5,
                    2.0)
                : 1.0;
        processedLeft *= loudnessMatch;
        processedRight *= loudnessMatch;

        if (isEnabled(Spatializer)) {
            processedLeft +=
                (runFeatureFilter(6, 0, processedLeft) - processedLeft) *
                (0.08 * spatialDepth);
            processedRight +=
                (runFeatureFilter(6, 1, processedRight) - processedRight) *
                (0.08 * spatialDepth);
            const int delayFrames = std::clamp(
                static_cast<int>(spatialDepth * 0.00065 * mSampleRate),
                0,
                31);
            mSpatialDelay[0][mSpatialWriteIndex] = processedLeft;
            mSpatialDelay[1][mSpatialWriteIndex] = processedRight;
            const int delayedRightIndex = (mSpatialWriteIndex + 64 - delayFrames) % 64;
            const int delayedLeftIndex = (mSpatialWriteIndex + 63 - delayFrames) % 64;
            const double delayedLeft = mSpatialDelay[0][delayedLeftIndex];
            const double delayedRight = mSpatialDelay[1][delayedRightIndex];
            const double mid = (processedLeft + processedRight) * 0.5;
            const double side = (processedLeft - processedRight) * 0.5;
            const double widenedSide = side * (1.0 + 0.15 * spatialDepth);
            const double interaural = 0.06 * spatialDepth;
            const double spatialLeft =
                mid + widenedSide + interaural * (delayedRight - processedRight);
            const double spatialRight =
                mid - widenedSide + interaural * (delayedLeft - processedLeft);
            processedLeft = spatialLeft;
            processedRight = spatialRight;
            mSpatialWriteIndex = (mSpatialWriteIndex + 1) % 64;
        }

        if (isEnabled(TruePeakLimiter)) {
            const double peak = std::max(
                truePeak(0, processedLeft),
                truePeak(1, processedRight));
            mLimiterHistoryIndex = (mLimiterHistoryIndex + 1) % 8;
            const double targetGain = peak > kLimiterCeiling
                ? kLimiterCeiling / peak
                : 1.0;
            if (targetGain < mLimiterGain) {
                mLimiterGain = targetGain;
            } else {
                mLimiterGain = targetGain +
                    (mLimiterGain - targetGain) * mLimiterRelease;
            }
        } else {
            mLimiterGain = 1.0;
        }

        const double bypassTargetValue = bypassTarget ? 1.0 : 0.0;
        mBypassMix += std::clamp(
            bypassTargetValue - mBypassMix,
            -crossfadeStep,
            crossfadeStep);
        const double bypassLeft =
            alignedIirRawLeft * (1.0 - mFirMix) + alignedFirRawLeft * mFirMix;
        const double bypassRight =
            alignedIirRawRight * (1.0 - mFirMix) + alignedFirRawRight * mFirMix;
        mLimiterAudioDelay[0][mOutputDelayIndex] = processedLeft;
        mLimiterAudioDelay[1][mOutputDelayIndex] = processedRight;
        mBypassAudioDelay[0][mOutputDelayIndex] = bypassLeft;
        mBypassAudioDelay[1][mOutputDelayIndex] = bypassRight;
        const int delayedIndex =
            (mOutputDelayIndex + kOutputDelaySize - kLimiterLookaheadFrames) %
            kOutputDelaySize;
        outputLeft[frame] =
            mLimiterAudioDelay[0][delayedIndex] * mLimiterGain * (1.0 - mBypassMix) +
            mBypassAudioDelay[0][delayedIndex] * mBypassMix;
        outputRight[frame] =
            mLimiterAudioDelay[1][delayedIndex] * mLimiterGain * (1.0 - mBypassMix) +
            mBypassAudioDelay[1][delayedIndex] * mBypassMix;

        outputLeft[frame] += nextDither();
        outputRight[frame] += nextDither();
        mAlignmentDelayIndex = (mAlignmentDelayIndex + 1) % kFirSize;
        mOutputDelayIndex = (mOutputDelayIndex + 1) % kOutputDelaySize;

        if (processFir) {
            ++mFirFill;
            if (mFirFill == kFirBlockSize) {
                processFirBlock(eq);
                mFirFill = 0;
            }
        }
    }
}

}  // namespace encodsp
