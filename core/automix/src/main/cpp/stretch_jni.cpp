#include <jni.h>
#include <cstdint>
#include <memory>
#include "stretch_stream.h"

static void failure(JNIEnv *env, const char *message) {
    env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), message);
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_seasonyuu_fnmusic_core_automix_NativeTimeStretch_create(JNIEnv *env, jobject, jint channels, jint rate) {
    try { return reinterpret_cast<jlong>(new StretchStream(channels, rate)); }
    catch (const std::exception &e) { failure(env, e.what()); return 0; }
}
extern "C" JNIEXPORT jint JNICALL
Java_com_seasonyuu_fnmusic_core_automix_NativeTimeStretch_latency(JNIEnv *, jobject, jlong handle, jboolean output) {
    auto *stream = reinterpret_cast<StretchStream *>(handle);
    return output ? stream->outputLatency() : stream->inputLatency();
}
extern "C" JNIEXPORT void JNICALL
Java_com_seasonyuu_fnmusic_core_automix_NativeTimeStretch_prime(JNIEnv *env, jobject, jlong handle, jfloatArray data, jint frames, jdouble rate) {
    auto *stream = reinterpret_cast<StretchStream *>(handle);
    if (frames < 0 || frames > 32768 || env->GetArrayLength(data) < frames * stream->channels) { failure(env, "prime size"); return; }
    try {
        std::vector<float> input(frames * stream->channels);
        env->GetFloatArrayRegion(data, 0, static_cast<jsize>(input.size()), input.data());
        if (env->ExceptionCheck()) return;
        stream->prime(input.data(), frames, rate);
    } catch (const std::exception &e) { failure(env, e.what()); }
}
extern "C" JNIEXPORT void JNICALL
Java_com_seasonyuu_fnmusic_core_automix_NativeTimeStretch_process(JNIEnv *env, jobject, jlong handle, jfloatArray data, jint inFrames, jfloatArray target, jint outFrames, jboolean flush) {
    auto *stream = reinterpret_cast<StretchStream *>(handle);
    if (inFrames < 0 || inFrames > 32768 || outFrames < 0 || outFrames > 32768 ||
        env->GetArrayLength(data) < inFrames * stream->channels || env->GetArrayLength(target) < outFrames * stream->channels) {
        failure(env, "process size"); return;
    }
    try {
        std::vector<float> input(inFrames * stream->channels), output(outFrames * stream->channels);
        env->GetFloatArrayRegion(data, 0, static_cast<jsize>(input.size()), input.data());
        if (env->ExceptionCheck()) return;
        stream->render(input.data(), inFrames, output.data(), outFrames, flush);
        env->SetFloatArrayRegion(target, 0, static_cast<jsize>(output.size()), output.data());
    } catch (const std::exception &e) { failure(env, e.what()); }
}
extern "C" JNIEXPORT void JNICALL
Java_com_seasonyuu_fnmusic_core_automix_NativeTimeStretch_destroy(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<StretchStream *>(handle);
}
