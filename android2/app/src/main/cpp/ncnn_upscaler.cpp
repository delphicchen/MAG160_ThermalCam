// ncnn + Vulkan bridge for the thermal super-resolution model.
//
// Same contract as the Anime4K path: in goes the scalar temperature field (before
// colouring), out comes palette-mapped ARGB at 4x. Doing the normalisation, the network
// and the palette lookup in one call keeps the per-frame JNI traffic to two arrays.
//
// The model is SRVGGNetCompact x4 (see sr_train/), values in 0..1. The first release is
// 3-channel: the grey field is replicated across RGB on the way in and the channels are
// averaged on the way out. The v2 recipe is 1-channel and takes the field as-is. The
// Kotlin side reads which from the .param and passes it in; the output side simply
// averages however many channels come back.
//
// v6 models take N frames (input blob `frames` instead of `data`): the current field and
// the ones before it, all normalised by the current display range. The caller passes as
// many planes as it has; channels without one get plane 0 — the first release's RGB
// (one plane, three channels) and a v6 model at the start of a stream alike.
//
// Range guard: every output pixel is clamped to [min, max] of the current field's 3×3
// neighbourhood around it (bilinearly upsampled, ± GUARD_MARGIN). The network may sharpen
// an edge but cannot draw a spot hotter or colder than anything the sensor read nearby —
// the fake hot spot a thermal camera must not show. It removed ~95 % of them at no PSNR
// or sharpness cost (sr_train/PLAN_V6.md; reference: sr_train/scripts/guard_eval.py, `b01`).
//
// The NPU path (LiteRtSr.kt, android2/PLAN_NPU_SR.md) runs the same network through LiteRT
// instead: nativePrepNhwc and nativePost are this file's normalisation and range guard +
// palette around it, so both paths draw the same picture.

#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <chrono>
#include <string>
#include <vector>

#include "net.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "MagViewerNcnn", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MagViewerNcnn", __VA_ARGS__)

namespace {

struct Session {
    ncnn::Net net;
    bool vulkan = false;
    std::string input = "data";  // the model's input blob: data, or frames (v6)
    // last nativeRun split, ms: input fill, network (input + extract), palette + copy-out
    float prepMs = 0.f, netMs = 0.f, postMs = 0.f;
    std::vector<jint> argb;      // output staging, kept across frames (1.2 MB at 640x480)
    std::vector<float> gmin, gmax;  // range guard: the input's 3×3 min / max
    std::vector<int> tx0, tx1;      // range guard: bilinear column taps of the output
    std::vector<float> tfx;
    std::vector<float> c0;          // NPU path: the normalised current field, for the guard
};

/** Range guard slack, in the network's 0..1 display units: 1 % of the colour bar. */
constexpr float GUARD_MARGIN = 0.01f;

/** [mn, mx] of each pixel's 3×3 neighbourhood, the window clipped at the border. */
void neighbourRange(const float* x, int w, int h, std::vector<float>& mn, std::vector<float>& mx) {
    mn.resize((size_t)w * h);
    mx.resize((size_t)w * h);
    for (int y = 0; y < h; y++) {
        const int ya = std::max(0, y - 1), yb = std::min(h - 1, y + 1);
        for (int i = 0; i < w; i++) {
            const int xa = std::max(0, i - 1), xb = std::min(w - 1, i + 1);
            float lo = x[ya * w + xa], hi = lo;
            for (int yy = ya; yy <= yb; yy++) {
                for (int xx = xa; xx <= xb; xx++) {
                    const float v = x[yy * w + xx];
                    lo = std::min(lo, v);
                    hi = std::max(hi, v);
                }
            }
            mn[y * w + i] = lo;
            mx[y * w + i] = hi;
        }
    }
}

/** Bilinear ×4 taps of output index o on an n-long axis, as PyTorch (align_corners=False). */
inline void tap4(int o, int n, int& i0, int& i1, float& f) {
    float s = (o + 0.5f) * 0.25f - 0.5f;
    if (s < 0.f) s = 0.f;
    i0 = (int)s;
    i1 = i0 + (i0 < n - 1 ? 1 : 0);
    f = s - (float)i0;
}

/** (v - lo) / (hi - lo) clamped to 0..1, every [stride]-th float of [dst]. */
inline void normalise(const float* src, int n, float lo, float inv, float* dst, int stride) {
    for (int i = 0; i < n; i++) {
        float t = (src[i] - lo) * inv;
        dst[(size_t)i * stride] = t < 0.f ? 0.f : (t > 1.f ? 1.f : t);
    }
}

/**
 * Network output (0..1, 4× [w]×[h]; RGB models averaged) → ARGB through [lut], each pixel
 * clamped by the range guard (see the top of the file) to the bilinearly upsampled 3×3
 * min / max that [neighbourRange] left in the session.
 */
void guardPalette(Session* s, const float* o0, const float* o1, const float* o2, int w, int h,
                  const jint* lut, jint* argb) {
    const int ow = w * 4, oh = h * 4;
    s->tx0.resize(ow);
    s->tx1.resize(ow);
    s->tfx.resize(ow);
    for (int ox = 0; ox < ow; ox++) tap4(ox, w, s->tx0[ox], s->tx1[ox], s->tfx[ox]);
    const float* gmn = s->gmin.data();
    const float* gmx = s->gmax.data();
    for (int oy = 0; oy < oh; oy++) {
        int y0, y1;
        float fy;
        tap4(oy, h, y0, y1, fy);
        const float* mn0 = gmn + y0 * w; const float* mn1 = gmn + y1 * w;
        const float* mx0 = gmx + y0 * w; const float* mx1 = gmx + y1 * w;
        for (int ox = 0; ox < ow; ox++) {
            const int i = oy * ow + ox;
            const int x0 = s->tx0[ox], x1 = s->tx1[ox];
            const float fx = s->tfx[ox];
            const float top = mx0[x0] + fx * (mx0[x1] - mx0[x0]);
            const float vhi = top + fy * (mx1[x0] + fx * (mx1[x1] - mx1[x0]) - top) + GUARD_MARGIN;
            const float bot = mn0[x0] + fx * (mn0[x1] - mn0[x0]);
            const float vlo = bot + fy * (mn1[x0] + fx * (mn1[x1] - mn1[x0]) - bot) - GUARD_MARGIN;
            float v = o1 ? (o0[i] + o1[i] + o2[i]) * (1.0f / 3.0f) : o0[i];
            v = v > vhi ? vhi : (v < vlo ? vlo : v);
            v = v < 0.f ? 0.f : (v > 1.f ? 1.f : v);
            argb[i] = lut[(int)(v * 255.0f + 0.5f)];
        }
    }
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_magnity_viewer_pipeline_NcnnUpscaler_nativeInit(
        JNIEnv* env, jobject, jstring jparam, jstring jbin, jboolean useVulkan) {
    const char* param = env->GetStringUTFChars(jparam, nullptr);
    const char* bin = env->GetStringUTFChars(jbin, nullptr);

    auto* s = new Session();
    // fp16 storage/arithmetic is what the exported model was verified against; packing
    // and winograd are ncnn's own speed options and do not change the graph.
    s->net.opt.use_vulkan_compute = useVulkan == JNI_TRUE;
    s->net.opt.use_fp16_packed = true;
    s->net.opt.use_fp16_storage = true;
    s->net.opt.use_fp16_arithmetic = true;
    s->net.opt.num_threads = 4;

    int rc = s->net.load_param(param);
    if (rc != 0) {
        LOGE("load_param(%s) failed: %d", param, rc);
        delete s;
        s = nullptr;
    } else if ((rc = s->net.load_model(bin)) != 0) {
        LOGE("load_model(%s) failed: %d", bin, rc);
        delete s;
        s = nullptr;
    } else {
        s->vulkan = s->net.opt.use_vulkan_compute;
        if (!s->net.input_names().empty()) s->input = s->net.input_names()[0];
        LOGI("model loaded (%s), vulkan=%d, input %s", param, (int)s->vulkan, s->input.c_str());
    }

    env->ReleaseStringUTFChars(jparam, param);
    env->ReleaseStringUTFChars(jbin, bin);
    return reinterpret_cast<jlong>(s);
}

/** Same, but reading the model straight out of the APK's assets. */
extern "C" JNIEXPORT jlong JNICALL
Java_com_magnity_viewer_pipeline_NcnnUpscaler_nativeInitAsset(
        JNIEnv* env, jobject, jobject assetManager, jstring jparam, jstring jbin,
        jboolean useVulkan) {
    AAssetManager* mgr = AAssetManager_fromJava(env, assetManager);
    if (mgr == nullptr) {
        LOGE("AAssetManager_fromJava failed");
        return 0;
    }
    const char* param = env->GetStringUTFChars(jparam, nullptr);
    const char* bin = env->GetStringUTFChars(jbin, nullptr);

    auto* s = new Session();
    s->net.opt.use_vulkan_compute = useVulkan == JNI_TRUE;
    s->net.opt.use_fp16_packed = true;
    s->net.opt.use_fp16_storage = true;
    s->net.opt.use_fp16_arithmetic = true;
    s->net.opt.num_threads = 4;

    int rc = s->net.load_param(mgr, param);
    if (rc != 0) {
        LOGE("asset load_param(%s) failed: %d", param, rc);
        delete s;
        s = nullptr;
    } else if ((rc = s->net.load_model(mgr, bin)) != 0) {
        LOGE("asset load_model(%s) failed: %d", bin, rc);
        delete s;
        s = nullptr;
    } else {
        s->vulkan = s->net.opt.use_vulkan_compute;
        if (!s->net.input_names().empty()) s->input = s->net.input_names()[0];
        LOGI("model loaded from assets (%s), vulkan=%d, input %s", param, (int)s->vulkan,
             s->input.c_str());
    }

    env->ReleaseStringUTFChars(jparam, param);
    env->ReleaseStringUTFChars(jbin, bin);
    return reinterpret_cast<jlong>(s);
}

extern "C" JNIEXPORT void JNICALL
Java_com_magnity_viewer_pipeline_NcnnUpscaler_nativeRelease(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<Session*>(handle);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_magnity_viewer_pipeline_NcnnUpscaler_nativeGpuAvailable(JNIEnv*, jobject) {
    return ncnn::get_gpu_count() > 0 ? JNI_TRUE : JNI_FALSE;
}

/**
 * field   planes × w*h scalars (°C): the current field, then (v6) the ones before it
 * planes  how many fields [field] holds (≥ 1)
 * lo/hi   the current display range; the network sees (v - lo) / (hi - lo) clamped to 0..1
 * lut     256 ARGB entries
 * inCh    the network's input channels (read from the .param); a channel past [planes]
 *         gets plane 0
 * out     (w*4)*(h*4) ARGB, caller-allocated
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_magnity_viewer_pipeline_NcnnUpscaler_nativeRun(
        JNIEnv* env, jobject, jlong handle, jfloatArray jfield, jint planes, jint w, jint h,
        jfloat lo, jfloat hi, jintArray jlut, jint inCh, jintArray jout) {
    auto* s = reinterpret_cast<Session*>(handle);
    if (s == nullptr) return JNI_FALSE;

    const int ow = w * 4, oh = h * 4;
    if (env->GetArrayLength(jout) < (jsize)(ow * oh)) {
        LOGE("output array too small");
        return JNI_FALSE;
    }

    using clock = std::chrono::steady_clock;
    auto ms = [](clock::time_point a, clock::time_point b) {
        return std::chrono::duration<float, std::milli>(b - a).count();
    };
    const auto t0 = clock::now();
    const int n = w * h;
    const int ic = std::max(1, (int)inCh);
    const int np = std::max(1, std::min((int)planes, ic));
    if (env->GetArrayLength(jfield) < (jsize)(np * n)) {
        LOGE("field array too small for %d planes", np);
        return JNI_FALSE;
    }
    jfloat* field = env->GetFloatArrayElements(jfield, nullptr);

    ncnn::Mat in(w, h, ic);
    const float inv = 1.0f / std::max(hi - lo, 1e-6f);
    for (int c = 0; c < np; c++) normalise(field + (size_t)c * n, n, lo, inv, in.channel(c), 1);
    const float* c0 = in.channel(0);
    for (int c = np; c < ic; c++) {       // first-release RGB: R = G = B; v6: no history yet
        std::copy(c0, c0 + n, static_cast<float*>(in.channel(c)));
    }
    env->ReleaseFloatArrayElements(jfield, field, JNI_ABORT);
    neighbourRange(c0, w, h, s->gmin, s->gmax);   // before the net: it may reuse [in]

    const auto t1 = clock::now();
    ncnn::Mat out;
    {
        ncnn::Extractor ex = s->net.create_extractor();
        ex.set_light_mode(true);
        if (ex.input(s->input.c_str(), in) != 0) {
            LOGE("input blob '%s' not found", s->input.c_str());
            return JNI_FALSE;
        }
        if (ex.extract("output", out) != 0) {
            LOGE("output blob 'output' not found");
            return JNI_FALSE;
        }
    }
    const auto t2 = clock::now();
    if (out.w != ow || out.h != oh) {
        LOGE("unexpected output %dx%d, wanted %dx%d", out.w, out.h, ow, oh);
        return JNI_FALSE;
    }

    jint* lut = env->GetIntArrayElements(jlut, nullptr);
    std::vector<jint>& argb = s->argb;
    argb.resize((size_t)ow * oh);
    // back to one channel: 1-channel models as-is, RGB ones averaged
    const int oc = out.c;
    const float* o0 = out.channel(0);
    const float* o1 = oc >= 3 ? static_cast<const float*>(out.channel(1)) : nullptr;
    const float* o2 = oc >= 3 ? static_cast<const float*>(out.channel(2)) : nullptr;
    guardPalette(s, o0, o1, o2, w, h, lut, argb.data());
    env->ReleaseIntArrayElements(jlut, lut, JNI_ABORT);
    env->SetIntArrayRegion(jout, 0, ow * oh, argb.data());
    const auto t3 = clock::now();
    s->prepMs = ms(t0, t1);
    s->netMs = ms(t1, t2);
    s->postMs = ms(t2, t3);
    return JNI_TRUE;
}

/**
 * NPU path, before the network: nativeRun's normalisation, the planes interleaved into
 * [jdst] as h × w × inCh (NHWC, channel 0 the current field), and the range guard's
 * neighbourhood taken from the current field. Arguments as nativeRun's.
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_magnity_viewer_pipeline_NcnnUpscaler_nativePrepNhwc(
        JNIEnv* env, jobject, jlong handle, jfloatArray jfield, jint planes, jint w, jint h,
        jfloat lo, jfloat hi, jint inCh, jfloatArray jdst) {
    auto* s = reinterpret_cast<Session*>(handle);
    if (s == nullptr) return JNI_FALSE;
    const auto t0 = std::chrono::steady_clock::now();
    const int n = w * h;
    const int ic = std::max(1, (int)inCh);
    const int np = std::max(1, std::min((int)planes, ic));
    if (env->GetArrayLength(jfield) < (jsize)(np * n) || env->GetArrayLength(jdst) < (jsize)(ic * n)) {
        LOGE("NPU prep: arrays too small for %d planes of %dx%d", np, w, h);
        return JNI_FALSE;
    }
    jfloat* field = env->GetFloatArrayElements(jfield, nullptr);
    jfloat* dst = env->GetFloatArrayElements(jdst, nullptr);
    const float inv = 1.0f / std::max(hi - lo, 1e-6f);
    for (int c = 0; c < np; c++) normalise(field + (size_t)c * n, n, lo, inv, dst + c, ic);
    for (int c = np; c < ic; c++) {       // v6 at the start of a stream: no history yet
        for (int i = 0; i < n; i++) dst[(size_t)i * ic + c] = dst[(size_t)i * ic];
    }
    s->c0.resize(n);
    for (int i = 0; i < n; i++) s->c0[i] = dst[(size_t)i * ic];
    env->ReleaseFloatArrayElements(jfield, field, JNI_ABORT);
    env->ReleaseFloatArrayElements(jdst, dst, 0);
    neighbourRange(s->c0.data(), w, h, s->gmin, s->gmax);
    s->prepMs = std::chrono::duration<float, std::milli>(std::chrono::steady_clock::now() - t0).count();
    return JNI_TRUE;
}

/**
 * NPU path, after the network: [jnet] is its (w*4)×(h*4) one-channel output, 0..1 but not
 * clamped; out comes ARGB as nativeRun's, range guard included (the neighbourhood from the
 * last nativePrepNhwc).
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_magnity_viewer_pipeline_NcnnUpscaler_nativePost(
        JNIEnv* env, jobject, jlong handle, jfloatArray jnet, jint w, jint h, jintArray jlut,
        jintArray jout) {
    auto* s = reinterpret_cast<Session*>(handle);
    if (s == nullptr) return JNI_FALSE;
    const auto t0 = std::chrono::steady_clock::now();
    const int ow = w * 4, oh = h * 4;
    if (env->GetArrayLength(jnet) < (jsize)(ow * oh) || env->GetArrayLength(jout) < (jsize)(ow * oh) ||
        s->gmin.size() != (size_t)w * h) {
        LOGE("NPU post: %dx%d does not match the arrays or the last prep", w, h);
        return JNI_FALSE;
    }
    jfloat* net = env->GetFloatArrayElements(jnet, nullptr);
    jint* lut = env->GetIntArrayElements(jlut, nullptr);
    s->argb.resize((size_t)ow * oh);
    guardPalette(s, net, nullptr, nullptr, w, h, lut, s->argb.data());
    env->ReleaseIntArrayElements(jlut, lut, JNI_ABORT);
    env->ReleaseFloatArrayElements(jnet, net, JNI_ABORT);
    env->SetIntArrayRegion(jout, 0, ow * oh, s->argb.data());
    s->postMs = std::chrono::duration<float, std::milli>(std::chrono::steady_clock::now() - t0).count();
    return JNI_TRUE;
}

/** The last nativeRun's split in ms: {input fill, network, palette + copy-out}. */
extern "C" JNIEXPORT void JNICALL
Java_com_magnity_viewer_pipeline_NcnnUpscaler_nativeTimings(
        JNIEnv* env, jobject, jlong handle, jfloatArray jout) {
    auto* s = reinterpret_cast<Session*>(handle);
    if (s == nullptr || env->GetArrayLength(jout) < 3) return;
    const jfloat t[3] = {s->prepMs, s->netMs, s->postMs};
    env->SetFloatArrayRegion(jout, 0, 3, t);
}
