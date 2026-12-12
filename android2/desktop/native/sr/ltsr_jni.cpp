// ltsr: the phone's thermal SR (ncnn_upscaler.cpp) for the desktop app (ThermalSr.kt).
// Same contract: the scalar field in (the current one, then the ones before it for a
// multi-frame model), palette-mapped ARGB at 4x out, through the shared range guard
// (sr_core.h). ncnn runs on a Vulkan GPU — Intel, AMD, NVIDIA, whichever the user picks,
// the discrete one by default — or on the CPU when there is none.
#include <jni.h>

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

#include "gpu.h"
#include "net.h"
#include "row_pool.h"
#include "sr_core.h"

using namespace srcore;

namespace {

std::mutex g_err_mu;
std::string g_err;
void set_error(const std::string& e) { std::lock_guard lk(g_err_mu); g_err = e; }

struct Session {
    ncnn::Net net;
    int gpu = -1;                   // -1: the CPU
    std::string input = "data";     // data, or frames (v6)
    float prepMs = 0.f, netMs = 0.f, postMs = 0.f;
    std::vector<int32_t> argb;
    std::vector<float> gmin, gmax;  // range guard (sr_core.h)
    std::vector<int> tx0, tx1;
    std::vector<float> tfx;
};

/** The range guard + palette over [POST_BANDS] row bands at once: on the GPU path it is
 *  the biggest CPU step of a frame (8 ms of a 50 ms frame on a UHD 620, ~1.5 ms split). One
 *  pool for every session, so one run at a time ([g_post_mu]). */
constexpr int POST_BANDS = 4;
std::mutex g_post_mu;

template <class Px>
void postBands(Session* s, const float* o0, const float* o1, const float* o2, int w, int h,
               const Px* lut, Px* argb) {
    static RowPool* pool = new RowPool(POST_BANDS - 1);   // lives for the process, as frame_interp's
    guardTaps(s, w);
    const int oh = h * 4;
    std::lock_guard lk(g_post_mu);
    pool->run(POST_BANDS, [&](int i) {
        guardPaletteRows(s, o0, o1, o2, w, h, lut, argb, oh * i / POST_BANDS, oh * (i + 1) / POST_BANDS);
    });
}

std::string jstr(JNIEnv* env, jstring s) {
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string r(c);
    env->ReleaseStringUTFChars(s, c);
    return r;
}

const char* kind(int t) {
    switch (t) {
    case 0: return "discrete";
    case 1: return "integrated";
    case 2: return "virtual";
    default: return "cpu";
    }
}

}  // namespace

extern "C" {

/** The Vulkan devices, one "index\tname\tkind" each; empty without a Vulkan driver. */
JNIEXPORT jobjectArray JNICALL Java_com_magnity_desktop_ThermalSr_nativeGpus(JNIEnv* env, jclass) {
    int n = ncnn::get_gpu_count();
    jobjectArray a = env->NewObjectArray(n, env->FindClass("java/lang/String"), nullptr);
    for (int i = 0; i < n; i++) {
        const ncnn::GpuInfo& g = ncnn::get_gpu_info(i);
        std::string s = std::to_string(i) + "\t" + g.device_name() + "\t" + kind(g.type());
        env->SetObjectArrayElement(a, i, env->NewStringUTF(s.c_str()));
    }
    return a;
}

/** ncnn's pick: the first discrete GPU, else the first integrated one; -1 without any. */
JNIEXPORT jint JNICALL Java_com_magnity_desktop_ThermalSr_nativeDefaultGpu(JNIEnv*, jclass) {
    return ncnn::get_gpu_count() > 0 ? ncnn::get_default_gpu_index() : -1;
}

JNIEXPORT jstring JNICALL Java_com_magnity_desktop_ThermalSr_nativeLastError(JNIEnv* env, jclass) {
    std::lock_guard lk(g_err_mu);
    return env->NewStringUTF(g_err.c_str());
}

/** The model from [param] / [bin] on GPU [gpu] (-1: the CPU, [threads] of it); 0 on failure. */
JNIEXPORT jlong JNICALL Java_com_magnity_desktop_ThermalSr_nativeInit(
        JNIEnv* env, jclass, jstring jparam, jstring jbin, jint gpu, jint threads) {
    auto* s = new Session();
    const bool vk = gpu >= 0 && gpu < ncnn::get_gpu_count();
    s->net.opt.use_vulkan_compute = vk;
    if (vk) s->net.set_vulkan_device(gpu);
    s->net.opt.use_fp16_packed = true;
    s->net.opt.use_fp16_storage = true;
    s->net.opt.use_fp16_arithmetic = true;
    s->net.opt.num_threads = std::max(1, (int)threads);
    const std::string param = jstr(env, jparam), bin = jstr(env, jbin);
    int rc = s->net.load_param(param.c_str());
    if (rc == 0) rc = s->net.load_model(bin.c_str());
    if (rc != 0) {
        set_error("cannot load the model (" + param + "): " + std::to_string(rc));
        delete s;
        return 0;
    }
    s->gpu = vk ? (int)gpu : -1;
    if (!s->net.input_names().empty()) s->input = s->net.input_names()[0];
    return reinterpret_cast<jlong>(s);
}

JNIEXPORT void JNICALL Java_com_magnity_desktop_ThermalSr_nativeRelease(JNIEnv*, jclass, jlong h) {
    delete reinterpret_cast<Session*>(h);
}

/** Input fill, network, palette + copy-out of the last run, ms, into [out] (3 floats). */
JNIEXPORT void JNICALL Java_com_magnity_desktop_ThermalSr_nativeTimings(JNIEnv* env, jclass, jlong h, jfloatArray out) {
    auto* s = reinterpret_cast<Session*>(h);
    if (!s) return;
    const float t[3] = {s->prepMs, s->netMs, s->postMs};
    env->SetFloatArrayRegion(out, 0, 3, t);
}

/**
 * field   planes × w*h scalars (°C): the current field, then the ones before it
 * lo/hi   the display range; the network sees (v - lo) / (hi - lo) clamped to 0..1
 * lut     256 ARGB entries
 * inCh    the network's input channels (from the .param); a channel past [planes] gets plane 0
 * out     (w*4)*(h*4) ARGB
 */
JNIEXPORT jboolean JNICALL Java_com_magnity_desktop_ThermalSr_nativeRun(
        JNIEnv* env, jclass, jlong h, jfloatArray jfield, jint planes, jint w, jint hh,
        jfloat lo, jfloat hi, jintArray jlut, jint inCh, jintArray jout) {
    auto* s = reinterpret_cast<Session*>(h);
    if (!s) return JNI_FALSE;
    const int ow = w * 4, oh = hh * 4, n = w * hh;
    if (env->GetArrayLength(jout) < (jsize)(ow * oh)) { set_error("output array too small"); return JNI_FALSE; }
    using clock = std::chrono::steady_clock;
    auto ms = [](clock::time_point a, clock::time_point b) { return std::chrono::duration<float, std::milli>(b - a).count(); };
    const auto t0 = clock::now();
    const int ic = std::max(1, (int)inCh);
    const int np = std::max(1, std::min((int)planes, ic));
    if (env->GetArrayLength(jfield) < (jsize)(np * n)) { set_error("field array too small"); return JNI_FALSE; }

    ncnn::Mat in(w, hh, ic);
    const float inv = 1.0f / std::max(hi - lo, 1e-6f);
    jfloat* field = env->GetFloatArrayElements(jfield, nullptr);
    for (int c = 0; c < np; c++) normalise(field + (size_t)c * n, n, lo, inv, in.channel(c), 1);
    env->ReleaseFloatArrayElements(jfield, field, JNI_ABORT);
    const float* c0 = in.channel(0);
    for (int c = np; c < ic; c++) std::copy(c0, c0 + n, static_cast<float*>(in.channel(c)));
    neighbourRange(c0, w, hh, s->gmin, s->gmax);

    const auto t1 = clock::now();
    ncnn::Mat out;
    {
        ncnn::Extractor ex = s->net.create_extractor();
        ex.set_light_mode(true);
        if (ex.input(s->input.c_str(), in) != 0) { set_error("input blob '" + s->input + "' not found"); return JNI_FALSE; }
        if (ex.extract("output", out) != 0) { set_error("output blob 'output' not found"); return JNI_FALSE; }
    }
    const auto t2 = clock::now();
    if (out.w != ow || out.h != oh) {
        set_error("unexpected output " + std::to_string(out.w) + "x" + std::to_string(out.h));
        return JNI_FALSE;
    }
    jint* lut = env->GetIntArrayElements(jlut, nullptr);
    s->argb.resize((size_t)ow * oh);
    const float* o0 = out.channel(0);
    const float* o1 = out.c >= 3 ? static_cast<const float*>(out.channel(1)) : nullptr;
    const float* o2 = out.c >= 3 ? static_cast<const float*>(out.channel(2)) : nullptr;
    postBands(s, o0, o1, o2, w, hh, reinterpret_cast<const int32_t*>(lut), s->argb.data());
    env->ReleaseIntArrayElements(jlut, lut, JNI_ABORT);
    env->SetIntArrayRegion(jout, 0, ow * oh, reinterpret_cast<const jint*>(s->argb.data()));
    const auto t3 = clock::now();
    s->prepMs = ms(t0, t1); s->netMs = ms(t1, t2); s->postMs = ms(t2, t3);
    return JNI_TRUE;
}

}  // extern "C"

// ---- frame interpolation ×2: the phone's frame_interp.cpp, for com.magnity.desktop.Interp ----

extern "C" JNIEXPORT jboolean JNICALL
Java_com_magnity_viewer_pipeline_FrameInterp_nativeInterpolate(
    JNIEnv* env, jobject thiz, jfloatArray prevField, jfloatArray curField, jint w, jint h,
    jfloat lo, jfloat hi, jintArray prevPx, jintArray curPx, jint outW, jint outH,
    jintArray out, jfloatArray stats);

extern "C" JNIEXPORT jboolean JNICALL
Java_com_magnity_desktop_Interp_nativeInterpolate(
    JNIEnv* env, jobject thiz, jfloatArray prevField, jfloatArray curField, jint w, jint h,
    jfloat lo, jfloat hi, jintArray prevPx, jintArray curPx, jint outW, jint outH,
    jintArray out, jfloatArray stats) {
    return Java_com_magnity_viewer_pipeline_FrameInterp_nativeInterpolate(
        env, thiz, prevField, curField, w, h, lo, hi, prevPx, curPx, outW, outH, out, stats);
}
