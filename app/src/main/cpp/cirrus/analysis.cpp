// Ported from CirrusMusic; see LICENSE and ../README.md.
#include "analysis.h"
#include <algorithm>
#include <cmath>
#include <numbers>

namespace cirrus::media::automix
{
namespace
{
constexpr int64_t kStepMs = Analysis::kStepMs;
constexpr float kFloor = Analysis::kFloor;
constexpr int64_t kPeakMs = 10;
constexpr float kSilentPeak = 0.001f; // −60 dBFS: quieter than this is silence
constexpr std::ptrdiff_t kBlockSteps = 4;  // 400 ms: momentary loudness, BS.1770's gating blocks
constexpr std::ptrdiff_t kShortSteps = 30; // 3 s: short-term loudness
constexpr double kRelativeGate = 10;  // LU under the absolutely gated loudness
// A fade-out falls at least this far, over this long.
constexpr float kFadeDepth = 10;
constexpr int64_t kFadeMinimumMs = 2000;
constexpr int64_t kFadeMaximumMs = 30000;

double lufs(double meanSquare)
{
    return meanSquare > 0 ? -0.691 + 10 * std::log10(meanSquare) : double(kFloor) - 1;
}

double meanSquare(float loudness) { return std::pow(10.0, (double(loudness) + 0.691) / 10); }

uint8_t quantize(double loudness)
{
    return uint8_t(std::clamp<long>(std::lround((loudness - kFloor) * 2), 0, 255));
}

double meanOf(const std::vector<double>& values, std::ptrdiff_t from, std::ptrdiff_t to)
{
    from = std::max<std::ptrdiff_t>(0, from);
    to = std::min<std::ptrdiff_t>(std::ptrdiff_t(values.size()), to);
    if (to <= from)
        return 0;
    double sum = 0;
    for (std::ptrdiff_t i = from; i < to; ++i)
        sum += values[size_t(i)];
    return sum / double(to - from);
}

// The short-term loudness (3 s) ending at `ms`.
float shortTerm(const std::vector<double>& energy, int64_t ms)
{
    const std::ptrdiff_t end = std::ptrdiff_t(ms / kStepMs);
    return float(std::max(lufs(meanOf(energy, end - kShortSteps, end)), double(kFloor)));
}

// Walks back from the last sound a second at a time while the loudness keeps rising (a
// little slack for the music's own swing), until it levels off at the track's usual
// level; the fade starts where it was loudest (within about half a second: the 3 s
// windows lag it).
int64_t findFade(const std::vector<double>& energy, const Analysis& a)
{
    const int64_t end = a.soundEndMs;
    float previous = shortTerm(energy, end);
    float top = previous;
    int64_t topAt = end;
    const int64_t limit = std::max(a.soundStartMs + kShortSteps * kStepMs, end - kFadeMaximumMs);
    for (int64_t at = end - 1000; at >= limit; at -= 1000) {
        const float level = shortTerm(energy, at);
        if (level < previous - 1)
            break; // quieter again further back: not the fade any more
        if (level > top) {
            top = level;
            topAt = at;
        }
        if (level >= a.loudness - 2 && level <= previous + 0.5f)
            break; // levelled off at the track's usual level: before the fade
        previous = level;
    }
    // The last moment still about that loud.
    int64_t start = topAt;
    for (int64_t at = std::min(end, topAt + 1000); at > topAt; at -= kStepMs) {
        if (shortTerm(energy, at) >= top - 0.25f) {
            start = at;
            break;
        }
    }
    const float bottom =
        float(std::max(lufs(meanOf(energy, (end - 400) / kStepMs, end / kStepMs)), double(kFloor)));
    if (top - bottom < kFadeDepth || end - start < kFadeMinimumMs)
        return -1;
    return start;
}
} // namespace

double Analyser::Biquad::run(double x, int channel)
{
    const double y = b0 * x + z1[channel];
    z1[channel] = b1 * x - a1 * y + z2[channel];
    z2[channel] = b2 * x - a2 * y;
    return y;
}

Analyser::Analyser(int rate) : m_rate(std::max(1, rate)), m_rhythm(m_rate)
{
    // BS.1770's two stages from their analog prototypes, for any rate (the standard's
    // 48 kHz coefficients come out of these): a high shelf for the head, a high-pass.
    const double fs = m_rate;
    {
        const double f0 = 1681.974450955533, gain = 3.999843853973347, q = 0.7071752369554196;
        const double k = std::tan(std::numbers::pi * f0 / fs);
        const double vh = std::pow(10.0, gain / 20);
        const double vb = std::pow(vh, 0.4996667741545416);
        const double a0 = 1 + k / q + k * k;
        m_shelf = {(vh + vb * k / q + k * k) / a0, 2 * (k * k - vh) / a0,
                   (vh - vb * k / q + k * k) / a0, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0};
    }
    {
        const double f0 = 38.13547087602444, q = 0.5003270373238773;
        const double k = std::tan(std::numbers::pi * f0 / fs);
        const double a0 = 1 + k / q + k * k;
        m_highPass = {1, -2, 1, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0};
    }
    m_stepEnd = int64_t(m_rate) * kStepMs / 1000;
    m_peakEnd = int64_t(m_rate) * kPeakMs / 1000;
}

void Analyser::add(const float* frames, std::ptrdiff_t count)
{
    m_rhythm.add(frames, count);
    for (std::ptrdiff_t i = 0; i < count; ++i) {
        const float l = frames[i * 2], r = frames[i * 2 + 1];
        const double kl = m_highPass.run(m_shelf.run(l, 0), 0);
        const double kr = m_highPass.run(m_shelf.run(r, 1), 1);
        m_sum += kl * kl + kr * kr;
        ++m_stepFrames;
        m_peak = std::max({m_peak, std::fabs(l), std::fabs(r)});
        ++m_frames;
        if (m_frames == m_stepEnd)
            closeStep();
        if (m_frames == m_peakEnd)
            closePeak();
    }
}

void Analyser::closeStep()
{
    m_energy.push_back(m_sum / double(m_stepFrames));
    m_sum = 0;
    m_stepFrames = 0;
    m_stepEnd = int64_t(m_energy.size() + 1) * m_rate * kStepMs / 1000;
}

void Analyser::closePeak()
{
    m_peaks.push_back(m_peak);
    m_peak = 0;
    m_peakEnd = int64_t(m_peaks.size() + 1) * m_rate * kPeakMs / 1000;
}

Analysis Analyser::finish(bool complete) const
{
    std::vector<double> energy = m_energy;
    if (m_stepFrames > 0)
        energy.push_back(m_sum / double(m_stepFrames));
    std::vector<float> peaks = m_peaks;
    if (m_frames > int64_t(peaks.size()) * m_rate * kPeakMs / 1000)
        peaks.push_back(m_peak);

    Analysis a;
    for (float peak : peaks) a.samplePeak = std::max(a.samplePeak, peak);
    a.durationMs = durationMs();
    a.complete = complete;
    const auto steps = std::ptrdiff_t(energy.size());
    a.momentary.resize(size_t(steps));
    for (std::ptrdiff_t k = 0; k < steps; ++k)
        a.momentary[size_t(k)] = quantize(lufs(meanOf(energy, k, k + kBlockSteps)));

    // Integrated: the 400 ms blocks over the absolute gate, then over the relative one.
    std::vector<double> blocks;
    for (std::ptrdiff_t k = 0; k + kBlockSteps <= steps; ++k)
        blocks.push_back(meanOf(energy, k, k + kBlockSteps));
    if (blocks.empty() && steps > 0)
        blocks.push_back(meanOf(energy, 0, steps)); // shorter than a block
    const auto gated = [&blocks](double gate) {
        double sum = 0;
        std::ptrdiff_t count = 0;
        for (const double z : blocks) {
            if (lufs(z) > kFloor && lufs(z) > gate) {
                sum += z;
                ++count;
            }
        }
        return count ? lufs(sum / double(count)) : double(kFloor);
    };
    const double absolute = gated(kFloor);
    a.loudness = float(std::max(double(kFloor), gated(absolute - kRelativeGate)));

    const auto loud = [](float peak) { return peak >= kSilentPeak; };
    const auto first = std::find_if(peaks.begin(), peaks.end(), loud);
    a.soundStartMs = first == peaks.end() ? a.durationMs : int64_t(first - peaks.begin()) * kPeakMs;
    const auto last = std::find_if(peaks.rbegin(), peaks.rend(), loud);
    a.soundEndMs = last == peaks.rend()
                       ? a.soundStartMs
                       : std::min(a.durationMs, int64_t(peaks.rend() - last) * kPeakMs);
    if (complete && a.soundEndMs > a.soundStartMs)
        a.fadeStartMs = findFade(energy, a);
    a.rhythm = findRhythm(m_rhythm.features());
    const auto& features = m_rhythm.features();
    a.startKey =
        findKey(features, double(a.soundStartMs), double(a.soundStartMs + Analysis::kKeyMs));
    if (complete)
        a.endKey = findKey(features, double(a.soundEndMs - Analysis::kKeyMs), double(a.soundEndMs));
    return a;
}

float Analysis::momentaryAt(int64_t ms) const
{
    const int64_t index = ms / kStepMs;
    if (ms < 0 || index >= int64_t(momentary.size()))
        return kFloor;
    return kFloor + float(momentary[size_t(index)]) / 2;
}

float Analysis::loudnessOver(int64_t fromMs, int64_t toMs) const
{
    double sum = 0;
    std::ptrdiff_t count = 0;
    for (int64_t at = std::max<int64_t>(0, fromMs); at < toMs; at += kStepMs) {
        const float level = momentaryAt(at);
        sum += level > kFloor ? meanSquare(level) : 0;
        ++count;
    }
    return count ? float(std::max(lufs(sum / double(count)), double(kFloor))) : kFloor;
}

int64_t Analysis::fadedBy(float db) const
{
    if (fadeStartMs < 0)
        return -1;
    const float from = loudnessOver(fadeStartMs - 3000, fadeStartMs);
    for (int64_t at = fadeStartMs; at < soundEndMs; at += kStepMs)
        if (momentaryAt(at) <= from - db)
            return at;
    return soundEndMs;
}

} // namespace cirrus::media::automix
