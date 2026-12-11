// The vendor library's embedded libusb, bridged to the host's libusb: every exported
// libusb_* entry in the image is patched to trap here. Guest handles are small guest
// allocations standing for host objects. On Android the app hands the SDK a usbfs fd
// (libusb_wrap_fd); on a PC that call opens the first Magnity camera instead.
#include "mb.h"

#include <map>
#include <mutex>

#include <libusb.h>

namespace mb {

namespace {
#define S(n) void sh_##n(Cpu& c)
constexpr u16 kMagnityVid = 0x833c;

std::mutex g_mu;
libusb_context* g_ctx = nullptr;
u64 g_ctx_token = 0;
std::map<u64, libusb_device*> g_dev;            // guest token -> host device
std::map<libusb_device*, u64> g_dev_token;
std::map<u64, libusb_device_handle*> g_handle;

i64 r(int v) { return i64(v); }

u64 dev_token(libusb_device* d) {
    std::lock_guard lk(g_mu);
    if (auto it = g_dev_token.find(d); it != g_dev_token.end()) return it->second;
    libusb_ref_device(d);
    u64 t = gcalloc(1, 64);
    g_dev[t] = d; g_dev_token[d] = t;
    return t;
}
libusb_device* dev(u64 t) {
    std::lock_guard lk(g_mu);
    auto it = g_dev.find(t);
    if (it == g_dev.end()) fatal("libusb: unknown device %#llx", (unsigned long long)t);
    return it->second;
}
u64 handle_token(libusb_device_handle* h) {
    u64 t = gcalloc(1, 64);
    std::lock_guard lk(g_mu);
    g_handle[t] = h;
    return t;
}
libusb_device_handle* hnd(u64 t) {
    std::lock_guard lk(g_mu);
    auto it = g_handle.find(t);
    if (it == g_handle.end()) fatal("libusb: unknown handle %#llx", (unsigned long long)t);
    return it->second;
}
bool ensure_ctx() {
    std::lock_guard lk(g_mu);
    if (g_ctx) return true;
    if (libusb_init(&g_ctx) != 0) { g_ctx = nullptr; return false; }
    g_ctx_token = gcalloc(1, 64);
    return true;
}

S(libusb_init) {
    if (!ensure_ctx()) { c.ret(u64(r(LIBUSB_ERROR_OTHER))); return; }
    if (c.x(0)) wr<u64>(c.x(0), g_ctx_token);
    c.ret(0);
}
S(libusb_exit) {}            // the host context lives as long as the process
S(libusb_set_debug) {}
S(libusb_set_option) { c.ret(0); }

S(libusb_get_device_list) {
    ensure_ctx();
    libusb_device** list = nullptr;
    ssize_t n = libusb_get_device_list(g_ctx, &list);
    if (n < 0) { c.ret(u64(i64(n))); return; }
    u64 gl = gcalloc(u64(n) + 1, 8);
    for (ssize_t i = 0; i < n; ++i) wr<u64>(gl + 8 * u64(i), dev_token(list[i]));
    libusb_free_device_list(list, 1);
    if (c.x(1)) wr<u64>(c.x(1), gl);
    c.ret(u64(i64(n)));
}
S(libusb_free_device_list) { gfree(c.x(0)); }
S(libusb_ref_device) { c.ret(c.x(0)); }
S(libusb_unref_device) {}
S(libusb_get_device_descriptor) {
    libusb_device_descriptor d;
    int v = libusb_get_device_descriptor(dev(c.x(0)), &d);
    if (!v) std::memcpy(H(c.x(1)), &d, sizeof d);   // 18 bytes, same layout
    c.ret(u64(r(v)));
}
S(libusb_get_bus_number) { c.ret(libusb_get_bus_number(dev(c.x(0)))); }
S(libusb_get_device_address) { c.ret(libusb_get_device_address(dev(c.x(0)))); }
S(libusb_get_port_number) { c.ret(libusb_get_port_number(dev(c.x(0)))); }
S(libusb_get_device_speed) { c.ret(u64(r(libusb_get_device_speed(dev(c.x(0)))))); }

S(libusb_open) {
    libusb_device_handle* h = nullptr;
    int v = libusb_open(dev(c.x(0)), &h);
    if (!v) wr<u64>(c.x(1), handle_token(h));
    if (g_trace) logf("libusb_open -> %d\n", v);
    c.ret(u64(r(v)));
}
S(libusb_wrap_fd) {   // Android hands over a usbfs fd; here: open the camera ourselves
    ensure_ctx();
    libusb_device** list = nullptr;
    ssize_t n = libusb_get_device_list(g_ctx, &list);
    libusb_device_handle* h = nullptr;
    int v = LIBUSB_ERROR_NO_DEVICE;
    for (ssize_t i = 0; i < n && !h; ++i) {
        libusb_device_descriptor d;
        if (libusb_get_device_descriptor(list[i], &d) || d.idVendor != kMagnityVid) continue;
        v = libusb_open(list[i], &h);
        logf("magbridge: camera %04x:%04x on bus %d addr %d: open %s\n", d.idVendor, d.idProduct,
             libusb_get_bus_number(list[i]), libusb_get_device_address(list[i]), v ? libusb_error_name(v) : "ok");
    }
    if (n >= 0) libusb_free_device_list(list, 1);
    if (h) wr<u64>(c.x(2), handle_token(h));
    c.ret(u64(r(h ? 0 : v)));
}
S(libusb_open_device_with_vid_pid) {
    ensure_ctx();
    libusb_device_handle* h = libusb_open_device_with_vid_pid(g_ctx, u16(c.x(1)), u16(c.x(2)));
    c.ret(h ? handle_token(h) : 0);
}
S(libusb_close) {
    libusb_device_handle* h = hnd(c.x(0));
    { std::lock_guard lk(g_mu); g_handle.erase(c.x(0)); }
    libusb_close(h);
    gfree(c.x(0));
}
S(libusb_get_device) { c.ret(dev_token(libusb_get_device(hnd(c.x(0))))); }
S(libusb_set_configuration) { c.ret(u64(r(libusb_set_configuration(hnd(c.x(0)), int(i32(c.x(1))))))); }
S(libusb_get_configuration) {
    int cfg = 0; int v = libusb_get_configuration(hnd(c.x(0)), &cfg);
    if (!v) wr<i32>(c.x(1), cfg);
    c.ret(u64(r(v)));
}
S(libusb_claim_interface) {
    int v = libusb_claim_interface(hnd(c.x(0)), int(c.x(1)));
    if (g_trace || v) logf("libusb_claim_interface(%d) -> %s\n", int(c.x(1)), v ? libusb_error_name(v) : "ok");
    c.ret(u64(r(v)));
}
S(libusb_release_interface) { c.ret(u64(r(libusb_release_interface(hnd(c.x(0)), int(c.x(1)))))); }
S(libusb_set_interface_alt_setting) { c.ret(u64(r(libusb_set_interface_alt_setting(hnd(c.x(0)), int(c.x(1)), int(c.x(2)))))); }
S(libusb_clear_halt) { c.ret(u64(r(libusb_clear_halt(hnd(c.x(0)), u8(c.x(1)))))); }
S(libusb_reset_device) { c.ret(u64(r(libusb_reset_device(hnd(c.x(0)))))); }
#ifdef _WIN32   // no kernel drivers to detach there: answer as Linux does for a free interface
S(libusb_kernel_driver_active) { c.ret(0); }
S(libusb_detach_kernel_driver) { c.ret(0); }
S(libusb_attach_kernel_driver) { c.ret(0); }
S(libusb_set_auto_detach_kernel_driver) { c.ret(0); }
#else
S(libusb_kernel_driver_active) { c.ret(u64(r(libusb_kernel_driver_active(hnd(c.x(0)), int(c.x(1)))))); }
S(libusb_detach_kernel_driver) { c.ret(u64(r(libusb_detach_kernel_driver(hnd(c.x(0)), int(c.x(1)))))); }
S(libusb_attach_kernel_driver) { c.ret(u64(r(libusb_attach_kernel_driver(hnd(c.x(0)), int(c.x(1)))))); }
S(libusb_set_auto_detach_kernel_driver) { c.ret(u64(r(libusb_set_auto_detach_kernel_driver(hnd(c.x(0)), int(c.x(1)))))); }
#endif

S(libusb_control_transfer) {
    // (handle, bmRequestType, bRequest, wValue, wIndex, data, wLength, timeout)
    int v = libusb_control_transfer(hnd(c.x(0)), u8(c.x(1)), u8(c.x(2)), u16(c.x(3)), u16(c.x(4)),
                                    c.x(5) ? H(c.x(5)) : nullptr, u16(c.x(6)), unsigned(c.x(7)));
    if (g_trace >= 2) logf("  control %02x %02x %04x %04x len %u -> %d\n", unsigned(u8(c.x(1))), unsigned(u8(c.x(2))),
                           unsigned(u16(c.x(3))), unsigned(u16(c.x(4))), unsigned(u16(c.x(6))), v);
    c.ret(u64(r(v)));
}
S(libusb_bulk_transfer) {
    // (handle, endpoint, data, length, transferred*, timeout)
    int done = 0;
    int v = libusb_bulk_transfer(hnd(c.x(0)), u8(c.x(1)), H(c.x(2)), int(c.x(3)), &done, unsigned(c.x(5)));
    if (c.x(4)) wr<i32>(c.x(4), done);
    if (g_trace >= 2 || (v && v != LIBUSB_ERROR_TIMEOUT))
        logf("  bulk ep %02x len %d -> %s, %d bytes\n", unsigned(u8(c.x(1))), int(c.x(3)),
             v ? libusb_error_name(v) : "ok", done);
    c.ret(u64(r(v)));
}
S(libusb_interrupt_transfer) {
    int done = 0;
    int v = libusb_interrupt_transfer(hnd(c.x(0)), u8(c.x(1)), H(c.x(2)), int(c.x(3)), &done, unsigned(c.x(5)));
    if (c.x(4)) wr<i32>(c.x(4), done);
    c.ret(u64(r(v)));
}
S(libusb_get_string_descriptor_ascii) {
    c.ret(u64(r(libusb_get_string_descriptor_ascii(hnd(c.x(0)), u8(c.x(1)), H(c.x(2)), int(c.x(3))))));
}
S(libusb_error_name) {
    static std::mutex mu; static std::map<int, u64> cache;
    int e = int(c.x(0));
    std::lock_guard lk(mu);
    auto it = cache.find(e);
    if (it == cache.end()) it = cache.emplace(e, static_str(libusb_error_name(e))).first;
    c.ret(it->second);
}

void unbridged(Cpu& c) {
    u64 idx = (c.pc() - 4 - kStubBase) / 8;
    logf("magbridge: %s is not bridged yet -> LIBUSB_ERROR_NOT_SUPPORTED (lr %#llx)\n",
         stub_name(u32(idx)), (unsigned long long)c.lr());
    c.ret(u64(r(LIBUSB_ERROR_NOT_SUPPORTED)));
}
#undef S

const ImportDef kUsb[] = {
#define E(n) {#n, sh_##n}
    E(libusb_init), E(libusb_exit), E(libusb_set_debug), E(libusb_set_option),
    E(libusb_get_device_list), E(libusb_free_device_list), E(libusb_ref_device),
    E(libusb_unref_device), E(libusb_get_device_descriptor), E(libusb_get_bus_number),
    E(libusb_get_device_address), E(libusb_get_port_number), E(libusb_get_device_speed),
    E(libusb_open), E(libusb_wrap_fd), E(libusb_open_device_with_vid_pid), E(libusb_close),
    E(libusb_get_device), E(libusb_set_configuration), E(libusb_get_configuration),
    E(libusb_claim_interface), E(libusb_release_interface), E(libusb_set_interface_alt_setting),
    E(libusb_clear_halt), E(libusb_reset_device), E(libusb_kernel_driver_active),
    E(libusb_detach_kernel_driver), E(libusb_attach_kernel_driver),
    E(libusb_set_auto_detach_kernel_driver), E(libusb_control_transfer), E(libusb_bulk_transfer),
    E(libusb_interrupt_transfer), E(libusb_get_string_descriptor_ascii), E(libusb_error_name),
#undef E
};
}  // namespace

void register_libusb_hooks() {
    int n = 0;
    for (auto& [name, addr] : g_image.exports) {
        if (name.rfind("libusb_", 0) != 0) continue;
        Shim fn = unbridged;
        for (auto& d : kUsb) if (name == d.name) fn = d.fn;
        hook_function(addr, strdup(name.c_str()), fn);
        ++n;
    }
    if (g_trace) logf("hooked %d libusb functions\n", n);
}

}  // namespace mb
