#include "android_audio.h"
#include "deck_dsp.h"
#include <jni.h>
#include <memory>
#include <algorithm>
using namespace cirrus::media::automix;
namespace {
std::vector<uint8_t> bytes(JNIEnv* e,jbyteArray a) {
    if(!a) return {};
    auto n=e->GetArrayLength(a); if(n>8*1024*1024) return {};
    std::vector<uint8_t> b(n);e->GetByteArrayRegion(a,0,n,reinterpret_cast<jbyte*>(b.data()));return b;
}
std::vector<Span> spans(JNIEnv* e,jlongArray a) {
    if(!a) return {}; auto n=e->GetArrayLength(a); if(n>20000 || n%2) return {};
    std::vector<jlong> v(n);e->GetLongArrayRegion(a,0,n,v.data()); std::vector<Span> out;
    for(int i=0;i<n;i+=2) if(v[i]>=0 && v[i+1]>v[i]) out.push_back({v[i],v[i+1]});
    return out;
}
jdoubleArray doubles(JNIEnv* e, const std::vector<double>& v) {
    auto out=e->NewDoubleArray(jsize(v.size())); if(out)e->SetDoubleArrayRegion(out,0,jsize(v.size()),v.data());return out;
}
}
extern "C" JNIEXPORT jlong JNICALL Java_cc_feedtune_android_playback_NativeAudio_create(JNIEnv*,jobject,jint rate) {
    if(rate<8000 || rate>192000) return 0;
    try { return reinterpret_cast<jlong>(new Analyser(rate)); } catch(...) { return 0; }
}
extern "C" JNIEXPORT void JNICALL Java_cc_feedtune_android_playback_NativeAudio_add(JNIEnv* e,jobject,jlong h,jfloatArray a,jint count) {
    if(!h || !a || count<0 || count>e->GetArrayLength(a)/2) return;
    // Copy a bounded chunk. Never pin the Java heap during FFT work.
    std::vector<float> v(size_t(count)*2); e->GetFloatArrayRegion(a,0,count*2,v.data());
    for(float& x:v) if(!std::isfinite(x))x=0;
    reinterpret_cast<Analyser*>(h)->add(v.data(),count);
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_cc_feedtune_android_playback_NativeAudio_finish(JNIEnv* e,jobject,jlong h,jboolean complete,jfloat peakScale) {
    if(!h)return nullptr;
    try {auto a=reinterpret_cast<Analyser*>(h)->finish(complete);
    a.samplePeak*=std::clamp(peakScale,1.0f,1.414214f);
    auto b=feedtune::encode(a); auto out=e->NewByteArray(jsize(b.size()));
    if(out)e->SetByteArrayRegion(out,0,jsize(b.size()),reinterpret_cast<const jbyte*>(b.data()));return out;}catch(...){return nullptr;}
}
extern "C" JNIEXPORT void JNICALL Java_cc_feedtune_android_playback_NativeAudio_destroy(JNIEnv*,jobject,jlong h) { delete reinterpret_cast<Analyser*>(h); }
extern "C" JNIEXPORT jdoubleArray JNICALL Java_cc_feedtune_android_playback_NativeAudio_summary(JNIEnv* e,jobject,jbyteArray a) {
    auto analysis=feedtune::decode(bytes(e,a));if(!analysis)return nullptr; const auto& x=*analysis;
    return doubles(e,{double(x.durationMs),double(x.complete),x.loudness,x.samplePeak,double(x.soundStartMs),double(x.soundEndMs),x.rhythm.bpm});
}
extern "C" JNIEXPORT jdoubleArray JNICALL Java_cc_feedtune_android_playback_NativeAudio_plan(JNIEnv* e,jobject,jint mode,jlong ms,jlong durationA,jlong durationB,jlong position,jbyteArray aa,jbyteArray bb,jlongArray va,jlongArray vb,jboolean same) {
    auto a=feedtune::decode(bytes(e,aa)), b=feedtune::decode(bytes(e,bb));
    Settings s{mode==1?TransitionMode::Crossfade:mode==2?TransitionMode::Smart:TransitionMode::Gapless,std::clamp<int64_t>(ms,1000,12000)};
    Track out{durationA,false,a?&*a:nullptr,spans(e,va)}, in{durationB,false,b?&*b:nullptr,spans(e,vb)};
    auto p=feedtune::androidPlan(s,out,position,in,same);
    return doubles(e,feedtune::planWire(p));
}

extern "C" JNIEXPORT jlong JNICALL Java_cc_feedtune_android_playback_NativeAudio_createDsp(JNIEnv* e,jobject,jdoubleArray wire,jboolean incoming,jint rate) {
    if(!wire || rate<8000 || rate>192000)return 0;
    auto n=e->GetArrayLength(wire);if(n>8192)return 0;
    try {
        std::vector<double> values(n);e->GetDoubleArrayRegion(wire,0,n,values.data());
        auto p=feedtune::readPlan(values);if(!p)return 0;
        return reinterpret_cast<jlong>(new feedtune::DeckDsp(*p,incoming,rate));
    }catch(...){return 0;}
}
extern "C" JNIEXPORT void JNICALL Java_cc_feedtune_android_playback_NativeAudio_processDsp(JNIEnv* e,jobject,jlong handle,jobject input,jobject output,jint frames,jint channels,jlong offset) {
    if(!handle || !output || frames<0 || channels<1 || channels>2)return;
    auto* src=input?static_cast<float*>(e->GetDirectBufferAddress(input)):nullptr;
    auto* dst=static_cast<float*>(e->GetDirectBufferAddress(output));
    if(!dst || e->GetDirectBufferCapacity(output)<int64_t(frames)*2*4 ||
        (input && (!src || e->GetDirectBufferCapacity(input)<int64_t(frames)*2*4)))return;
    reinterpret_cast<feedtune::DeckDsp*>(handle)->process(src,dst,frames,offset);
}
extern "C" JNIEXPORT void JNICALL Java_cc_feedtune_android_playback_NativeAudio_destroyDsp(JNIEnv*,jobject,jlong handle) {
    delete reinterpret_cast<feedtune::DeckDsp*>(handle);
}
