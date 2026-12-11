// zlib gz* shims, and the libusb hooks: the vendor library carries its own static libusb
// (85 exported libusb_* functions); every one of them is patched at its entry so the
// embedded libusb never runs. Step 1 (no camera) only answers "no devices".
#include "mb.h"

#include <map>
#include <mutex>

#include <zlib.h>

namespace mb {

namespace {
#define S(n) void sh_##n(Cpu& c)
char* hp(u64 g) { return reinterpret_cast<char*>(H(g)); }

std::mutex g_mu;
std::map<u64, gzFile> g_gz;
gzFile gz(u64 t) { std::lock_guard lk(g_mu); return g_gz.at(t); }

S(gzopen) {
    gzFile f = ::gzopen(hp(c.x(0)), hp(c.x(1)));
    if (g_trace) logf("gzopen(%s, %s) -> %s\n", hp(c.x(0)), hp(c.x(1)), f ? "ok" : "fail");
    if (!f) { c.ret(0); return; }
    u64 t = gmalloc(16);
    std::lock_guard lk(g_mu);
    g_gz[t] = f;
    c.ret(t);
}
S(gzclose) {
    gzFile f = gz(c.x(0));
    { std::lock_guard lk(g_mu); g_gz.erase(c.x(0)); }
    gfree(c.x(0));
    c.ret(u64(i64(::gzclose(f))));
}
S(gzgets) { char* r = ::gzgets(gz(c.x(0)), hp(c.x(1)), int(c.x(2))); c.ret(r ? c.x(1) : 0); }
S(gzputs) { c.ret(u64(i64(::gzputs(gz(c.x(0)), hp(c.x(1)))))); }
S(gzeof) { c.ret(u64(i64(::gzeof(gz(c.x(0)))))); }
S(gzrewind) { c.ret(u64(i64(::gzrewind(gz(c.x(0)))))); }

const ImportDef kDefs[] = {
#define E(n) {#n, sh_##n}
    E(gzopen), E(gzclose), E(gzgets), E(gzputs), E(gzeof), E(gzrewind),
#undef E
};

// ---- libusb ----
constexpr i64 LIBUSB_ERROR_NO_DEVICE = -4, LIBUSB_ERROR_NOT_SUPPORTED = -12;
u64 g_usb_ctx = 0;

S(libusb_init) {
    if (!g_usb_ctx) g_usb_ctx = gcalloc(1, 64);
    if (c.x(0)) wr<u64>(c.x(0), g_usb_ctx);
    c.ret(0);
}
S(libusb_exit) {}
S(libusb_set_debug) {}
S(libusb_get_device_list) {   // no camera in step 1: an empty, null-terminated list
    u64 list = gcalloc(1, 8);
    if (c.x(1)) wr<u64>(c.x(1), list);
    c.ret(0);
}
S(libusb_free_device_list) { gfree(c.x(0)); }
S(libusb_wrap_fd) { c.ret(u64(LIBUSB_ERROR_NO_DEVICE)); }
S(libusb_open_device_with_vid_pid) { c.ret(0); }
void unhooked(Cpu& c) {
    u64 idx = (c.pc() - 4 - kStubBase) / 8;
    logf("magbridge: %s is not bridged yet -> LIBUSB_ERROR_NOT_SUPPORTED\n", stub_name(u32(idx)));
    c.ret(u64(LIBUSB_ERROR_NOT_SUPPORTED));
}
#undef S

const ImportDef kUsb[] = {
#define E(n) {#n, sh_##n}
    E(libusb_init), E(libusb_exit), E(libusb_set_debug), E(libusb_get_device_list),
    E(libusb_free_device_list), E(libusb_wrap_fd), E(libusb_open_device_with_vid_pid),
#undef E
};
}  // namespace

void register_zlib() { register_imports(kDefs, sizeof kDefs / sizeof kDefs[0]); }

void register_libusb_hooks() {
    int n = 0;
    for (auto& [name, addr] : g_image.exports) {
        if (name.rfind("libusb_", 0) != 0) continue;
        Shim fn = unhooked;
        for (auto& d : kUsb) if (name == d.name) fn = d.fn;
        hook_function(addr, strdup(name.c_str()), fn);
        ++n;
    }
    if (g_trace) logf("hooked %d libusb functions\n", n);
}

}  // namespace mb
