#include "deck_dsp.h"
#include <optional>
#include <cmath>
using namespace cirrus::media::automix;
namespace feedtune {
std::vector<double> planWire(const Plan& p) {
    std::vector<double> v{double(p.style),double(p.reason),double(p.outMs),double(p.inMs),double(p.overlapMs),
        double(p.switchMs),double(p.onBeat),double(p.harmony),double(p.inDelayMs),p.echoMs,p.echoFeedback,double(p.bars)};
    for(const auto* a:{&p.gainOut,&p.gainIn,&p.bassCutOut,&p.bassCutIn,&p.sweepOut,&p.echoSend}) a->appendWire(v);
    return v;
}
std::optional<Plan> readPlan(std::span<const double> v) {
    if(v.size()<18 || v.size()>8192) return {};
    for(double x:v)if(!std::isfinite(x))return {};
    if(v[0]<0 || v[0]>4 || v[4]<0 || v[4]>120000 || v[8]<0 || v[8]>v[4] ||
        v[9]<0 || v[9]>2000 || v[10]<0 || v[10]>.9) return {};
    Plan p;p.style=Style(int(v[0]));p.reason=Reason(int(v[1]));p.outMs=int64_t(v[2]);p.inMs=int64_t(v[3]);
    p.overlapMs=int64_t(v[4]);p.switchMs=int64_t(v[5]);p.onBeat=v[6]!=0;p.harmony=Harmony(int(v[7]));
    p.inDelayMs=int64_t(v[8]);p.echoMs=v[9];p.echoFeedback=float(v[10]);p.bars=int(v[11]);
    size_t i=12;
    for(auto* a:{&p.gainOut,&p.gainIn,&p.bassCutOut,&p.bassCutIn,&p.sweepOut,&p.echoSend}) {
        if(i>=v.size())return {};const double size=v[i++];
        if(size<0 || size>1024 || size!=std::floor(size) || size_t(size)>(v.size()-i)/2) return {};
        double previous=-1;
        for(size_t n=0;n<size_t(size);++n) {
            auto time=v[i++],value=v[i++];
            if(time<previous || time<0 || time>180 || std::abs(value)>20000)return {};
            a->add(time,float(value));previous=time;
        }
    }
    if(i!=v.size())return {};
    return p;
}
namespace {
Plan forDeck(Plan p,bool incoming) {
    if(incoming) {
        p.gainOut=Automation(0);p.bassCutOut=Automation();p.sweepOut=Automation();
        p.echoMs=0;p.echoFeedback=0;p.echoSend=Automation(0);
    } else { p.gainIn=Automation(0);p.bassCutIn=Automation(); }
    return p;
}
}
DeckDsp::DeckDsp(const Plan& p,bool incoming,int rate) : mixer(forDeck(p,incoming),rate),incoming(incoming),durationFrames(p.overlapMs*rate/1000) {
    silence.resize(4096*2,0);
}
void DeckDsp::process(const float* stereo,float* output,std::ptrdiff_t frames,int64_t offsetFrames) {
    mixer.setOffset(offsetFrames);
    for(std::ptrdiff_t at=0;at<frames;at+=4096) {
        const auto n=std::min<std::ptrdiff_t>(4096,frames-at);
        const auto* samples=stereo?stereo+2*at:silence.data();
        mixer.mix(incoming?silence.data():samples,incoming?samples:silence.data(),output+2*at,n);
        for(std::ptrdiff_t f=0;f<n;++f) {
            const auto time=offsetFrames+at+f;
            // Keep filter history warm, but ordinary playback outside the overlap is
            // untouched. Do not soft-limit an entire song merely because it is armed.
            if((!incoming && time<0) || (incoming && time>=durationFrames)) {
                output[(at+f)*2]=samples[f*2];output[(at+f)*2+1]=samples[f*2+1];
            } else if(!incoming && time>=durationFrames) {
                output[(at+f)*2]=output[(at+f)*2+1]=0;
            }
        }
    }
}
}
