#include "android_audio.h"
#include <cstring>
#include <cmath>
#include <type_traits>
#include <limits>
#include <stdexcept>
using namespace cirrus::media::automix;
namespace feedtune {
namespace {
// Private, versioned on-device cache, no Qt wire compatibility. Bounds are checked
// before allocation; the endian marker rejects a cache from another architecture.
struct Writer {
    std::vector<uint8_t> bytes;
    template<class T> void scalar(T v) {
        static_assert(std::is_trivially_copyable_v<T>);
        const auto* p = reinterpret_cast<const uint8_t*>(&v);
        bytes.insert(bytes.end(), p, p + sizeof(T));
    }
    template<class T> void vector(const std::vector<T>& v) {
        scalar<uint32_t>(uint32_t(v.size()));
        for (T x : v) scalar(x);
    }
};
struct Reader {
    std::span<const uint8_t> bytes; size_t at=0;
    template<class T> T scalar() {
        if (sizeof(T) > bytes.size() - at) throw std::runtime_error("truncated cache");
        T v; std::memcpy(&v, bytes.data()+at, sizeof(T)); at+=sizeof(T); return v;
    }
    template<class T> std::vector<T> vector() {
        auto n=scalar<uint32_t>();
        if (n>1000000 || n > (bytes.size()-at)/sizeof(T)) throw std::runtime_error("oversize cache");
        std::vector<T> v; v.reserve(n);
        for (uint32_t i=0;i<n;++i) v.push_back(scalar<T>());
        return v;
    }
};
}
std::vector<uint8_t> encode(const Analysis& a) {
    Writer w; w.scalar<uint32_t>(0x46544132); w.scalar<uint32_t>(0x01020304);
    w.scalar(a.durationMs); w.scalar<uint8_t>(a.complete); w.scalar(a.loudness); w.scalar(a.samplePeak);
    w.scalar(a.soundStartMs); w.scalar(a.soundEndMs); w.scalar(a.fadeStartMs); w.vector(a.momentary);
    const auto& r=a.rhythm; w.scalar(r.bpm);w.scalar(r.strength);w.scalar<uint8_t>(r.steady);
    w.scalar<int32_t>(r.downbeat);w.scalar(r.barConfidence);
    w.vector(r.beats);w.vector(r.bass);w.vector(r.change);w.vector(r.accent);
    for (const auto& k : {a.startKey,a.endKey}) { w.scalar<int32_t>(k.tonic);w.scalar<uint8_t>(k.minor);w.scalar(k.confidence); }
    return w.bytes;
}
std::optional<Analysis> decode(std::span<const uint8_t> bytes) {
    try {
        Reader r{bytes}; if(r.scalar<uint32_t>()!=0x46544132 || r.scalar<uint32_t>()!=0x01020304) return {};
        Analysis a; a.durationMs=r.scalar<int64_t>();a.complete=r.scalar<uint8_t>()!=0;
        a.loudness=r.scalar<float>();a.samplePeak=r.scalar<float>();
        a.soundStartMs=r.scalar<int64_t>();a.soundEndMs=r.scalar<int64_t>();a.fadeStartMs=r.scalar<int64_t>();
        a.momentary=r.vector<uint8_t>(); auto& b=a.rhythm;
        b.bpm=r.scalar<float>();b.strength=r.scalar<float>();b.steady=r.scalar<uint8_t>()!=0;
        b.downbeat=r.scalar<int32_t>();b.barConfidence=r.scalar<float>();
        b.beats=r.vector<float>();b.bass=r.vector<float>();b.change=r.vector<float>();b.accent=r.vector<float>();
        for (Key* k : {&a.startKey,&a.endKey}) {
            k->tonic=r.scalar<int32_t>();k->minor=r.scalar<uint8_t>()!=0;k->confidence=r.scalar<float>();
            if(k->tonic < -1 || k->tonic > 11 || !std::isfinite(k->confidence)) return {};
        }
        if(r.at!=bytes.size() || a.durationMs<=0 || a.durationMs>24*60*60*1000LL ||
            !std::isfinite(a.loudness) || a.loudness < -70 || a.loudness>20 ||
            !std::isfinite(a.samplePeak) || a.samplePeak<0 || a.samplePeak>32 ||
            a.soundStartMs<0 || a.soundEndMs<a.soundStartMs || a.soundEndMs>a.durationMs ||
            b.downbeat<0 || b.downbeat>3 || !std::isfinite(b.bpm) || !std::isfinite(b.strength) ||
            b.bass.size()!=b.beats.size() || b.change.size()!=b.beats.size() || b.accent.size()!=b.beats.size() ||
            !std::is_sorted(b.beats.begin(),b.beats.end())) return {};
        for (float t : b.beats) if(!std::isfinite(t) || t<0 || t>a.durationMs+1000) return {};
        return a;
    } catch(...) { return {}; }
}
}
