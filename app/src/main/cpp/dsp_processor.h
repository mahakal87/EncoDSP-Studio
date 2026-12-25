#pragma once

#include <array>
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <thread>

namespace encodsp {

constexpr int kPeqBandCount = 16;
constexpr int kFirBlockSize = 128;
constexpr int kFirSize = 2048;
constexpr int kFirFftSize = kFirBlockSize * 2;
constexpr int kFirPartitionCount = kFirSize / kFirBlockSize;
constexpr int kMaxImpulseResponseFrames = 8192;
constexpr int kImpulseResponsePartitionCount =
    kMaxImpulseResponseFrames / kFirBlockSize;
constexpr int kImpulseDryDelayFrames = kFirBlockSize;
constexpr int kLimiterLookaheadFrames = 8;
constexpr int kOutputDelaySize = 16;

inline constexpr std::array<double, kPeqBandCount> kDefaultFrequencies{
    31.5, 63.0, 125.0, 250.0, 500.0, 1000.0, 1600.0, 2500.0,
    4000.0, 6000.0, 7500.0, 9000.0, 11000.0, 13000.0, 16000.0, 20000.0,
};

struct DspComplex {
    double real = 0.0;
    double imaginary = 0.0;
};

struct ImpulseResponseData {
    int32_t partitionCount = 0;
    std::array<std::array<std::array<DspComplex, kFirFftSize>,
                           kImpulseResponsePartitionCount>,
               2> filters{};
};

struct BiquadCoefficients {
    double b0 = 1.0;
    double b1 = 0.0;
    double b2 = 0.0;
    double a1 = 0.0;
    double a2 = 0.0;
};

struct EqSnapshot {
    std::array<BiquadCoefficients, kPeqBandCount> peqCoefficients{};
    std::array<double, kPeqBandCount> bandGainsDb{};
    std::array<std::array<DspComplex, kFirFftSize>, kFirPartitionCount>
        firCoefficients{};
    uint32_t revision = 0;
    uint32_t firRevision = UINT32_MAX;
    uint64_t generation = 0;
    double maxPositiveGainDb = 0.0;
};

std::unique_ptr<ImpulseResponseData> buildImpulseResponse(
    const float* inputLeft,
    const float* inputRight,
    int32_t frameCount);

enum Feature : uint32_t {
    AutoHeadroom = 1U << 0U,
    LinearPhaseFir = 1U << 1U,
    TruePeakLimiter = 1U << 2U,
    SubBassSynth = 1U << 3U,
    DynamicDeMud = 1U << 4U,
    AirExciter = 1U << 5U,
    DynamicDeEsser = 1U << 6U,
    ResonanceSuppressor = 1U << 7U,
    TransientShaper = 1U << 8U,
    UpwardDetail = 1U << 9U,
    FletcherMunson = 1U << 10U,
    TubeTapeWarmth = 1U << 11U,
    Spatializer = 1U << 12U,
};

struct AtomicPeqBand {
    std::atomic<double> frequencyHz{1000.0};
    std::atomic<double> gainDb{0.0};
    std::atomic<double> q{0.707};
};

struct RealtimeParameters {
    std::atomic<double> outputGainDb{0.0};
    std::atomic<double> stereoWidth{1.0};
    std::atomic<double> spatialDepth{0.35};
    std::atomic<double> subBassAmount{0.25};
    std::atomic<double> deMudAmount{0.25};
    std::atomic<double> airAmount{0.2};
    std::atomic<double> deEsserAmount{0.35};
    std::atomic<double> resonanceAmount{0.3};
    std::atomic<double> transientAmount{0.15};
    std::atomic<double> upwardAmount{0.15};
    std::atomic<double> warmthAmount{0.15};
    std::atomic<double> impulseWet{0.0};
    std::atomic<const ImpulseResponseData*> impulseResponse{nullptr};
    std::atomic<uint64_t> impulseRevision{0};
    std::atomic<bool> isBypassed{false};
    std::atomic<bool> dspEnabled{true};
    std::atomic<bool> deviceRouteBypass{false};
    std::atomic<uint32_t> features{AutoHeadroom | TruePeakLimiter};
    std::atomic<uint32_t> eqRevision{0};
    std::array<AtomicPeqBand, kPeqBandCount> bands;

    RealtimeParameters();
};

void buildEqSnapshot(
    EqSnapshot& snapshot,
    const RealtimeParameters& parameters,
    double sampleRate,
    uint32_t revision,
    uint64_t generation,
    bool buildFir);

class DspProcessor final {
public:
    using BiquadCoefficients = encodsp::BiquadCoefficients;
    using Complex = DspComplex;

    DspProcessor(int32_t sampleRate, const RealtimeParameters& parameters);
    ~DspProcessor();

    DspProcessor(const DspProcessor&) = delete;
    DspProcessor& operator=(const DspProcessor&) = delete;

    void process(
        const double* inputLeft,
        const double* inputRight,
        double* outputLeft,
        double* outputRight,
        int32_t frameCount,
        const RealtimeParameters& parameters);

private:
    class SnapshotReadGuard final {
    public:
        explicit SnapshotReadGuard(const DspProcessor& processor);
        ~SnapshotReadGuard();

        SnapshotReadGuard(const SnapshotReadGuard&) = delete;
        SnapshotReadGuard& operator=(const SnapshotReadGuard&) = delete;

        const EqSnapshot& snapshot() const;

    private:
        const DspProcessor& mProcessor;
        uint32_t mIndex;
    };

    struct BiquadState {
        double z1 = 0.0;
        double z2 = 0.0;

        double process(double input, const BiquadCoefficients& coefficients);
    };

    void processFirBlock(const EqSnapshot& eq);
    void processImpulseResponseBlock(const ImpulseResponseData& impulse);
    void processImpulseResponse(
        double inputLeft,
        double inputRight,
        double& dryLeft,
        double& dryRight,
        double& wetLeft,
        double& wetRight,
        const ImpulseResponseData* impulse);
    void fft256(std::array<Complex, kFirFftSize>& values, bool inverse) const;
    void runEqWorker();
    bool publishEqSnapshot(uint32_t revision, bool buildFir);
    uint32_t acquireEqSnapshot() const;
    void releaseEqSnapshot(uint32_t index) const;
    double runCrossoverPair(int firstFilter, int channel, double input);
    double runPeq(
        int channel,
        double input,
        const std::array<BiquadCoefficients, kPeqBandCount>& coefficients);
    double runFeatureFilter(int filter, int channel, double input);
    double truePeak(int channel, double sample);
    double nextDither();

    int32_t mSampleRate;
    const RealtimeParameters& mParameters;
    uint64_t mObservedImpulseRevision = ~uint64_t{0};
    uint32_t mRandomState = 0xA341316CU;
    std::array<BiquadCoefficients, 12> mCrossoverCoefficients{};
    std::array<std::array<BiquadState, 2>, 12> mCrossoverStates{};
    std::array<BiquadCoefficients, 7> mFeatureCoefficients{};
    std::array<std::array<BiquadState, 2>, 7> mFeatureStates{};
    std::array<std::array<BiquadState, 2>, kPeqBandCount> mPeqStates{};
    alignas(32) std::array<double, 2048> mBedLeft{};
    alignas(32) std::array<double, 2048> mBedRight{};
    alignas(32) std::array<double, 2048> mUpperLeft{};
    alignas(32) std::array<double, 2048> mUpperRight{};

    std::array<Complex, kFirFftSize / 2> mTwiddle256{};
    std::array<EqSnapshot, 2> mEqSnapshots{};
    mutable std::array<std::atomic<uint32_t>, 2> mEqSnapshotReaders{};
    std::atomic<uint32_t> mActiveEqSnapshot{0};
    std::atomic<uint64_t> mEqSnapshotGeneration{0};
    mutable std::mutex mEqWorkerMutex;
    std::condition_variable mEqWorkerCondition;
    bool mStopEqWorker = false;
    std::thread mEqWorker;
    std::array<std::array<std::array<Complex, kFirFftSize>, kFirPartitionCount>, 2>
        mFirInputSpectra{};
    std::array<std::array<double, kFirBlockSize>, 2> mFirInputBlock{};
    std::array<std::array<double, kFirBlockSize>, 2> mFirPreviousInput{};
    std::array<std::array<double, kFirBlockSize>, 2> mFirOutput{};
    int32_t mFirFill = 0;
    int32_t mFirHistoryIndex = 0;
    int32_t mFirValidPartitions = 0;
    bool mFirReady = false;
    bool mFirModeEnabled = false;

    std::array<std::array<Complex, kFirFftSize>, kImpulseResponsePartitionCount>
        mImpulseInputSpectra[2]{};
    std::array<std::array<double, kFirBlockSize>, 2> mImpulseInputBlock{};
    std::array<std::array<double, kFirBlockSize>, 2> mImpulsePreviousInput{};
    std::array<std::array<double, kFirBlockSize>, 2> mImpulseOutput{};
    std::array<std::array<double, kImpulseDryDelayFrames * 2>, 2> mImpulseDryDelay{};
    int32_t mImpulseFill = 0;
    int32_t mImpulseHistoryIndex = 0;
    int32_t mImpulseValidPartitions = 0;
    int32_t mImpulseDryDelayIndex = 0;

    std::array<std::array<double, 8>, 4> mTruePeakCoefficients{};
    std::array<std::array<double, 8>, 2> mLimiterHistory{};
    int32_t mLimiterHistoryIndex = 0;
    double mLimiterGain = 1.0;
    double mLimiterRelease = 0.0;
    std::array<std::array<double, kOutputDelaySize>, 2> mLimiterAudioDelay{};
    std::array<std::array<double, kOutputDelaySize>, 2> mBypassAudioDelay{};
    int32_t mOutputDelayIndex = 0;

    std::array<std::array<double, 64>, 2> mSpatialDelay{};
    int32_t mSpatialWriteIndex = 0;
    std::array<std::array<double, kFirSize>, 2> mRawDelay{};
    int32_t mAlignmentDelayIndex = 0;
    std::array<double, 2> mMudEnvelope{};
    std::array<double, 2> mSibilanceEnvelope{};
    std::array<double, 2> mResonanceEnvelope{};
    std::array<double, 2> mPreviousSample{};
    std::array<double, 2> mSubDc{};
    double mInputMeanSquare = 1.0e-12;
    double mProcessedMeanSquare = 1.0e-12;
    double mBypassMix = 0.0;
    double mFirMix = 0.0;
};

}  // namespace encodsp
