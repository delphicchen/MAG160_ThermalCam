// magbridge: runs the MAG160 vendor coresdk (an Android arm64 ELF) on a PC under the
// Dynarmic ARM64 JIT. See PLAN_MAG160_WRAPPER.md.
//
// Guest memory is one contiguous host block: a guest address is an offset into it, so a
// guest pointer becomes a host pointer by adding the base (H()). Imports and hooked
// functions jump to tiny trampolines ("svc #n; ret") that land in host shims.
#pragma once
#include <cstdarg>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

namespace mb {

using u8 = uint8_t;  using u16 = uint16_t; using u32 = uint32_t; using u64 = uint64_t;
using i8 = int8_t;   using i16 = int16_t;  using i32 = int32_t;  using i64 = int64_t;

// ---- guest address space ----------------------------------------------------------
constexpr u64 kGuestSize  = 1ull << 30;        // 1 GiB
constexpr u64 kPageSize   = 4096;
constexpr u64 kStubBase   = 0x10000;           // [0, 64 KiB) stays unmapped: null guard
constexpr u64 kStubSize   = 0x10000;           // 8 bytes a stub -> 8192 stubs
constexpr u64 kDataBase   = 0x20000;           // imported data objects, static strings
constexpr u64 kDataSize   = 0xe0000;
constexpr u64 kImageBase  = 0x100000;          // the .so
constexpr u64 kHeapBase   = 0x4000000;         // 64 MiB .. (kStackBase)
constexpr u64 kStackBase  = kGuestSize - (128ull << 20);   // thread stacks: top 128 MiB
constexpr u64 kStackSize  = 1ull << 20;        // per guest thread (TLS page at the bottom)

extern u8* g_mem;
inline u8* H(u64 g) { return g_mem + g; }
inline bool in_guest(u64 g, u64 n = 1) { return g >= kStubBase && g + n <= kGuestSize && g + n >= g; }
template <class T> inline T rd(u64 g) { T v; std::memcpy(&v, H(g), sizeof v); return v; }
template <class T> inline void wr(u64 g, T v) { std::memcpy(H(g), &v, sizeof v); }
inline const char* cstr(u64 g) { return g ? reinterpret_cast<const char*>(H(g)) : nullptr; }
inline u64 to_guest(const void* p) { return p ? u64(static_cast<const u8*>(p) - g_mem) : 0; }

void mem_init();
u64 gmalloc(u64 n);
u64 gcalloc(u64 n, u64 size);
u64 grealloc(u64 p, u64 n);
void gfree(u64 p);
u64 gmmap(u64 len);               // page-aligned, zeroed
void gmunmap(u64 p, u64 len);
u64 gstrdup(const char* s);
u64 static_data(u64 size, u64 align = 16);   // permanent, from the data area
u64 static_str(const char* s);

// ---- logging -----------------------------------------------------------------------
extern int g_trace;               // MAGBRIDGE_TRACE: 1 = shim calls, 2 = + args
void logf(const char* fmt, ...);
[[noreturn]] void fatal(const char* fmt, ...);

// ---- CPU ---------------------------------------------------------------------------
class Cpu;
using Shim = void (*)(Cpu&);

class Cpu {
public:
    u64 x(int i) const;
    void set_x(int i, u64 v);
    double d(int i) const;        // vN as double
    float f(int i) const;         // vN as float
    void ret(u64 v) { set_x(0, v); }
    void ret_d(double v);
    void ret_f(float v);
    void ret_q(u64 lo, u64 hi);   // 128-bit (long double) in q0
    u64 sp() const;
    u64 pc() const;
    u64 lr() const { return x(30); }
    struct Impl;
    Impl* impl;
};

u32 add_stub(const char* name, Shim fn);          // -> stub index
u64 stub_addr(u32 idx);
u64 make_callback(const char* name, Shim fn);     // a guest-callable host function
void hook_function(u64 guest_fn, const char* name, Shim fn);   // patch its entry
const char* stub_name(u32 idx);

void cpu_init();
// Calls a guest function on the current host thread (nested calls from inside a shim are
// fine). Integer/pointer args go in x0..x7.
u64 call(u64 fn, std::initializer_list<u64> args = {});
// A new guest thread (pthread_create): its own stack, TLS and JIT.
struct GuestThread;
u64 spawn_thread(u64 start, u64 arg, bool detached);
bool join_thread(u64 id, u64* ret);
u64 current_tls();                // TPIDR_EL0 of the calling guest thread
i32 guest_tid();

// ---- the loaded library ------------------------------------------------------------
struct Image {
    u64 bias = 0, lo = 0, hi = 0;
    u64 phdr = 0; u16 phnum = 0;
    std::string path;
    u64 sym(const char* name) const;     // 0 if missing
    std::vector<std::pair<std::string, u64>> exports;
};
extern Image g_image;
bool load_library(const char* path, std::string* err);
void run_initializers();

// imports: name -> shim (registered by shims_*.cpp)
struct ImportDef { const char* name; Shim fn; };
void register_imports(const ImportDef* defs, size_t n);
Shim find_import(const char* name);
u64 data_import(const char* name);   // 0 if not a known data object

// ---- varargs (AAPCS64) -------------------------------------------------------------
struct VaSource {
    virtual ~VaSource() = default;
    virtual u64 next_int() = 0;
    virtual double next_double() = 0;
};
struct RegVa : VaSource {         // f(fixed..., ...) called directly
    Cpu& c; int gr, vr; u64 stack;
    RegVa(Cpu& c, int fixed_gr, int fixed_vr = 0);
    u64 next_int() override;
    double next_double() override;
};
struct ListVa : VaSource {        // vf(..., va_list)
    u64 stack, gr_top, vr_top; i32 gr_offs, vr_offs;
    explicit ListVa(u64 va_list_ptr);
    u64 next_int() override;
    double next_double() override;
};
std::string gformat(const char* fmt, VaSource& va);   // printf family
int gscanf(const char* input, const char* fmt, VaSource& va, int* consumed = nullptr);

// shim registration helpers
void register_libc();
void register_stdio();
void register_pthread();
void register_misc();
void register_zlib();
void register_libusb_hooks();   // after load_library: patches the image

void set_errno(int e);           // guest errno (Linux numbering)

}  // namespace mb
