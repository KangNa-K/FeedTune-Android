#pragma once
#include "cirrus/analysis.h"
#include "cirrus/transition.h"
#include <span>
namespace feedtune {
std::vector<uint8_t> encode(const cirrus::media::automix::Analysis& a);
std::optional<cirrus::media::automix::Analysis> decode(std::span<const uint8_t> bytes);
cirrus::media::automix::Plan androidPlan(const cirrus::media::automix::Settings& settings,
    const cirrus::media::automix::Track& out, int64_t position,
    const cirrus::media::automix::Track& in, bool sameFile);
}
