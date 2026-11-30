#include "android_audio.h"
#include <cmath>
#include <iostream>
#include <stdexcept>
using namespace cirrus::media::automix;
#define CHECK(v) do { if(!(v)) throw std::runtime_error(#v); } while(0)
int main() {
    Analysis a; a.complete=true;a.durationMs=200000;a.loudness=-16;a.samplePeak=.75;
    a.soundStartMs=1000;a.soundEndMs=198000;a.startKey={0,false,.3};a.endKey=a.startKey;
    a.momentary.assign(2000,108);a.rhythm.bpm=125;
    auto encoded=feedtune::encode(a);auto b=feedtune::decode(encoded);
    CHECK(b && b->durationMs==a.durationMs && b->samplePeak==a.samplePeak && b->momentary==a.momentary);
    for(size_t n=0;n<encoded.size();++n) CHECK(!feedtune::decode(std::span(encoded.data(),n)));
    auto corrupt=encoded;corrupt[0]^=1;CHECK(!feedtune::decode(corrupt));
    for(int seconds=1;seconds<=12;++seconds) {
        const auto p=feedtune::androidPlan({TransitionMode::Crossfade,seconds*1000}, {200000},0,{180000},false);
        CHECK(p.overlapMs==seconds*1000 && p.outMs+p.overlapMs==200000);
        for(double t=0;t<=p.overlapMs/1000.0;t+=.013) {
            auto x=p.gainOut.at(t),y=p.gainIn.at(t);CHECK(std::abs(x*x+y*y-1)<.001);
        }
    }
    CHECK(feedtune::androidPlan({}, {200000},0,{180000},true).style==Style::Gapless);
    CHECK(feedtune::androidPlan({}, {200000},199900,{180000},false).style==Style::Gapless);
    a.loudness=std::nanf(""); CHECK(!feedtune::decode(feedtune::encode(a)));
    std::cout << "PASS codec bounds, all 12 durations, equal power, repeat, late seek, corrupt data\n";
}
