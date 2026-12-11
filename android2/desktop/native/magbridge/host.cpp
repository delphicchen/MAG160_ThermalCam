// magbridge: the MAG160 for the desktop app, as a child process. The vendor coresdk runs
// here under the JIT, so a fault in it ends this process, never the app.
//   magbridge --list                          number of Magnity cameras on USB (no SDK)
//   magbridge <libcoresdk.so> <storage dir>   link the first one and stream
// stdout carries messages: a 4-byte tag, a u32 payload length (little-endian), the payload.
//   INFO  text, tab-separated: width height serial model maxfps emissivity ambient
//         (the last two: the SDK's correction block, MAG_GetFixPara — read, never set)
//   FRAM  u32 seq, u32 width, u32 height, then width*height i32 temperatures in milli-°C
//   FFC   u32 1 or 0
//   ERR   text; the process then exits
// stdin takes lines: "ffc", "quit"; end of input is quit (the app has gone).
// stderr is the vendor library's and the bridge's log.
#include "mb.h"

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <iostream>
#include <mutex>
#include <string>
#include <thread>

#include <libusb.h>
#ifdef _WIN32
#include <fcntl.h>
#include <io.h>
#else
#include <unistd.h>
#endif

using namespace mb;

namespace {
std::mutex g_out_mu;
FILE* g_out = nullptr;

void send(const char tag[4], const void* a, u32 an, const void* b = nullptr, u32 bn = 0) {
    std::lock_guard lk(g_out_mu);
    u32 len = an + bn;
    std::fwrite(tag, 1, 4, g_out);
    std::fwrite(&len, 4, 1, g_out);
    if (an) std::fwrite(a, 1, an, g_out);
    if (bn) std::fwrite(b, 1, bn, g_out);
    std::fflush(g_out);
}
void send_text(const char tag[4], const std::string& s) { send(tag, s.data(), u32(s.size())); }
[[noreturn]] void fail(const std::string& why) {
    send_text("ERR ", why);
    std::fflush(stderr);
    std::_Exit(1);
}

u64 fn(const char* name) {
    u64 a = g_image.sym(name);
    if (!a) fail(std::string("this libcoresdk.so has no ") + name);
    return a;
}

/** Magnity cameras on the bus, and why none could be opened (for the message). */
int count_cameras(std::string* access_note) {
    libusb_context* ctx = nullptr;
    if (libusb_init(&ctx)) return -1;
    libusb_device** list = nullptr;
    ssize_t n = libusb_get_device_list(ctx, &list);
    int found = 0;
    for (ssize_t i = 0; i < n; ++i) {
        libusb_device_descriptor d;
        if (libusb_get_device_descriptor(list[i], &d) || d.idVendor != 0x833c) continue;
        ++found;
        if (access_note) {
            libusb_device_handle* h = nullptr;
            int v = libusb_open(list[i], &h);
            // Windows: no WinUSB (or libusbK) driver on it yet -> Zadig, the same advice
            if (v == LIBUSB_ERROR_ACCESS || v == LIBUSB_ERROR_NOT_SUPPORTED || v == LIBUSB_ERROR_NOT_FOUND)
                *access_note = "access";
            else if (v) *access_note = libusb_error_name(v);
            if (h) libusb_close(h);
        }
    }
    if (n >= 0) libusb_free_device_list(list, 1);
    libusb_exit(ctx);
    return found;
}

u32 g_ch = 1;
u32 g_w = 0, g_h = 0;
u64 g_buf = 0;
std::atomic<u32> g_seq{0};
std::atomic<long long> g_last_frame_ms{0};
std::vector<i32> g_frame;

long long now_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

/** The SDK's frame callback, on its own thread: read the temperatures there, as the phone
 *  app does (MagDeviceWrapper), and pass them on. */
void on_frame(Cpu&) {
    static u64 get = fn("MAG_GetTemperatureData");
    size_t n = size_t(g_w) * g_h;
    if (!u32(call(get, {g_ch, g_buf, n * 4, 1}))) return;
    std::memcpy(g_frame.data(), H(g_buf), n * 4);
    u32 head[3] = {g_seq++, g_w, g_h};
    send("FRAM", head, sizeof head, g_frame.data(), u32(n * 4));
    g_last_frame_ms = now_ms();
}

std::mutex g_cmd_mu;
std::condition_variable g_cmd_cv;
std::string g_cmd;
bool g_quit = false;
}  // namespace

int main(int argc, char** argv) {
    // the messages own stdout; anything else printed to it (the vendor library's printf)
    // goes to stderr
#ifdef _WIN32
    int out_fd = _dup(1);
    _dup2(2, 1);
    _setmode(out_fd, _O_BINARY);           // the frames are binary: no \n -> \r\n
    g_out = _fdopen(out_fd, "wb");
#else
    int out_fd = dup(1);
    dup2(2, 1);
    g_out = fdopen(out_fd, "wb");
#endif

    if (argc == 2 && std::string(argv[1]) == "--list") {
        std::string note;
        int n = count_cameras(&note);
        std::fprintf(g_out, "%d%s%s\n", n, note.empty() ? "" : " ", note.c_str());
        std::fflush(g_out);
        return 0;
    }
    if (argc < 3) { std::fprintf(stderr, "usage: magbridge --list | <libcoresdk.so> <storage dir>\n"); return 2; }
    if (const char* t = std::getenv("MAGBRIDGE_TRACE")) g_trace = std::atoi(t);

    std::string note;
    int cams = count_cameras(&note);
    if (cams <= 0) fail("no MAG160 on USB");
    if (note == "access") fail("access: no permission to open the MAG160 (USB)");

    mem_init();
    cpu_init();
    register_libc(); register_stdio(); register_pthread(); register_misc(); register_zlib();
    std::string err;
    if (!load_library(argv[1], &err)) fail("cannot load libcoresdk.so: " + err);
    if (!g_image.sym("MAG_StartProcessImage") || !g_image.sym("libusb_wrap_fd"))
        fail("this file is not the MAG160 SDK (libcoresdk.so, arm64-v8a)");
    register_libusb_hooks();
    run_initializers();

    u64 dir = gstrdup(argv[2]);
    call(fn("MAG_SetStorageDir"), {dir});
    u64 avail = fn("MAG_IsChannelAvailable");
    g_ch = 0;
    for (u32 i = 1; i <= 128 && !g_ch; ++i)
        if (!u32(call(avail, {i})) && u32(call(fn("MAG_NewChannel"), {i}))) g_ch = i;
    if (!g_ch) fail("the SDK gave no channel");
    if (!u32(call(fn("MAG_Initialize"), {g_ch, 0}))) fail("MAG_Initialize failed");
    if (!u32(call(fn("MAG_LinkCamera"), {g_ch, 0}))) fail("the SDK could not link the camera");

    u64 info = gcalloc(1, 0x50);
    call(fn("MAG_GetCamInfo"), {g_ch, info, 0x50});
    g_w = rd<u32>(info); g_h = rd<u32>(info + 4);
    if (!g_w || !g_h || g_w > 2048 || g_h > 2048) fail("the camera reported no picture size");
    std::string serial = cstr(info + 0x10), model = cstr(info + 0x30);   // "160Core-160042933", "160Core"
    u32 fps = rd<u32>(info + 0x38);
    g_buf = gmalloc(size_t(g_w) * g_h * 4);
    g_frame.resize(size_t(g_w) * g_h);
    // the emissivity and ambient °C the SDK's temperatures assume (struct_FixPara: fDistance,
    // fEmissivity, fTemp, fRH, …, the JNI GetFixPara's order); the app converts to the user's ε
    float emis = 0, amb = 0;
    {
        u64 fix = gcalloc(1, 64);
        if (u32(call(fn("MAG_GetFixPara"), {g_ch, fix}))) { emis = rd<float>(fix + 4); amb = rd<float>(fix + 8); }
    }
    char extra[64];
    std::snprintf(extra, sizeof extra, "\t%.4f\t%.2f", emis, amb);
    send_text("INFO", std::to_string(g_w) + "\t" + std::to_string(g_h) + "\t" + serial + "\t" + model + "\t" +
              std::to_string(fps) + extra);

    u64 para = gcalloc(1, 64);
    u32 pv[6] = {g_w, g_h, rd<u32>(info + 0x40), rd<u32>(info + 0x44), 4, 4};
    std::memcpy(H(para), pv, sizeof pv);
    u64 cb = make_callback("frame_callback", on_frame);
    g_last_frame_ms = now_ms();
    if (!u32(call(fn("MAG_StartProcessImage"), {g_ch, para, cb, 2, 0}))) fail("MAG_StartProcessImage failed");

    std::thread([] {
        std::string line;
        while (std::getline(std::cin, line)) {
            std::lock_guard lk(g_cmd_mu);
            if (line == "quit") { g_quit = true; g_cmd_cv.notify_all(); return; }
            g_cmd = line; g_cmd_cv.notify_all();
        }
        std::lock_guard lk(g_cmd_mu);
        g_quit = true; g_cmd_cv.notify_all();
    }).detach();

    u64 ffc = fn("MAG_TriggerFFC"), linked = fn("MAG_IsLinked");
    for (;;) {
        std::string cmd;
        {
            std::unique_lock lk(g_cmd_mu);
            g_cmd_cv.wait_for(lk, std::chrono::seconds(1), [] { return g_quit || !g_cmd.empty(); });
            if (g_quit) break;
            cmd.swap(g_cmd);
        }
        if (cmd == "ffc") {
            u32 r = u32(call(ffc, {g_ch}));
            send("FFC ", &r, 4);
        }
        // the first link downloads the calibration (seconds); after that a quiet camera is gone
        if (now_ms() - g_last_frame_ms > 15000 && !u32(call(linked, {g_ch}))) fail("the MAG160 was disconnected");
    }
    call(fn("MAG_StopProcessImage"), {g_ch});
    call(fn("MAG_DisLinkCamera"), {g_ch});
    call(fn("MAG_DelChannel"), {g_ch});
    std::fflush(g_out);
    std::fflush(stderr);
    std::_Exit(0);
}
