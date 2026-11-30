// Ported from CirrusMusic; see LICENSE and ../README.md.
#pragma once
#include <cstdint>
#include <cstddef>
#include "key.h"
#include "rhythm.h"
#include <optional>
#include <vector>

namespace cirrus::media::automix
{

// What transitions know of one file from its audio (docs/tasks/automix.md §4.2): its
// loudness (ITU-R BS.1770-4) over time, the silence at its start and end, a fade-out, its
// beats and bars, its key at either end. Times are the file's media time in ms. Cached by md5, a
// few KB each.
struct Analysis {
    static constexpr int kVersion = 4;      // bumped when the results change: analysed again
    static constexpr int kStepMs = 100;     // between momentary loudness values
    static constexpr float kFloor = -70.0f; // LUFS, BS.1770's absolute gate: silence

    int64_t durationMs = 0;   // of what was analysed: the file, or its start (the next track's)
    bool complete = false;   // the whole file: the end's values mean something
    float samplePeak = 0; // Android extension: maximum decoded sample peak.
    float loudness = kFloor; // integrated (gated), LUFS, over what was analysed
    int64_t soundStartMs = 0; // the first sound; silence before it
    int64_t soundEndMs = 0;   // after the last sound only silence (complete)
    int64_t fadeStartMs = -1; // the end fades out from here to soundEndMs (-1: it doesn't)
    // Momentary loudness of the 400 ms from every kStepMs, from kFloor in half-dB steps.
    std::vector<uint8_t> momentary;
    Rhythm rhythm; // beats and bars (none: not rhythmic, or too short)
    // The key of its first kKeyMs of sound, and of its last (complete; songs often go up a
    // key for the last chorus).
    static constexpr int64_t kKeyMs = 30000;
    Key startKey, endKey;

    // The momentary loudness at `ms` (LUFS; kFloor past what was analysed).
    [[nodiscard]] float momentaryAt(int64_t ms) const;
    // The loudness (by energy) over [fromMs, toMs), LUFS.
    [[nodiscard]] float loudnessOver(int64_t fromMs, int64_t toMs) const;
    // When the fade-out is `db` below where it started (soundEndMs if it never gets there;
    // -1 without a fade-out).
    [[nodiscard]] int64_t fadedBy(float db) const;


};

// Builds an Analysis from a file's decoded audio, fed in order (interleaved stereo at
// the file's rate). Keeps a value per step, not the audio.
class Analyser
{
  public:
    explicit Analyser(int rate);
    void add(const float* frames, std::ptrdiff_t count);
    [[nodiscard]] int64_t durationMs() const { return m_frames * 1000 / m_rate; }
    [[nodiscard]] Analysis finish(bool complete) const;

  private:
    struct Biquad {
        double b0, b1, b2, a1, a2;
        double z1[2] = {0, 0}, z2[2] = {0, 0}; // per channel
        double run(double x, int channel);
    };
    void closeStep();
    void closePeak();

    int m_rate;
    Biquad m_shelf, m_highPass; // the K-weighting
    RhythmFrontEnd m_rhythm;
    int64_t m_frames = 0;
    // Per kStepMs: the K-weighted mean square, both channels summed.
    std::vector<double> m_energy;
    double m_sum = 0;
    int64_t m_stepFrames = 0, m_stepEnd = 0;
    // Per 10 ms: the sample peak, for silence.
    std::vector<float> m_peaks;
    float m_peak = 0;
    int64_t m_peakEnd = 0;
};

} // namespace cirrus::media::automix
