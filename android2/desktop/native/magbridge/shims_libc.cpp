// libc shims: memory, strings, conversions, math, malloc.
#include "mb.h"

#include <cerrno>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <map>
#include <mutex>

namespace mb {

void set_errno(int e) { wr<i32>(current_tls() + 0x100, e); }

namespace {
#define S(n) void sh_##n(Cpu& c)
char* hp(u64 g) { return reinterpret_cast<char*>(H(g)); }
u64 gp(const void* h) { return to_guest(h); }

S(memchr) { const void* r = std::memchr(H(c.x(0)), int(c.x(1)), c.x(2)); c.ret(r ? gp(r) : 0); }
S(memcmp) { c.ret(u64(i64(std::memcmp(H(c.x(0)), H(c.x(1)), c.x(2))))); }
S(memcpy) { std::memcpy(H(c.x(0)), H(c.x(1)), c.x(2)); c.ret(c.x(0)); }
S(memmove) { std::memmove(H(c.x(0)), H(c.x(1)), c.x(2)); c.ret(c.x(0)); }
S(memset) { std::memset(H(c.x(0)), int(c.x(1)), c.x(2)); c.ret(c.x(0)); }
S(strlen) { c.ret(std::strlen(hp(c.x(0)))); }
S(strcmp) { c.ret(u64(i64(std::strcmp(hp(c.x(0)), hp(c.x(1)))))); }
S(strncmp) { c.ret(u64(i64(std::strncmp(hp(c.x(0)), hp(c.x(1)), c.x(2))))); }
S(strcoll) { c.ret(u64(i64(std::strcmp(hp(c.x(0)), hp(c.x(1)))))); }
S(strcpy) { std::strcpy(hp(c.x(0)), hp(c.x(1))); c.ret(c.x(0)); }
S(strncpy) { std::strncpy(hp(c.x(0)), hp(c.x(1)), c.x(2)); c.ret(c.x(0)); }
S(strchr) { const char* r = std::strchr(hp(c.x(0)), int(c.x(1))); c.ret(r ? gp(r) : 0); }
S(strrchr) { const char* r = std::strrchr(hp(c.x(0)), int(c.x(1))); c.ret(r ? gp(r) : 0); }
S(strstr) { const char* r = std::strstr(hp(c.x(0)), hp(c.x(1))); c.ret(r ? gp(r) : 0); }
S(strdup) { c.ret(gstrdup(hp(c.x(0)))); }
S(strxfrm) {   // C locale: a copy
    u64 n = std::strlen(hp(c.x(1)));
    if (c.x(2) > n) std::memcpy(H(c.x(0)), H(c.x(1)), n + 1);
    c.ret(n);
}
S(strerror) {
    static std::mutex mu; static std::map<int, u64> cache;
    int e = int(c.x(0));
    std::lock_guard lk(mu);
    auto it = cache.find(e);
    if (it == cache.end()) it = cache.emplace(e, static_str(std::strerror(e))).first;
    c.ret(it->second);
}
S(atoi) { c.ret(u64(i64(std::atoi(hp(c.x(0)))))); }
S(strtol) {
    char* end; errno = 0;
    long long v = std::strtoll(hp(c.x(0)), &end, int(c.x(2)));
    if (c.x(1)) wr<u64>(c.x(1), gp(end));
    if (errno) set_errno(errno);
    c.ret(u64(v));
}
S(strtod) {
    char* end; double v = std::strtod(hp(c.x(0)), &end);
    if (c.x(1)) wr<u64>(c.x(1), gp(end));
    c.ret_d(v);
}
S(strtof) {
    char* end; float v = std::strtof(hp(c.x(0)), &end);
    if (c.x(1)) wr<u64>(c.x(1), gp(end));
    c.ret_f(v);
}
S(strtold) {   // long double is IEEE binary128 on AArch64: widen the double
    char* end; double v = std::strtod(hp(c.x(0)), &end);
    if (c.x(1)) wr<u64>(c.x(1), gp(end));
    u64 b; std::memcpy(&b, &v, 8);
    u64 sign = b >> 63, e = (b >> 52) & 0x7ff, m = b & ((1ull << 52) - 1), hi, lo;
    if (e == 0 && m == 0) { hi = sign << 63; lo = 0; }
    else if (e == 0x7ff) { hi = sign << 63 | 0x7fffull << 48 | (m >> 4); lo = m << 60; }
    else {
        i64 ex = i64(e) - 1023;
        if (e == 0) { ex = -1022; while (!(m & (1ull << 52))) { m <<= 1; --ex; } m &= (1ull << 52) - 1; }
        hi = sign << 63 | u64(ex + 16383) << 48 | (m >> 4); lo = (m & 0xf) << 60;
    }
    c.ret_q(lo, hi);
}
S(tolower) { c.ret(u64(i64(std::tolower(int(c.x(0)))))); }
S(toupper) { c.ret(u64(i64(std::toupper(int(c.x(0)))))); }
S(isxdigit) { int v = int(c.x(0)); c.ret(v >= 0 && v < 128 && std::isxdigit(v) ? 1 : 0); }

S(malloc) { u64 p = gmalloc(c.x(0)); if (g_trace >= 2) logf("  malloc(%llu) -> %#llx\n", (unsigned long long)c.x(0), (unsigned long long)p); c.ret(p); }
S(calloc) { u64 p = gcalloc(c.x(0), c.x(1)); if (g_trace >= 2) logf("  calloc(%llu) -> %#llx\n", (unsigned long long)(c.x(0) * c.x(1)), (unsigned long long)p); c.ret(p); }
S(realloc) { c.ret(grealloc(c.x(0), c.x(1))); }
S(free) { gfree(c.x(0)); }
S(abort) { fatal("the vendor library called abort() (lr %#llx)", (unsigned long long)c.lr()); }
S(getenv) {
    const char* n = hp(c.x(0));
    if (g_trace) logf("getenv(%s) -> null\n", n);
    c.ret(0);
}

S(snprintf) {
    RegVa va(c, 3);
    std::string s = gformat(hp(c.x(2)), va);
    u64 n = c.x(1);
    if (n) { u64 k = s.size() < n ? s.size() : n - 1; std::memcpy(H(c.x(0)), s.data(), k); wr<u8>(c.x(0) + k, 0); }
    c.ret(s.size());
}
S(sprintf) {
    RegVa va(c, 2);
    std::string s = gformat(hp(c.x(1)), va);
    std::memcpy(H(c.x(0)), s.c_str(), s.size() + 1);
    c.ret(s.size());
}
S(vsnprintf) {
    ListVa va(c.x(3));
    std::string s = gformat(hp(c.x(2)), va);
    u64 n = c.x(1);
    if (n) { u64 k = s.size() < n ? s.size() : n - 1; std::memcpy(H(c.x(0)), s.data(), k); wr<u8>(c.x(0) + k, 0); }
    c.ret(s.size());
}
S(vsprintf) {
    ListVa va(c.x(2));
    std::string s = gformat(hp(c.x(1)), va);
    std::memcpy(H(c.x(0)), s.c_str(), s.size() + 1);
    c.ret(s.size());
}
S(asprintf) {
    RegVa va(c, 2);
    std::string s = gformat(hp(c.x(1)), va);
    wr<u64>(c.x(0), gstrdup(s.c_str()));
    c.ret(s.size());
}
S(sscanf) { RegVa va(c, 2); c.ret(u64(i64(gscanf(hp(c.x(0)), hp(c.x(1)), va)))); }

// math: doubles in d0/d1, floats in s0
S(acos) { c.ret_d(std::acos(c.d(0))); }
S(atan) { c.ret_d(std::atan(c.d(0))); }
S(atan2) { c.ret_d(std::atan2(c.d(0), c.d(1))); }
S(cos) { c.ret_d(std::cos(c.d(0))); }
S(sin) { c.ret_d(std::sin(c.d(0))); }
S(exp) { c.ret_d(std::exp(c.d(0))); }
S(log) { c.ret_d(std::log(c.d(0))); }
S(log10) { c.ret_d(std::log10(c.d(0))); }
S(logf) { c.ret_f(std::log(c.f(0))); }
S(pow) { c.ret_d(std::pow(c.d(0), c.d(1))); }
S(sqrt) { c.ret_d(std::sqrt(c.d(0))); }
S(sqrtf) { c.ret_f(std::sqrt(c.f(0))); }
S(lrint) { c.ret(u64(i64(std::llrint(c.d(0))))); }
S(lrintf) { c.ret(u64(i64(std::llrint(c.f(0))))); }
#undef S

const ImportDef kDefs[] = {
#define E(n) {#n, sh_##n}
    E(memchr), E(memcmp), E(memcpy), E(memmove), E(memset), E(strlen), E(strcmp), E(strncmp),
    E(strcoll), E(strcpy), E(strncpy), E(strchr), E(strrchr), E(strstr), E(strdup), E(strxfrm),
    E(strerror), E(atoi), E(strtol), E(strtod), E(strtof), E(strtold), E(tolower), E(toupper),
    E(isxdigit), E(malloc), E(calloc), E(realloc), E(free), E(abort), E(getenv), E(snprintf),
    E(sprintf), E(vsnprintf), E(vsprintf), E(asprintf), E(sscanf), E(acos), E(atan), E(atan2),
    E(cos), E(sin), E(exp), E(log), E(log10), E(logf), E(pow), E(sqrt), E(sqrtf), E(lrint),
    E(lrintf),
#undef E
};
}  // namespace

void register_libc() { register_imports(kDefs, sizeof kDefs / sizeof kDefs[0]); }

}  // namespace mb
