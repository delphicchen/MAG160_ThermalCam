// magbridge_probe: step 1 of PLAN_MAG160_WRAPPER.md. Loads the vendor coresdk under the
// JIT, runs its initializers and the channel setup a phone app does, without a camera.
//   magbridge_probe <libcoresdk.so> [storage dir]     (MAGBRIDGE_TRACE=1|2 for a call log)
//   magbridge_probe <libcoresdk.so> <storage dir> --ddt <mag_X.ddt>
//       1b: replays a phone's .ddt and compares with the phone's mag_X.t_acc.i32 / .t_raw.i32
#include "mb.h"

#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <thread>

using namespace mb;

static std::atomic<int> g_frames{0};
static void on_frame(Cpu& c) {
    if (g_trace) logf("frame callback(ch %llu, %#llx, %#llx)\n", (unsigned long long)c.x(0),
                      (unsigned long long)c.x(1), (unsigned long long)c.x(2));
    ++g_frames;
}

static std::vector<i32> read_i32(const std::string& path, size_t n) {
    std::vector<i32> v;
    FILE* f = std::fopen(path.c_str(), "rb");
    if (!f) return v;
    v.resize(n);
    if (std::fread(v.data(), 4, n, f) != n) v.clear();
    std::fclose(f);
    return v;
}

static void compare(const char* what, const std::vector<i32>& got, const std::vector<i32>& ref, u32 w, u32 h) {
    if (ref.empty()) { std::printf("  %s: no phone reference\n", what); return; }
    size_t diff = 0; i64 maxd = 0;
    for (size_t i = 0; i < got.size(); ++i) {
        i64 d = std::llabs(i64(got[i]) - i64(ref[i]));
        if (d) ++diff;
        if (d > maxd) maxd = d;
    }
    size_t c = size_t(h / 2) * w + w / 2;
    std::printf("  %s: %zu of %zu pixels differ, max |diff| %lld m°C; centre PC %.3f °C, phone %.3f °C\n",
                what, diff, got.size(), (long long)maxd, got[c] / 1000.0, ref[c] / 1000.0);
}

static u64 fn(const char* name) {
    u64 a = g_image.sym(name);
    if (!a) fatal("the library does not export %s", name);
    return a;
}

int main(int argc, char** argv) {
    if (argc < 2) { std::fprintf(stderr, "usage: %s <libcoresdk.so> [storage dir]\n", argv[0]); return 2; }
    if (const char* t = std::getenv("MAGBRIDGE_TRACE")) g_trace = std::atoi(t);
    auto t0 = std::chrono::steady_clock::now();
    auto ms = [&] { return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count(); };

    mem_init();
    cpu_init();
    register_libc(); register_stdio(); register_pthread(); register_misc(); register_zlib();
    std::string err;
    if (!load_library(argv[1], &err)) { std::fprintf(stderr, "load failed: %s\n", err.c_str()); return 1; }
    register_libusb_hooks();
    std::printf("loaded %s: %zu exports (%.0f ms)\n", argv[1], g_image.exports.size(), ms());

    run_initializers();
    std::printf("initializers done (%.0f ms)\n", ms());

    const char* dir = argc > 2 ? argv[2] : "/tmp/magbridge";
    std::error_code ec;
    std::filesystem::create_directories(dir, ec);
    call(fn("MAG_SetStorageDir"), {gstrdup(dir)});

    u32 ch = 0;
    for (u32 i = 1; i <= 128; ++i)
        if (!u32(call(fn("MAG_IsChannelAvailable"), {i}))) { ch = i; break; }
    u32 ok_new = u32(call(fn("MAG_NewChannel"), {ch}));
    u32 ok_init = u32(call(fn("MAG_Initialize"), {ch, 0}));
    u32 is_init = u32(call(fn("MAG_IsInitialized"), {ch}));
    u32 avail = u32(call(fn("MAG_IsChannelAvailable"), {ch}));
    std::printf("channel %u: NewChannel=%u Initialize=%u IsInitialized=%u IsChannelAvailable=%u (%.0f ms)\n",
                ch, ok_new, ok_init, is_init, avail, ms());

    if (argc > 4 && std::string(argv[3]) == "--ddt") {
        std::string ddt = argv[4];
        u64 path = gstrdup(ddt.c_str()), info = gcalloc(1, 1024);   // the whole 884-byte DDT header
        u32 ok = u32(call(fn("MAG_ProbeDDT"), {path, info}));
        u32 w = rd<u32>(info + 8), h = rd<u32>(info + 12);
        std::printf("ProbeDDT=%u  %ux%u  info:", ok, w, h);
        for (int i = 0; i < 12; ++i) std::printf(" %u", rd<u32>(info + 4 * u64(i)));
        std::printf("\n");
        if (!ok || !w || !h) { call(fn("MAG_DelChannel"), {ch}); std::fflush(stdout); std::_Exit(1); }
        u64 para = gcalloc(1, 64);
        u32 pv[6] = {w, h, w, h, 4, 4};
        std::memcpy(H(para), pv, sizeof pv);
        u64 cb = make_callback("frame_callback", on_frame);
        u32 loaded = u32(call(fn("MAG_LoadDDT"), {ch, para, path, cb, 0}));
        for (int i = 0; i < 300 && !g_frames; ++i) std::this_thread::sleep_for(std::chrono::milliseconds(10));
        std::printf("LoadDDT=%u frames=%d (%.0f ms)\n", loaded, g_frames.load(), ms());
        size_t n = size_t(w) * h;
        u64 buf = gmalloc(n * 4);
        std::vector<i32> acc(n), raw(n);
        u32 ok_acc = u32(call(fn("MAG_GetTemperatureData"), {ch, buf, n * 4, 1}));
        std::memcpy(acc.data(), H(buf), n * 4);
        u32 ok_raw = u32(call(fn("MAG_GetTemperatureData_Raw"), {ch, buf, n * 4, 1}));
        std::memcpy(raw.data(), H(buf), n * 4);
        std::printf("GetTemperatureData=%u _Raw=%u (%.0f ms)\n", ok_acc, ok_raw, ms());
        std::string base = ddt.substr(0, ddt.size() - 4);
        compare("accurate", acc, read_i32(base + ".t_acc.i32", n), w, h);
        compare("raw     ", raw, read_i32(base + ".t_raw.i32", n), w, h);
        FILE* o = std::fopen((base + ".pc_acc.i32").c_str(), "wb");
        if (o) { std::fwrite(acc.data(), 4, n, o); std::fclose(o); }
        call(fn("MAG_DelChannel"), {ch});
        std::fflush(stdout);
        std::_Exit(0);   // guest threads the SDK left running must not run host destructors
    }

    if (argc > 3 && std::string(argv[3]) == "--live") {
        double secs = argc > 4 ? std::atof(argv[4]) : 10;
        u32 linked = u32(call(fn("MAG_LinkCamera"), {ch, 0}));
        std::printf("LinkCamera=%u (%.0f ms)\n", linked, ms());
        if (!linked) { call(fn("MAG_DelChannel"), {ch}); std::fflush(stdout); std::_Exit(1); }
        u64 info = gcalloc(1, 0x50);
        call(fn("MAG_GetCamInfo"), {ch, info, 0x50});
        u32 fw = rd<u32>(info), fh = rd<u32>(info + 4), bw = rd<u32>(info + 0x40), bh = rd<u32>(info + 0x44);
        std::printf("CamInfo: FPA %ux%u, BMP %ux%u, words:", fw, fh, bw, bh);
        for (int i = 0; i < 20; ++i) std::printf(" %u", rd<u32>(info + 4 * u64(i)));
        std::printf("\n");
        u64 para = gcalloc(1, 64);
        u32 pv[6] = {fw, fh, bw, bh, 4, 4};
        std::memcpy(H(para), pv, sizeof pv);
        u64 cb = make_callback("frame_callback", on_frame);
        u32 started = u32(call(fn("MAG_StartProcessImage"), {ch, para, cb, 2, 0}));
        std::printf("StartProcessImage=%u (%.0f ms)\n", started, ms());
        size_t n = size_t(fw) * fh;
        u64 buf = gmalloc(n * 4);
        std::vector<i32> t(n);
        double t_start = ms(); int f0 = g_frames.load();
        for (int s = 1; ms() - t_start < secs * 1000; ++s) {
            std::this_thread::sleep_for(std::chrono::seconds(1));
            if (s == int(secs / 2)) {
                u32 ffc = u32(call(fn("MAG_TriggerFFC"), {ch}));
                std::printf("TriggerFFC=%u\n", ffc);
            }
            u32 ok = u32(call(fn("MAG_GetTemperatureData"), {ch, buf, n * 4, 1}));
            std::memcpy(t.data(), H(buf), n * 4);
            i32 lo = t[0], hi = t[0];
            for (i32 v : t) { lo = std::min(lo, v); hi = std::max(hi, v); }
            size_t cc = size_t(fh / 2) * fw + fw / 2;
            std::printf("t=%2ds frames %d (%.1f fps)  ok=%u  centre %.2f °C  min %.2f  max %.2f\n", s,
                        g_frames.load(), (g_frames.load() - f0) * 1000.0 / (ms() - t_start), ok,
                        t[cc] / 1000.0, lo / 1000.0, hi / 1000.0);
            std::fflush(stdout);
        }
        FILE* o = std::fopen((std::string(dir) + "/live_last.i32").c_str(), "wb");
        if (o) { std::fwrite(t.data(), 4, n, o); std::fclose(o); }
        call(fn("MAG_StopProcessImage"), {ch});
        call(fn("MAG_DisLinkCamera"), {ch});
        call(fn("MAG_DelChannel"), {ch});
        std::printf("stopped, unlinked (%.0f ms)\n", ms());
        std::fflush(stdout);
        std::_Exit(0);
    }

    i32 n = i32(call(fn("MAG_EnumCameras")));
    std::printf("EnumCameras=%d\n", n);
    u32 linked = u32(call(fn("MAG_LinkCamera"), {ch, 3}));
    std::printf("LinkCamera(no camera)=%u IsLinked=%u (%.0f ms)\n", linked,
                u32(call(fn("MAG_IsLinked"), {ch})), ms());
    call(fn("MAG_DelChannel"), {ch});
    std::printf("DelChannel done; probe OK (%.0f ms)\n", ms());
    return 0;
}
