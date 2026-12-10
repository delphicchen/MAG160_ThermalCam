// ncnn bridge for wide search's AI colouring: the visible-guided thermal network of
// fusion_train/guided (GuidedSR, android2/PLAN_WIDE_COLORIZE.md).
//
// in0  the thermal field (w×h), normalised by the display range as the SR path does;
// in1  the visible luma over the thermal footprint the registration predicts, upright,
//      resampled to 4w×4h, 0..1.
// out0 the thermal field at 4× in the visible crop's own geometry: the network finds and
//      undoes what the registration got wrong (parallax of nearer or farther objects than
//      the distance in use, AF / zoom error) and draws the edges the visible image shows;
// out1 its coverage, 0 where the thermal frame holds no content (the visible shows there).
// The field is palette-mapped here like the SR path's, the coverage handed back as alpha.
//
// The network was trained with the parallax along its y axis (fusion_train/guided/synth.py,
// epi_deg). [transpose] serves a rig whose cameras sit side by side: both inputs go in
// transposed and the outputs come back transposed again; the caller loads the model
// exported for the swapped size (the export has a fixed shape).

#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdlib>
#include <string>
#include <vector>

#include "cpu.h"
#include "net.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "MagViewerGuided", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MagViewerGuided", __VA_ARGS__)

namespace {

struct Session {
    ncnn::Net net;
    bool vulkan = false;
    // CPU only: run on the big cores ([newSession], [bindCores])
    bool big = false;
    // last nativeRun split, ms: input fill (crop + resample), network, palette + copy-out
    float prepMs = 0.f, netMs = 0.f, postMs = 0.f;
    std::vector<jint> argb;      // output staging, kept across frames
    std::vector<jbyte> cover;
    // the last kept run's network inputs and outputs, as the network saw them (transposed
    // when it ran transposed) — the fusion dump stores them for offline checks
    std::vector<float> keptT;
    std::vector<jbyte> keptV, keptOut, keptCov;
};

Session* load(Session* s, int rc, const char* what, const char* param) {
    if (rc != 0) {
        LOGE("%s(%s) failed: %d", what, param, rc);
        delete s;
        return nullptr;
    }
    return s;
}

/** [fp32] off: fp16 as the SR models run. On the CPU that is fp16 arithmetic, and the
 *  2026-12-08 dump put the phone's field 2–5 levels (8-bit) off PyTorch on average, up to 66
 *  (PyTorch in fp16: 0.25) — doubled hot spots; so the app runs the CPU in fp32 (an int8
 *  model's int8 convs accumulate in int32 either way). On the GPU fp16 stays (test3: 0.3–1.8).
 *  [big]: the CPU work on the big cores only, as many threads as there are. The dump's kept
 *  inputs / outputs let us compare a phone run against the PyTorch model offline. A
 *  non-finite output makes the Kotlin side reopen the model on the CPU. */
Session* newSession(bool useVulkan, bool fp32, bool big) {
    auto* s = new Session();
    s->net.opt.use_vulkan_compute = useVulkan;
    s->net.opt.use_fp16_packed = !fp32;
    s->net.opt.use_fp16_storage = !fp32;
    s->net.opt.use_fp16_arithmetic = !fp32;
    s->big = big && !useVulkan && ncnn::get_big_cpu_count() > 0;
    s->net.opt.num_threads = s->big ? ncnn::get_big_cpu_count() : 4;
    return s;
}

/** [Session.big]: the calling thread and its ncnn (OpenMP) workers on the big cores, or back
 *  on all — before each CPU run, since the speed test switches it. ncnn binds the workers of
 *  the thread that asks; only this file's runs (render thread) ask. */
void bindCores(Session* s) {
    if (s->vulkan) return;
    const int want = s->big ? 2 : 0;
    if (ncnn::get_cpu_powersave() != want) ncnn::set_cpu_powersave(want);
}

/** Sensor index of upright pixel (ux, uy) under mounting rotation [rot] — as
 *  ViewerViewModel.uprightLuma and Fusion's rowPart + colPart. */
inline int sensorIndex(int ux, int uy, int rot, int lw, int lh) {
    switch (rot) {
        case 90: return uy + (lh - 1 - ux) * lw;
        case 180: return (lh - 1 - uy) * lw + (lw - 1 - ux);
        case 270: return (lw - 1 - uy) + ux * lw;
        default: return uy * lw + ux;
    }
}

inline jbyte toByte(float v) {
    v = v < 0.f ? 0.f : (v > 1.f ? 1.f : v);
    return (jbyte)(int)(v * 255.0f + 0.5f);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_magnity_viewer_pipeline_NcnnGuidedSr_nativeInit(
        JNIEnv* env, jobject, jstring jparam, jstring jbin, jboolean useVulkan) {
    const char* param = env->GetStringUTFChars(jparam, nullptr);
    const char* bin = env->GetStringUTFChars(jbin, nullptr);
    Session* s = newSession(useVulkan == JNI_TRUE, useVulkan != JNI_TRUE, useVulkan != JNI_TRUE);
    s = load(s, s->net.load_param(param), "load_param", param);
    if (s != nullptr) s = load(s, s->net.load_model(bin), "load_model", bin);
    if (s != nullptr) {
        s->vulkan = s->net.opt.use_vulkan_compute;
        LOGI("guided model loaded (%s), vulkan=%d", param, (int)s->vulkan);
    }
    env->ReleaseStringUTFChars(jparam, param);
    env->ReleaseStringUTFChars(jbin, bin);
    return reinterpret_cast<jlong>(s);
}

/** Same, but reading the model straight out of the APK's assets. */
extern "C" JNIEXPORT jlong JNICALL
Java_com_magnity_viewer_pipeline_NcnnGuidedSr_nativeInitAsset(
        JNIEnv* env, jobject, jobject assetManager, jstring jparam, jstring jbin,
        jboolean useVulkan) {
    AAssetManager* mgr = AAssetManager_fromJava(env, assetManager);
    if (mgr == nullptr) {
        LOGE("AAssetManager_fromJava failed");
        return 0;
    }
    const char* param = env->GetStringUTFChars(jparam, nullptr);
    const char* bin = env->GetStringUTFChars(jbin, nullptr);
    Session* s = newSession(useVulkan == JNI_TRUE, useVulkan != JNI_TRUE, useVulkan != JNI_TRUE);
    s = load(s, s->net.load_param(mgr, param), "asset load_param", param);
    if (s != nullptr) s = load(s, s->net.load_model(mgr, bin), "asset load_model", bin);
    if (s != nullptr) {
        s->vulkan = s->net.opt.use_vulkan_compute;
        LOGI("guided model loaded from assets (%s), vulkan=%d", param, (int)s->vulkan);
    }
    env->ReleaseStringUTFChars(jparam, param);
    env->ReleaseStringUTFChars(jbin, bin);
    return reinterpret_cast<jlong>(s);
}

extern "C" JNIEXPORT void JNICALL
Java_com_magnity_viewer_pipeline_NcnnGuidedSr_nativeRelease(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<Session*>(handle);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_magnity_viewer_pipeline_NcnnGuidedSr_nativeGpuAvailable(JNIEnv*, jobject) {
    return ncnn::get_gpu_count() > 0 ? JNI_TRUE : JNI_FALSE;
}

/**
 * field     w*h scalars (°C), the oriented thermal frame
 * lo/hi     the display range; the network sees (v - lo) / (hi - lo) clamped to 0..1
 * luma      the visible frame in sensor orientation (lw × lh), [rot] its mounting rotation
 * crop      the thermal footprint in upright visible pixels: left, top, width, height
 * transpose run the network on transposed inputs (parallax along x, see the top)
 * lut       256 ARGB entries
 * out       (4w)*(4h) ARGB, upright crop geometry; [cover] the same size, coverage 0..255
 * keep      also keep this run's network inputs / outputs for [nativeKept]
 * returns   0 ok, 1 failed, 2 the network put out a non-finite value
 */
extern "C" JNIEXPORT jint JNICALL
Java_com_magnity_viewer_pipeline_NcnnGuidedSr_nativeRun(
        JNIEnv* env, jobject, jlong handle, jfloatArray jfield, jint w, jint h,
        jfloat lo, jfloat hi, jbyteArray jluma, jint lw, jint lh, jint rot,
        jfloat cropL, jfloat cropT, jfloat cropW, jfloat cropH, jboolean jtranspose,
        jintArray jlut, jintArray jout, jbyteArray jcover, jboolean keep) {
    auto* s = reinterpret_cast<Session*>(handle);
    if (s == nullptr) return 1;
    const bool tr = jtranspose == JNI_TRUE;
    const int ow = w * 4, oh = h * 4;              // upright crop geometry
    const int nw = tr ? h : w, nh = tr ? w : h;    // the network's input size
    const int nW = nw * 4;                         // the network's output width
    const int n = w * h, on = ow * oh;
    if (env->GetArrayLength(jfield) < (jsize)n || env->GetArrayLength(jout) < (jsize)on ||
        env->GetArrayLength(jcover) < (jsize)on || env->GetArrayLength(jluma) < (jsize)(lw * lh)) {
        LOGE("array too small");
        return 1;
    }
    const int uw = (rot == 90 || rot == 270) ? lh : lw;
    const int uh = (rot == 90 || rot == 270) ? lw : lh;

    using clock = std::chrono::steady_clock;
    auto ms = [](clock::time_point a, clock::time_point b) {
        return std::chrono::duration<float, std::milli>(b - a).count();
    };
    const auto t0 = clock::now();

    // thermal: normalised, transposed if asked
    ncnn::Mat tin(nw, nh, 1);
    {
        jfloat* field = env->GetFloatArrayElements(jfield, nullptr);
        const float inv = 1.0f / std::max(hi - lo, 1e-6f);
        float* dst = tin.channel(0);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float t = (field[y * w + x] - lo) * inv;
                t = t < 0.f ? 0.f : (t > 1.f ? 1.f : t);
                dst[tr ? x * nw + y : y * nw + x] = t;
            }
        }
        env->ReleaseFloatArrayElements(jfield, field, JNI_ABORT);
    }

    // visible: the footprint resampled bilinearly to 4w×4h (pixel centres; clamped at the
    // frame's border where the footprint reaches past it)
    ncnn::Mat vin(nW, nh * 4, 1);
    {
        jbyte* luma = env->GetByteArrayElements(jluma, nullptr);
        const auto* L = reinterpret_cast<const uint8_t*>(luma);
        float* dst = vin.channel(0);
        const float sx = cropW / (float)ow, sy = cropH / (float)oh;
        std::vector<int> cx0(ow), cx1(ow);
        std::vector<float> cfx(ow);
        for (int x = 0; x < ow; x++) {
            float u = cropL + (x + 0.5f) * sx - 0.5f;
            u = std::min(std::max(u, 0.f), (float)(uw - 1));
            cx0[x] = (int)u;
            cx1[x] = std::min(cx0[x] + 1, uw - 1);
            cfx[x] = u - (float)cx0[x];
        }
        for (int y = 0; y < oh; y++) {
            float v = cropT + (y + 0.5f) * sy - 0.5f;
            v = std::min(std::max(v, 0.f), (float)(uh - 1));
            const int y0 = (int)v, y1 = std::min(y0 + 1, uh - 1);
            const float fy = v - (float)y0;
            for (int x = 0; x < ow; x++) {
                const int x0 = cx0[x], x1 = cx1[x];
                const float fx = cfx[x];
                const float a = L[sensorIndex(x0, y0, rot, lw, lh)];
                const float b = L[sensorIndex(x1, y0, rot, lw, lh)];
                const float c = L[sensorIndex(x0, y1, rot, lw, lh)];
                const float d = L[sensorIndex(x1, y1, rot, lw, lh)];
                const float top = a + fx * (b - a), bot = c + fx * (d - c);
                dst[tr ? x * nW + y : y * nW + x] = (top + fy * (bot - top)) * (1.0f / 255.0f);
            }
        }
        env->ReleaseByteArrayElements(jluma, luma, JNI_ABORT);
    }
    if (keep) {                                    // before the net: it may reuse its inputs
        const float* t = tin.channel(0);
        s->keptT.assign(t, t + n);
        const float* v = vin.channel(0);
        s->keptV.resize(on);
        for (int i = 0; i < on; i++) s->keptV[i] = toByte(v[i]);
    }

    const auto t1 = clock::now();
    ncnn::Mat o0, o1;
    bindCores(s);
    {
        ncnn::Extractor ex = s->net.create_extractor();
        ex.set_light_mode(true);
        if (ex.input("in0", tin) != 0 || ex.input("in1", vin) != 0) {
            LOGE("input blobs in0 / in1 not found");
            return 1;
        }
        if (ex.extract("out0", o0) != 0 || ex.extract("out1", o1) != 0) {
            LOGE("output blobs out0 / out1 not found");
            return 1;
        }
    }
    const auto t2 = clock::now();
    if (o0.w != nW || o0.h != nh * 4 || o1.w != nW || o1.h != nh * 4) {
        LOGE("unexpected output %dx%d, wanted %dx%d", o0.w, o0.h, nW, nh * 4);
        return 1;
    }

    jint* lut = env->GetIntArrayElements(jlut, nullptr);
    s->argb.resize(on);
    s->cover.resize(on);
    const float* f = o0.channel(0);
    const float* c = o1.channel(0);
    int bad = 0;
    for (int y = 0; y < oh; y++) {
        for (int x = 0; x < ow; x++) {
            const int i = tr ? x * nW + y : y * nW + x;
            float v = f[i];
            if (!std::isfinite(v) || !std::isfinite(c[i])) { bad++; v = 0.f; }
            v = v < 0.f ? 0.f : (v > 1.f ? 1.f : v);
            s->argb[y * ow + x] = lut[(int)(v * 255.0f + 0.5f)];
            s->cover[y * ow + x] = toByte(std::isfinite(c[i]) ? c[i] : 0.f);
        }
    }
    env->ReleaseIntArrayElements(jlut, lut, JNI_ABORT);
    if (keep) {
        s->keptOut.resize(on);
        s->keptCov.resize(on);
        for (int i = 0; i < on; i++) {
            s->keptOut[i] = toByte(std::isfinite(f[i]) ? f[i] : 0.f);
            s->keptCov[i] = toByte(std::isfinite(c[i]) ? c[i] : 0.f);
        }
    }
    if (bad > 0) {
        LOGE("%d non-finite output values", bad);
        return 2;
    }
    env->SetIntArrayRegion(jout, 0, on, s->argb.data());
    env->SetByteArrayRegion(jcover, 0, on, s->cover.data());
    const auto t3 = clock::now();
    s->prepMs = ms(t0, t1);
    s->netMs = ms(t1, t2);
    s->postMs = ms(t2, t3);
    return 0;
}

/** The last nativeRun's split in ms: {input fill, network, palette + copy-out}. */
extern "C" JNIEXPORT void JNICALL
Java_com_magnity_viewer_pipeline_NcnnGuidedSr_nativeTimings(
        JNIEnv* env, jobject, jlong handle, jfloatArray jout) {
    auto* s = reinterpret_cast<Session*>(handle);
    if (s == nullptr || env->GetArrayLength(jout) < 3) return;
    const jfloat t[3] = {s->prepMs, s->netMs, s->postMs};
    env->SetFloatArrayRegion(jout, 0, 3, t);
}

/** The last kept run, in the network's geometry: thermal input (w*h floats), visible
 *  input, field and coverage (16*w*h bytes each, 0..255). False if nothing was kept. */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_magnity_viewer_pipeline_NcnnGuidedSr_nativeKept(
        JNIEnv* env, jobject, jlong handle, jfloatArray jt, jbyteArray jv, jbyteArray jout,
        jbyteArray jcov) {
    auto* s = reinterpret_cast<Session*>(handle);
    if (s == nullptr || s->keptT.empty() || s->keptOut.empty()) return JNI_FALSE;
    const jsize n = (jsize)s->keptT.size(), on = (jsize)s->keptOut.size();
    if (env->GetArrayLength(jt) < n || env->GetArrayLength(jv) < on ||
        env->GetArrayLength(jout) < on || env->GetArrayLength(jcov) < on) return JNI_FALSE;
    env->SetFloatArrayRegion(jt, 0, n, s->keptT.data());
    env->SetByteArrayRegion(jv, 0, on, s->keptV.data());
    env->SetByteArrayRegion(jout, 0, on, s->keptOut.data());
    env->SetByteArrayRegion(jcov, 0, on, s->keptCov.data());
    return JNI_TRUE;
}

namespace {

double msSince(std::chrono::steady_clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
}

double median(std::vector<double> v) {
    std::sort(v.begin(), v.end());
    return v.empty() ? 0.0 : v[v.size() / 2];
}

/** One model of the speed test: whole runs on Vulkan, the same blob by blob along [stages],
 *  then whole runs on the CPU. */
/** Every layer's output extracted in graph order (cumulative, so each layer's own time plus
 *  its extract: on Vulkan that includes the download), mean of 3 runs: the [top] slowest. */
std::string topLayers(Session* s, const ncnn::Mat& in0, const ncnn::Mat& in1, int top) {
    const std::vector<ncnn::Layer*>& layers = s->net.layers();
    std::vector<double> acc(layers.size(), 0.0);
    const int reps = 3;
    for (int r = 0; r < reps; r++) {
        ncnn::Extractor ex = s->net.create_extractor();
        ex.input("in0", in0);
        ex.input("in1", in1);
        for (size_t i = 0; i < layers.size(); i++) {
            if (layers[i]->tops.empty() || layers[i]->type == "Input") continue;
            auto t0 = std::chrono::steady_clock::now();
            ncnn::Mat m;
            ex.extract(layers[i]->tops[0], m);
            acc[i] += msSince(t0);
        }
    }
    std::vector<size_t> idx(layers.size());
    for (size_t i = 0; i < idx.size(); i++) idx[i] = i;
    std::sort(idx.begin(), idx.end(), [&](size_t a, size_t b) { return acc[a] > acc[b]; });
    double sum = 0;
    for (double a : acc) sum += a;
    char buf[128];
    snprintf(buf, sizeof buf, " [layers %.0f ms:", sum / reps);
    std::string out = buf;
    for (int k = 0; k < top && k < (int) idx.size(); k++) {
        snprintf(buf, sizeof buf, " %s %s %.1f", layers[idx[k]]->type.c_str(),
                 layers[idx[k]]->name.c_str(), acc[idx[k]] / reps);
        out += buf;
    }
    return out + "]";
}

std::string benchOne(AAssetManager* mgr, const std::string& name, const std::string& param,
                     const std::string& bin, const std::string& stages, int w, int h) {
    ncnn::Mat in0(w, h, 1), in1(4 * w, 4 * h, 1);
    for (int i = 0; i < w * h; i++) in0[i] = (float)((i * 7919) % 1000) / 1000.f;
    for (int i = 0; i < 16 * w * h; i++) in1[i] = (float)((i * 104729) % 1000) / 1000.f;
    // label=blob;label=blob — cumulative: each extract runs only what the earlier ones did not
    std::vector<std::pair<std::string, std::string>> st;
    size_t p = 0;
    while (p < stages.size()) {
        size_t e = stages.find(';', p);
        if (e == std::string::npos) e = stages.size();
        std::string kv = stages.substr(p, e - p);
        size_t q = kv.find('=');
        if (q != std::string::npos) st.emplace_back(kv.substr(0, q), kv.substr(q + 1));
        p = e + 1;
    }
    // options: "top=N" also the N slowest layers, on both; "cpu=1" the CPU only; "fp=16|32"
    // and "big=0|1" the CPU's precision and cores (default: as the app runs it, fp32 on the
    // big cores; the GPU always fp16)
    int top = 0, fp = 32, big = 1;
    bool cpuOnly = false;
    for (size_t k = 0; k < st.size();) {
        const std::string& key = st[k].first;
        const int v = atoi(st[k].second.c_str());
        if (key == "top") top = v;
        else if (key == "cpu") cpuOnly = v != 0;
        else if (key == "fp") fp = v;
        else if (key == "big") big = v;
        else { k++; continue; }
        st.erase(st.begin() + k);
    }
    std::string out = name + ":";
    char buf[96];
    for (int gpu = 1; gpu >= 0; gpu--) {
        if (gpu && cpuOnly) continue;
        if (gpu && ncnn::get_gpu_count() == 0) { out += " no GPU;"; continue; }
        Session* s = newSession(gpu == 1, gpu == 0 && fp == 32, gpu == 0 && big != 0);
        s = load(s, s->net.load_param(mgr, param.c_str()), "bench load_param", param.c_str());
        if (s != nullptr) s = load(s, s->net.load_model(mgr, bin.c_str()), "bench load_model", bin.c_str());
        if (s == nullptr) { out += " load failed;"; return out; }
        auto whole = [&]() {
            auto t0 = std::chrono::steady_clock::now();
            ncnn::Extractor ex = s->net.create_extractor();
            ex.input("in0", in0);
            ex.input("in1", in1);
            ncnn::Mat o0, o1;
            ex.extract("out0", o0);
            ex.extract("out1", o1);
            return msSince(t0);
        };
        bindCores(s);
        int warm = gpu ? 3 : 1, n = gpu ? 7 : 3;
        for (int i = 0; i < warm; i++) whole();
        std::vector<double> t;
        for (int i = 0; i < n; i++) t.push_back(whole());
        if (gpu) snprintf(buf, sizeof buf, " Vulkan %.0f ms", median(t));
        else snprintf(buf, sizeof buf, " CPU %s%s %.0f ms", s->net.opt.use_fp16_arithmetic ? "fp16" : "fp32",
                      s->big ? " big" : "", median(t));
        out += buf;
        if (!st.empty()) {
            std::vector<double> acc(st.size(), 0.0);
            const int reps = 3;
            for (int r = 0; r < reps; r++) {
                ncnn::Extractor ex = s->net.create_extractor();
                ex.input("in0", in0);
                ex.input("in1", in1);
                for (size_t k = 0; k < st.size(); k++) {
                    auto t0 = std::chrono::steady_clock::now();
                    ncnn::Mat m;
                    ex.extract(st[k].second.c_str(), m);
                    acc[k] += msSince(t0);
                }
            }
            out += " (";
            for (size_t k = 0; k < st.size(); k++) {
                snprintf(buf, sizeof buf, "%s%s %.0f", k ? " " : "", st[k].first.c_str(), acc[k] / reps);
                out += buf;
            }
            out += ")";
        }
        if (top > 0) out += topLayers(s, in0, in1, top);
        out += ";";
        delete s;
    }
    return out;
}

}  // namespace

/**
 * Drawer → AI speed test: each model of [params] / [bins] (asset paths, exported for a w×h
 * field) on a fixed pseudo-random input — the time does not depend on the content. On Vulkan:
 * 3 warm-up runs, the median of 7; on the CPU 1 and the median of 3. Then, on both, 3 runs
 * blob by blob along its [stages] entry ("label=blob;…", the export's blob names), each
 * stage's mean, and with "top=N" in it the N slowest layers ([topLayers]); "cpu=1", "fp=16"
 * and "big=0" in it: the CPU only, in fp16, on all cores ([benchOne]).
 * The app's own CPU session goes back to its cores at its next run ([bindCores]).
 * Returns one line per model.
 */
extern "C" JNIEXPORT jstring JNICALL
Java_com_magnity_viewer_pipeline_NcnnGuidedSr_nativeBench(
        JNIEnv* env, jclass, jobject assetManager, jobjectArray names, jobjectArray params,
        jobjectArray bins, jobjectArray stages, jint w, jint h) {
    AAssetManager* mgr = AAssetManager_fromJava(env, assetManager);
    auto str = [&](jobjectArray a, int i) {
        auto js = (jstring) env->GetObjectArrayElement(a, i);
        const char* c = env->GetStringUTFChars(js, nullptr);
        std::string r(c);
        env->ReleaseStringUTFChars(js, c);
        env->DeleteLocalRef(js);
        return r;
    };
    std::string out;
    if (ncnn::get_gpu_count() > 0) out += std::string("GPU ") + ncnn::get_gpu_info(0).device_name() + "\n";
    int n = env->GetArrayLength(names);
    for (int i = 0; i < n && mgr != nullptr; i++) {
        out += benchOne(mgr, str(names, i), str(params, i), str(bins, i), str(stages, i), w, h);
        out += "\n";
        LOGI("bench %s", out.c_str());
    }
    return env->NewStringUTF(out.c_str());
}
