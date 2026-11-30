// Assertions and fixtures adapted from CirrusMusic/tests/unit/automix_test.cpp (MIT).
#include "cirrus/analysis.h"
#include "cirrus/transition.h"
#include <algorithm>
#include <cmath>
#include <random>
#include <iostream>
#include <stdexcept>
#include <type_traits>
using namespace cirrus::media::automix;
#define QVERIFY(x) do { if (!(x)) throw std::runtime_error(#x); } while (0)
template<class A,class B> bool equal(const A& a, const B& b) {
    if constexpr(std::is_floating_point_v<A> || std::is_floating_point_v<B>) return std::abs(a-b)<1e-5;
    else return a==b;
}
#define QCOMPARE(a,b) QVERIFY(equal((a),(b)))
// Synthetic signals, interleaved stereo.
std::vector<float> sine(int rate, double seconds, double amplitude, double hz = 1000)
{
    std::vector<float> out(size_t(rate * seconds) * 2);
    for (size_t i = 0; i < out.size() / 2; ++i)
        out[i * 2] = out[i * 2 + 1] = float(amplitude * std::sin(2 * M_PI * hz * double(i) / rate));
    return out;
}

std::vector<float> silence(int rate, double seconds)
{
    return std::vector<float>(size_t(rate * seconds) * 2, 0.0f);
}

// `seconds` of a sine fading out by `dbPerSecond` from `amplitude`.
std::vector<float> fading(int rate, double seconds, double amplitude, double dbPerSecond)
{
    auto out = sine(rate, seconds, amplitude);
    for (size_t i = 0; i < out.size() / 2; ++i) {
        const auto gain = float(std::pow(10.0, -dbPerSecond * double(i) / rate / 20));
        out[i * 2] *= gain;
        out[i * 2 + 1] *= gain;
    }
    return out;
}

// A drum groove with chords: `bars` bars of 4/4 at `bpm` after `leadIn` seconds of silence,
// a kick on 1 and 3 (on every beat `fourOnTheFloor`), a snare on 2 and 4, a hi-hat on every
// eighth and a triad held through each bar (C, G, Am, F). Beat i at leadIn + i · 60 / bpm,
// times `drift` per beat (a band slowing down: above 1).
std::vector<float> groove(int rate, double bpm, int bars, double leadIn = 0,
                          bool fourOnTheFloor = false, double drift = 1, int transpose = 0)
{
    std::vector<double> beats;
    double at = leadIn, beat = 60 / bpm;
    for (int i = 0; i <= bars * 4; ++i, at += beat, beat *= drift)
        beats.push_back(at);
    std::vector<float> out(size_t((beats.back() + 1) * rate) * 2, 0.0f);
    std::mt19937 random(7);
    std::uniform_real_distribution<float> noise(-1, 1);
    const auto add = [&](double start, double seconds, const auto& sample) {
        const auto first = std::ptrdiff_t(start * rate);
        const auto count = std::ptrdiff_t(seconds * rate);
        for (std::ptrdiff_t i = 0; i < count && (first + i) * 2 + 1 < std::ptrdiff_t(out.size()); ++i) {
            const float v = sample(double(i) / rate);
            out[size_t(first + i) * 2] += v;
            out[size_t(first + i) * 2 + 1] += v;
        }
    };
    const auto kick = [&](double t) {
        const double phase = 2 * M_PI * (50 * t + 100 * 0.03 * (1 - std::exp(-t / 0.03)));
        return float(0.6 * std::exp(-t / 0.08) * std::sin(phase));
    };
    const auto snare = [&](double t) {
        return float(0.3 * noise(random) * std::exp(-t / 0.05) +
                     0.2 * std::sin(2 * M_PI * 190 * t) * std::exp(-t / 0.04));
    };
    float previous = 0;
    const auto hat = [&](double t) {
        const float n = noise(random), high = n - previous;
        previous = n;
        return float(0.08 * high * std::exp(-t / 0.01));
    };
    const int chords[4][3] = {{60, 64, 67}, {55, 59, 62}, {57, 60, 64}, {53, 57, 60}};
    for (int bar = 0; bar < bars; ++bar) {
        const double start = beats[size_t(bar) * 4], end = beats[size_t(bar) * 4 + 4];
        for (const int note : chords[bar % 4]) {
            const double hz = 440 * std::pow(2.0, (note + transpose - 69) / 12.0);
            add(start, end - start, [&](double t) {
                const double envelope = std::min({1.0, t / 0.02, (end - start - t) / 0.02});
                return float(0.06 * envelope * std::sin(2 * M_PI * hz * t));
            });
        }
        for (int b = 0; b < 4; ++b) {
            const double t = beats[size_t(bar) * 4 + size_t(b)];
            const double next = beats[size_t(bar) * 4 + size_t(b) + 1];
            if (fourOnTheFloor || b % 2 == 0)
                add(t, 0.15, kick);
            if (b % 2 == 1)
                add(t, 0.15, snare);
            add(t, 0.03, hat);
            add((t + next) / 2, 0.03, hat);
        }
    }
    return out;
}
// Where groove() puts its beats.
std::vector<double> grooveBeats(double bpm, int bars, double leadIn = 0, double drift = 1)
{
    std::vector<double> beats;
    double at = leadIn, beat = 60 / bpm;
    for (int i = 0; i < bars * 4; ++i, at += beat, beat *= drift)
        beats.push_back(at * 1000);
    return beats;
}
// How far each found beat is from the nearest true one, ms: the mean, and the worst.
std::pair<double, double> beatErrors(const std::vector<float>& found,
                                     const std::vector<double>& truth)
{
    double sum = 0, worst = 0;
    for (const float b : found) {
        double nearest = 1e9;
        for (const double t : truth)
            nearest = std::min(nearest, std::fabs(double(b) - t));
        sum += nearest;
        worst = std::max(worst, nearest);
    }
    return {found.empty() ? 1e9 : sum / double(found.size()), worst};
}

std::vector<float> operator+(std::vector<float> a, const std::vector<float>& b)
{
    a.insert(a.end(), b.begin(), b.end());
    return a;
}

Analysis analyse(const std::vector<float>& audio, int rate, bool complete = true)
{
    Analyser analyser(rate);
    const auto frames = std::ptrdiff_t(audio.size() / 2);
    for (std::ptrdiff_t at = 0; at < frames; at += 2048) // in a decoder's chunks
        analyser.add(audio.data() + at * 2, std::min<std::ptrdiff_t>(2048, frames - at));
    return analyser.finish(complete);
}

// An analysis as the planner sees it: sound over [start, end) at `level`, opening (its
// first 2 s) at `opening`.
Analysis made(int64_t durationMs, int64_t start, int64_t end, float level = -10, float opening = -20)
{
    Analysis a;
    a.durationMs = durationMs;
    a.complete = true;
    a.loudness = level;
    a.soundStartMs = start;
    a.soundEndMs = end;
    const auto step = [](float lufs) { return uint8_t((lufs - Analysis::kFloor) * 2); };
    for (int64_t at = 0; at < durationMs; at += Analysis::kStepMs) {
        const bool sounding = at >= start && at < end;
        a.momentary.push_back(step(!sounding           ? Analysis::kFloor
                                   : at < start + 2000 ? opening
                                                       : level));
    }
    return a;
}


void fadesKeepThePower()
    {
        const auto out = Automation::fadeOut(1, 4);
        const auto in = Automation::fadeIn(1, 4);
        QCOMPARE(out.at(0), 1.0f);
        QCOMPARE(in.at(0), 0.0f);
        QCOMPARE(out.at(5), 0.0f);
        QCOMPARE(in.at(9), 1.0f);
        for (double t = 1; t <= 5; t += 0.037) {
            const double power = std::pow(out.at(t), 2) + std::pow(in.at(t), 2);
            QVERIFY(std::abs(power - 1) < 1e-3);
        }
        QVERIFY(std::abs(out.at(3) - float(std::sqrt(0.5))) < 1e-3);
        Automation steps;
        steps.add(0, 0).add(2, 1).add(2, 0.5f);
        QCOMPARE(steps.at(1), 0.5f);
        QCOMPARE(steps.at(2), 0.5f); // the jump
        QCOMPARE(steps.at(3), 0.5f);
        QCOMPARE(Automation().at(1), 1.0f);
    }
void plansACrossfade()
    {
        const Settings crossfade{TransitionMode::Crossfade, 8000};
        const auto p = plan(crossfade, {200000}, 10000, {180000}, false);
        QCOMPARE(p.style, Style::Crossfade);
        QCOMPARE(p.reason, Reason::Setting);
        QCOMPARE(p.overlapMs, 8000);
        QCOMPARE(p.outMs, 192000);
        QCOMPARE(p.inMs, 0);
        QCOMPARE(p.switchMs, 4000);
        QCOMPARE(p.gainOut.at(0), 1.0f);
        QCOMPARE(p.gainIn.at(8), 1.0f);
        // The smart mode crossfades until the analysis comes.
        const auto smart = plan({TransitionMode::Smart, 1000}, {200000}, 0, {180000}, false);
        QCOMPARE(smart.overlapMs, 6000);
        QCOMPARE(smart.reason, Reason::NoAnalysis);
    }
void fallsBackToGapless()
    {
        const Settings crossfade{TransitionMode::Crossfade, 8000};
        const auto gapless = [](const Plan& p, Reason reason) {
            return p.style == Style::Gapless && p.overlapMs == 0 && p.reason == reason;
        };
        QVERIFY(gapless(plan({TransitionMode::Gapless, 8000}, {200000}, 0, {180000}, false),
                        Reason::Setting));
        QVERIFY(gapless(plan(crossfade, {200000, true}, 0, {180000}, false), Reason::Preview));
        QVERIFY(gapless(plan(crossfade, {200000}, 0, {180000, true}, false), Reason::Preview));
        QVERIFY(gapless(plan(crossfade, {200000}, 0, {200000}, true), Reason::SameFile));
        QVERIFY(gapless(plan(crossfade, {200000}, 0, {0}, false), Reason::NoDuration));
        // Short tracks: a third of the shorter one at most.
        QCOMPARE(plan(crossfade, {9000}, 0, {180000}, false).overlapMs, 3000);
        QVERIFY(gapless(plan(crossfade, {2400}, 0, {180000}, false), Reason::NoRoom));
        // Near the end already (a seek there): what is left, or nothing.
        const auto late = plan(crossfade, {200000}, 196000, {180000}, false);
        QCOMPARE(late.style, Style::Crossfade);
        QCOMPARE(late.overlapMs, 200000 - 196000 - kStartMarginMs);
        QCOMPARE(late.outMs + late.overlapMs, 200000);
        QVERIFY(gapless(plan(crossfade, {200000}, 199000, {180000}, false), Reason::NoRoom));
    }
void beatsAreMixedOnTheBeat()
    {
        // Both 125 BPM and steady, A ending at full: 16 bars of B's start over A's last 16,
        // their beats and bar lines together, the bass swapped in the middle.
        const int rate = 22050;
        const auto a = analyse(groove(rate, 125, 40, 0.5), rate);
        const auto b = analyse(groove(rate, 125, 24, 0.5), rate, false);
        const Track out{a.durationMs, false, &a}, in{b.durationMs, false, &b};
        const Plan p = plan({}, out, 0, in, false);
        QCOMPARE(p.style, Style::BeatMix);
        QCOMPARE(p.bars, 16);
        const double beat = 60000 / 125.0;
        QVERIFY(std::fabs(double(p.overlapMs) - 64 * beat) < 30);
        // B's first beat (at 0.5 s) lands on one of A's bar lines, 16 bars before its end.
        const double barLine = double(p.outMs) + (500 - double(p.inMs));
        const double intoBar = std::fmod(barLine - 500, 4 * beat);
        QVERIFY(std::min(intoBar, 4 * beat - intoBar) < 5);
        QVERIFY(std::fabs(double(p.switchMs) - 32 * beat) < 5);
        QCOMPARE(p.bassCutIn.at(0), 1.0f);
        QCOMPARE(p.bassCutIn.at(double(p.switchMs) / 1000 + 0.01), 0.0f);
        QCOMPARE(p.bassCutOut.at(double(p.switchMs) / 1000 + 0.01), 1.0f);
    }
void aFadeOutEndsOnTheBeat()
    {
        // A fades out over its last 10 s (3 dB a second): still a natural end, but B's first
        // bar line comes on one of A's.
        const int rate = 22050;
        auto audio = groove(rate, 125, 40, 0.5);
        const auto frames = std::ptrdiff_t(audio.size() / 2);
        const auto fadeFrom = frames - std::ptrdiff_t(11 * rate); // the groove has 1 s of silence after
        for (std::ptrdiff_t i = fadeFrom; i < frames; ++i) {
            const auto gain = float(std::pow(10.0, -3.0 * double(i - fadeFrom) / rate / 20));
            audio[size_t(i) * 2] *= gain;
            audio[size_t(i) * 2 + 1] *= gain;
        }
        const auto a = analyse(audio, rate);
        const auto b = analyse(groove(rate, 125, 24, 0.5), rate, false);
        QVERIFY(a.fadeStartMs >= 0);
        const Plan p = plan({}, {a.durationMs, false, &a}, 0, {b.durationMs, false, &b}, false);
        QCOMPARE(p.style, Style::NaturalEnd);
        QVERIFY(p.onBeat);
        const double beat = 60000 / 125.0;
        const double barLine = double(p.outMs) + (500 - double(p.inMs)); // B's first beat
        const double intoBar = std::fmod(barLine - 500, 4 * beat);
        QVERIFY(std::min(intoBar, 4 * beat - intoBar) < 5);
        QVERIFY(std::fabs(double(p.outMs) - double(a.fadedBy(20))) < 2 * beat);
    }
void singingStaysApartOnTheBeat()
    {
        // A sings until 6 bars before its end: done by the middle of 8 bars, not of 16.
        const int rate = 22050;
        const auto a = analyse(groove(rate, 125, 40, 0.5), rate);
        const auto b = analyse(groove(rate, 125, 24, 0.5), rate, false);
        const double beat = 60000 / 125.0;
        const auto lastLine = int64_t(500 + (40 - 6) * 4 * beat);
        const Track out{a.durationMs, false, &a, {{lastLine - 3000, lastLine}}};
        const Plan p = plan({}, out, 0, {b.durationMs, false, &b}, false);
        QCOMPARE(p.style, Style::BeatMix);
        QCOMPARE(p.bars, 8);
        QVERIFY(double(p.outMs) + double(p.switchMs) > double(lastLine));
    }
void findsTheKey()
    {
        // The groove's chords, C G Am F: C major, at both ends; two semitones up, D major.
        const int rate = 22050;
        for (const int transpose : {0, 2}) {
            const auto a = analyse(groove(rate, 125, 24, 0.5, false, 1, transpose), rate);
            for (const Key& key : {a.startKey, a.endKey}) {
                QCOMPARE(key.tonic, transpose);
                QVERIFY(!key.minor);
                QVERIFY(key.confidence >= 0.1f);
            }
        }
        // A minor (Am Dm E Am, the E with its G sharp), from pitch classes alone.
        RhythmFeatures f;
        f.chromaFrameMs = 100;
        const int chords[4][3] = {{9, 0, 4}, {2, 5, 9}, {4, 8, 11}, {9, 0, 4}};
        for (int i = 0; i < 200; ++i) {
            std::array<float, 12> classes{};
            for (const int pitch : chords[(i / 25) % 4])
                classes[size_t(pitch)] = pitch == chords[(i / 25) % 4][0] ? 1.0f : 0.6f;
            f.chroma.push_back(classes);
        }
        const Key key = findKey(f, 0, 20000);
        QCOMPARE(key.tonic, 9);
        QVERIFY(key.minor);
        QVERIFY(!findKey(f, 0, 3000).valid()); // too short to tell
    }
void anOutroCrossfadeIsOnTheBeat()
    {
        // Both 125 BPM and steady, but A sings until a bar and a half before its end (no
        // beat mix) and ends quieter (no filter out): the crossfade after its singing, with
        // B's first beat on one of A's.
        const int rate = 22050;
        auto audio = groove(rate, 125, 40, 0.5);
        const double beat = 60000 / 125.0;
        const auto from = std::ptrdiff_t((0.5 + 39 * 4 * beat / 1000) * rate); // its last bar
        for (std::ptrdiff_t i = from; i < std::ptrdiff_t(audio.size() / 2); ++i) {
            audio[size_t(i) * 2] *= 0.4f; // −8 dB: no fade, not full either
            audio[size_t(i) * 2 + 1] *= 0.4f;
        }
        const auto a = analyse(audio, rate);
        const auto b = analyse(groove(rate, 125, 24, 0.5), rate, false);
        QVERIFY(a.fadeStartMs < 0);
        const auto lastLine = int64_t(500 + (40 - 1.5) * 4 * beat);
        const Track out{a.durationMs, false, &a, {{lastLine - 3000, lastLine}}};
        const Plan p = plan({}, out, 0, {b.durationMs, false, &b}, false);
        QCOMPARE(p.style, Style::Crossfade);
        QCOMPARE(p.reason, Reason::Outro);
        QVERIFY(p.onBeat);
        QVERIFY(p.outMs >= lastLine + 500);
        const double landing = double(p.outMs) + (500 - double(p.inMs)); // B's first beat
        const double intoBeat = std::fmod(landing - 500, beat);
        QVERIFY(std::min(intoBeat, beat - intoBeat) < 5);
    }
void aTrackerOnTheOffbeatsStillFindsTheClick()
    {
        // A fast punk beat (200 BPM: kicks on the beats, snares on the offbeats) with its
        // offbeats accented for a while: the tracker follows them there, half a beat off. It
        // was still made to a click: its beats are that grid, on the kicks.
        RhythmFeatures f;
        f.frameMs = 1000.0 * 128 / 11025;
        const double beat = 300, length = 90000;
        const auto n = size_t(length / f.frameMs);
        f.onset.assign(n, 0.0f);
        f.kick.assign(n, 0.0f);
        f.snare.assign(n, 0.0f);
        f.bass.assign(n, -60.0f);
        const auto frame = [&](double ms) { return size_t(std::lround(ms / f.frameMs)); };
        for (int i = 0; 500 + i * beat / 2 < length - 500; ++i) {
            const double t = 500 + i * beat / 2;
            // Most onsets off the beat in all: only the kicks say where it is.
            const bool accented = (t > 20000 && t < 45000) || (t > 55000 && t < 80000);
            f.onset[frame(t)] = i % 2 == 0 ? (accented ? 3.0f : 6.0f) : (accented ? 9.0f : 3.0f);
            (i % 2 == 0 ? f.kick : f.snare)[frame(t)] = 10.0f;
        }
        const Rhythm found = findRhythm(f, false);
        QVERIFY(!found.beats.empty());
        const Grid g = fitGrid(found.beats, 0, length);
        QVERIFY(g.inliers < 0.8); // it did slip
        const Rhythm r = findRhythm(f);
        QVERIFY(r.steady);
        QVERIFY(double(r.beats.size()) > 0.9 * (length - 1000) / (2 * beat));
        for (const float b : r.beats) {
            const double intoBeat = std::fmod(double(b) - 500 + 1000 * beat, beat);
            QVERIFY(std::min(intoBeat, beat - intoBeat) < 8);
        }
    }
void measuresLoudness()
    {
        // BS.1770: a 1 kHz sine 20 dB under full scale in both channels is −20 LUFS, at
        // any rate; silence is gated out.
        for (const int rate : {22050, 44100, 48000, 96000}) {
            const auto a = analyse(sine(rate, 5, 0.1), rate);
            QVERIFY(std::abs(a.loudness + 20) < 0.1f);
            // (The 400 ms blocks over the edge count: a little under; ungated, −24.8.)
            QVERIFY(std::abs(analyse(sine(rate, 5, 0.1) + silence(rate, 10), rate).loudness + 20) <
                    0.3f);
        }
        QCOMPARE(analyse(silence(44100, 2), 44100).loudness, Analysis::kFloor);
        const auto a = analyse(sine(44100, 2, 0.1) + sine(44100, 2, 0.01), 44100);
        QVERIFY(std::abs(a.momentaryAt(500) + 20) < 0.5f);
        QVERIFY(std::abs(a.momentaryAt(3000) + 40) < 0.5f);
        QVERIFY(std::abs(a.loudnessOver(2500, 3500) + 40) < 0.5f);
    }
void findsTheSilentEdges()
    {
        const int rate = 44100;
        const auto a = analyse(silence(rate, 1) + sine(rate, 2, 0.1) + silence(rate, 1.5), rate);
        QCOMPARE(a.durationMs, 4500);
        QVERIFY(std::abs(a.soundStartMs - 1000) <= 10);
        QVERIFY(std::abs(a.soundEndMs - 3000) <= 10);
        QCOMPARE(a.fadeStartMs, -1); // an abrupt end
        // All silence: no sound anywhere.
        const auto quiet = analyse(silence(rate, 2), rate);
        QCOMPARE(quiet.soundStartMs, quiet.soundEndMs);
    }
void findsAFadeOut()
    {
        // 20 s at −14 dBFS, then 6 dB a second down to silence.
        const int rate = 44100;
        const auto audio = sine(rate, 20, 0.2) + fading(rate, 10, 0.2, 6) + silence(rate, 1);
        const auto a = analyse(audio, rate);
        QVERIFY(a.fadeStartMs >= 19000 && a.fadeStartMs <= 21500);
        QVERIFY(std::abs(a.soundEndMs - 27700) < 300);
        const int64_t quieter = a.fadedBy(20); // about 20 / 6 s in
        QVERIFY(quieter > 22500 && quieter < 24500);
        // Only the start analysed: nothing about the end.
        QCOMPARE(analyse(audio, rate, false).fadeStartMs, -1);
        // A track that ends at full level doesn't fade.
        QCOMPARE(analyse(sine(rate, 30, 0.2), rate).fadeStartMs, -1);
    }
void aDriftingBandIsNotSteady()
    {
        // From 120 BPM down by 0.1 % a beat (8 % in 80 beats): locally still a grid, not
        // one for all of it.
        const Rhythm r = analyse(groove(44100, 120, 20, 0.5, false, 1.001), 44100).rhythm;
        QVERIFY(!r.steady);
        const auto [mean, worst] = beatErrors(r.beats, grooveBeats(120, 20, 0.5, 1.001));
        QVERIFY(worst < 25);
        QVERIFY(fitGrid(r.beats, 0, 1e9).inliers < 0.8);
        const Grid start = fitGrid(r.beats, 0, 8000);
        QVERIFY(start.inliers > 0.9);
    }
void aToneHasNoBeats()
    {
        const Rhythm r = analyse(sine(44100, 20, 0.2, 440), 44100).rhythm;
        QVERIFY(r.beats.empty() || r.strength < 0.2);
    }
void skipsTheSilenceAtTheEdges()
    {
        // 3 s of silence after the current track's sound, 1.5 s before the next one's: the
        // fixed crossfade ends where the sound does and starts the next at its first sound.
        const auto a = made(200000, 0, 197000), b = made(180000, 1500, 180000);
        const auto p = plan({TransitionMode::Crossfade, 6000}, {200000, false, &a}, 0,
                            {180000, false, &b}, false);
        QCOMPARE(p.style, Style::Crossfade);
        QCOMPARE(p.outMs, 197000 - 6000);
        QCOMPARE(p.inMs, 1500);
        QCOMPARE(p.overlapMs, 6000);
        // Without the next track's analysis the smart mode does the same with 6 s.
        const auto fallback = plan({}, {200000, false, &a}, 0, {180000}, false);
        QCOMPARE(fallback.reason, Reason::NoAnalysis);
        QCOMPARE(fallback.outMs, 197000 - 6000);
        QCOMPARE(fallback.inMs, 0);
    }
void aContinuousJointStaysGapless()
    {
        // Sound to the very end and from the very start: one piece, in either mode.
        const auto a = made(200000, 0, 200000), b = made(180000, 0, 180000);
        for (const auto mode : {TransitionMode::Smart, TransitionMode::Crossfade}) {
            const auto p = plan({mode, 6000}, {200000, false, &a}, 0, {180000, false, &b}, false);
            QCOMPARE(p.style, Style::Gapless);
            QCOMPARE(p.reason, Reason::Continuous);
        }
    }
void aFadeOutEndsNaturally()
    {
        const int rate = 44100;
        const auto a =
            analyse(sine(rate, 20, 0.2) + fading(rate, 10, 0.2, 6) + silence(rate, 1), rate);
        const auto b = made(180000, 800, 180000);
        const auto p = plan({}, {a.durationMs, false, &a}, 0, {180000, false, &b}, false);
        QCOMPARE(p.style, Style::NaturalEnd);
        QCOMPARE(p.reason, Reason::FadeOut);
        QCOMPARE(p.outMs, a.fadedBy(20)); // the next comes in once it is 20 dB down
        QCOMPARE(p.outMs + p.overlapMs, a.soundEndMs);
        QCOMPARE(p.inMs, 800);
        QCOMPARE(p.switchMs, 0);
        QCOMPARE(p.gainOut.at(0), 1.0f);
        QCOMPARE(p.gainIn.at(0.03), 1.0f); // at once, without a click
    }
void theCrossfadeStaysOutOfTheSinging()
    {
        // The current track's last line ends 5 s before its sound; the next one sings
        // from 4 s in, after a quiet intro from 1 s.
        auto a = made(200000, 0, 198000);
        const auto b = made(180000, 1000, 180000);
        Track out{200000, false, &a, {{180000, 193000}}};
        Track in{180000, false, &b, {{4000, 8000}}};
        auto p = plan({}, out, 0, in, false);
        QCOMPARE(p.style, Style::Crossfade);
        QCOMPARE(p.reason, Reason::Outro);
        QCOMPARE(p.overlapMs, 4000 - 500 - 1000); // up to half a second before the singing
        QCOMPARE(p.outMs, 198000 - p.overlapMs);
        QVERIFY(p.outMs >= 193000 + 500); // after the last line
        QCOMPARE(p.inMs, 1000);
        // An instrumental next track: as long as the outro has room for, 8 s at most.
        in.vocals.clear();
        p = plan({}, out, 0, in, false);
        QCOMPARE(p.overlapMs, 198000 - 193000 - 500);
        out.vocals.clear();
        QCOMPARE(plan({}, out, 0, in, false).overlapMs, 8000);
    }
void noRoomBetweenTheSingingIsShort()
    {
        // Singing to the end of one and from the start of the other: the shortest crossfade.
        const auto a = made(200000, 0, 198000), b = made(180000, 500, 180000);
        const Track out{200000, false, &a, {{190000, 197900}}};
        const Track in{180000, false, &b, {{600, 5000}}};
        const auto p = plan({}, out, 0, in, false);
        QCOMPARE(p.reason, Reason::Tight);
        QCOMPARE(p.overlapMs, kMinimumOverlapMs);
        QCOMPARE(p.outMs, 198000 - kMinimumOverlapMs);
    }
void aLoudOpeningComesInQuicker()
    {
        const auto a = made(200000, 0, 198000);
        const auto loud = made(180000, 0, 180000, -10, -11);
        const auto p = plan({}, {200000, false, &a}, 0, {180000, false, &loud}, false);
        QCOMPARE(p.overlapMs, 4000);
    }
#ifndef FEEDTUNE_REFERENCE_NO_MAIN
int main() {
  fadesKeepThePower(); std::cerr << "PASS fadesKeepThePower\n";
  plansACrossfade(); std::cerr << "PASS plansACrossfade\n";
  fallsBackToGapless(); std::cerr << "PASS fallsBackToGapless\n";
  beatsAreMixedOnTheBeat(); std::cerr << "PASS beatsAreMixedOnTheBeat\n";
  aFadeOutEndsOnTheBeat(); std::cerr << "PASS aFadeOutEndsOnTheBeat\n";
  singingStaysApartOnTheBeat(); std::cerr << "PASS singingStaysApartOnTheBeat\n";
  findsTheKey(); std::cerr << "PASS findsTheKey\n";
  anOutroCrossfadeIsOnTheBeat(); std::cerr << "PASS anOutroCrossfadeIsOnTheBeat\n";
  aTrackerOnTheOffbeatsStillFindsTheClick(); std::cerr << "PASS aTrackerOnTheOffbeatsStillFindsTheClick\n";
  measuresLoudness(); std::cerr << "PASS measuresLoudness\n";
  findsTheSilentEdges(); std::cerr << "PASS findsTheSilentEdges\n";
  findsAFadeOut(); std::cerr << "PASS findsAFadeOut\n";
  aDriftingBandIsNotSteady(); std::cerr << "PASS aDriftingBandIsNotSteady\n";
  aToneHasNoBeats(); std::cerr << "PASS aToneHasNoBeats\n";
  skipsTheSilenceAtTheEdges(); std::cerr << "PASS skipsTheSilenceAtTheEdges\n";
  aContinuousJointStaysGapless(); std::cerr << "PASS aContinuousJointStaysGapless\n";
  aFadeOutEndsNaturally(); std::cerr << "PASS aFadeOutEndsNaturally\n";
  theCrossfadeStaysOutOfTheSinging(); std::cerr << "PASS theCrossfadeStaysOutOfTheSinging\n";
  noRoomBetweenTheSingingIsShort(); std::cerr << "PASS noRoomBetweenTheSingingIsShort\n";
  aLoudOpeningComesInQuicker(); std::cerr << "PASS aLoudOpeningComesInQuicker\n";
}

#endif
