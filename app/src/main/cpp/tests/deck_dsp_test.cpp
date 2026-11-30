#define FEEDTUNE_REFERENCE_NO_MAIN
#include "reference_test.cpp"
#include "deck_dsp.h"
#include "android_audio.h"
#include <numeric>
int main() {
    constexpr int rate=22050;
    const auto a=analyse(groove(rate,125,40,.5),rate);
    const auto b=analyse(groove(rate,125,24,.5),rate,false);
    const auto p=feedtune::androidPlan({}, {a.durationMs,false,&a},0,{b.durationMs,false,&b},false);
    QCOMPARE(p.style,Style::BeatMix);QVERIFY(p.onBeat);QCOMPARE(p.bars,16);
    const double beat=60000/125.0;
    const double landing=p.outMs+(500-p.inMs);
    const double phase=std::fmod(landing-500,4*beat);
    const double error=std::min(phase,4*beat-phase);
    QVERIFY(error<5);
    // Android may miss the first scheduled start while a decoder is preparing.
    // Replan with real preparation lead: retain a shorter beat mix on future bars,
    // rather than permanently blocking this next item or pretending it is a source error.
    const auto retry=feedtune::androidPlan({}, {a.durationMs,false,&a},p.outMs+1300,
        {b.durationMs,false,&b},false);
    QCOMPARE(retry.style,Style::BeatMix);QVERIFY(retry.onBeat);
    QVERIFY(retry.bars<p.bars);QVERIFY(retry.outMs>=p.outMs+1700);
    const double retryPhase=std::fmod(retry.outMs-p.inMs,4*beat);
    const double retryError=std::min(retryPhase,4*beat-retryPhase);
    QVERIFY(retryError<5);
    auto wire=feedtune::planWire(p);
    auto back=feedtune::readPlan(wire);QVERIFY(back);
    QCOMPARE(back->style,Style::BeatMix);QCOMPARE(back->bars,p.bars);
    for(double t=0;t<p.overlapMs/1000.0;t+=.0013) {
        QCOMPARE(p.bassCutIn.at(t),back->bassCutIn.at(t));
        QCOMPARE(p.bassCutOut.at(t),back->bassCutOut.at(t));
        QCOMPARE(p.gainIn.at(t),back->gainIn.at(t));
    }
    // A real per-deck bass swap, not merely the planner: at its beginning the
    // incoming 60 Hz bass is cut; after the middle downbeat it passes.
    Plan bassPlan; bassPlan.overlapMs=2000;
    bassPlan.gainIn=Automation(1);bassPlan.gainOut=Automation(0);
    bassPlan.bassCutIn.add(0,1).add(.94,1).add(1,0);
    const auto tone=sine(rate,2,.25,60);
    std::vector<float> rendered(tone.size());
    feedtune::DeckDsp bass(bassPlan,true,rate);
    bass.process(tone.data(),rendered.data(),rate*2,0);
    const auto rms=[&](double from,double to) {
        double energy=0;size_t count=0;
        for(size_t i=size_t(from*rate)*2;i<size_t(to*rate)*2;++i){energy+=rendered[i]*rendered[i];++count;}
        return std::sqrt(energy/double(count));
    };
    const double before=rms(.25,.75),after=rms(1.25,1.75);
    QVERIFY(before/after<.05);QVERIFY(after>.15);
    // Swept output and delayed echo run as PCM and persist over zero input / EOF.
    Plan echo;echo.style=Style::FilterOut;echo.overlapMs=500;echo.gainOut=Automation(0);echo.gainIn=Automation(0);
    echo.echoMs=100;echo.echoFeedback=.5;
    echo.echoSend.add(0,1).add(.001,1).add(.002,0);
    std::vector<float> impulse(1000,0),wet(1000);impulse[0]=impulse[1]=.5;
    feedtune::DeckDsp e(echo,false,1000);e.process(impulse.data(),wet.data(),50,0);
    e.process(nullptr,wet.data()+100,450,50);
    QCOMPARE(wet[200],.5f);QCOMPARE(wet[400],.25f);QCOMPARE(wet[600],.125f);
    const auto shifted=sine(rate,1,.2,2000);
    Plan sweep;sweep.overlapMs=1000;sweep.gainOut=Automation(1);sweep.gainIn=Automation(0);
    sweep.sweepOut.add(0,20).add(1,1500);
    feedtune::DeckDsp whole(sweep,false,rate),pieces(sweep,false,rate);
    std::vector<float> x(shifted.size()),y(shifted.size());
    whole.process(shifted.data(),x.data(),rate,0);
    for(int pos=0;pos<rate;pos+=127) {
        auto n=std::min(127,rate-pos);pieces.process(shifted.data()+pos*2,y.data()+pos*2,n,pos);
    }
    for(size_t i=0;i<x.size();++i)QVERIFY(std::abs(x[i]-y[i])<1e-6);
    // A genuine filter-out plan survives the Android boundary at incompatible tempos.
    const auto c=analyse(groove(rate,125.6,24,.5),rate,false);
    const auto filtered=feedtune::androidPlan({}, {a.durationMs,false,&a},0,{c.durationMs,false,&c},false);
    QCOMPARE(filtered.style,Style::FilterOut);QVERIFY(filtered.echoMs>470 && filtered.echoMs<490);
    QVERIFY(!filtered.sweepOut.empty());QVERIFY(filtered.inDelayMs>0);
    std::cout << "beatmix_retained,bars," << p.bars << ",planned_alignment_error_ms," << error
        << ",bass_before_rms," << before << ",bass_after_rms," << after
        << ",filterout_retained,1,echo_ms," << filtered.echoMs
        << ",rescheduled_bars," << retry.bars << ",rescheduled_alignment_error_ms," << retryError << "\n";
}
