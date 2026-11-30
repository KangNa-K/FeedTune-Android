#define FEEDTUNE_REFERENCE_NO_MAIN
#include "reference_test.cpp"
#include <iomanip>
int main() {
    std::cout << std::fixed << std::setprecision(6);
    for(int rate : {22050,44100,48000,96000}) {
        const auto a=analyse(sine(rate,5,.1),rate);
        std::cout << "stereo_1kHz_0.1," << rate << ",LUFS," << a.loudness
            << ",sample_peak," << a.samplePeak << "\n";
        QVERIFY(std::abs(a.loudness+20)<.1);
        QVERIFY(std::abs(a.samplePeak-.1)<.001);
    }
    const auto a=analyse(groove(22050,125,24,.5),22050);
    std::cout << "C_G_Am_F_groove,22050,BPM," << a.rhythm.bpm << ",start_key," << a.startKey.tonic
        << ",minor," << a.startKey.minor << ",confidence," << a.startKey.confidence
        << ",sound_start_ms," << a.soundStartMs << ",sound_end_ms," << a.soundEndMs << "\n";
    QVERIFY(std::abs(a.rhythm.bpm-125)<1);
    QCOMPARE(a.startKey.tonic,0);QVERIFY(!a.startKey.minor);
    const auto edges=analyse(silence(44100,1)+sine(44100,2,.1)+silence(44100,1.5),44100);
    std::cout << "silent_edges,44100,start_ms," << edges.soundStartMs << ",end_ms," << edges.soundEndMs << "\n";
    QVERIFY(std::abs(edges.soundStartMs-1000)<=10);QVERIFY(std::abs(edges.soundEndMs-3000)<=10);
}
