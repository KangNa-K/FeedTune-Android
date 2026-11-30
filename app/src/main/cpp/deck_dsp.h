#pragma once
#include "cirrus/mix.h"
#include <span>
#include <optional>
namespace feedtune {
std::vector<double> planWire(const cirrus::media::automix::Plan& p);
std::optional<cirrus::media::automix::Plan> readPlan(std::span<const double> values);
// Stateful per-deck execution of the original Cirrus Mixer. Its media-time offset is
// supplied by the audio processor's stream metadata, not the UI ticker or wall clock.
class DeckDsp {
public:
    DeckDsp(const cirrus::media::automix::Plan& p, bool incoming, int rate);
    void process(const float* stereo, float* output, std::ptrdiff_t frames, int64_t offsetFrames);
private:
    cirrus::media::automix::Mixer mixer;
    std::vector<float> silence;
    bool incoming;
    int64_t durationFrames;
};
}
