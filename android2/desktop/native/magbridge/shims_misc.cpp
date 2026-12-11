// Time, Android log/bitmap, dynamic linker, C++ runtime hooks, locale and wide chars, mmap.
#include "mb.h"

#include <chrono>
#include <cstdio>
#include <ctime>
#include <thread>

#ifdef _WIN32
#include <io.h>
#else
#include <unistd.h>
#endif


namespace mb {

namespace {
#define S(n) void sh_##n(Cpu& c)
char* hp(u64 g) { return reinterpret_cast<char*>(H(g)); }

// ---- time ----
std::tm local_tm(std::time_t t) {
    std::tm o{};
#ifdef _WIN32
    localtime_s(&o, &t);
#else
    localtime_r(&t, &o);
#endif
    return o;
}
void put_tm(u64 g, const std::tm& t) {   // bionic struct tm: 9 ints, long gmtoff, char* zone
    i32 v[9] = {t.tm_sec, t.tm_min, t.tm_hour, t.tm_mday, t.tm_mon, t.tm_year, t.tm_wday, t.tm_yday, t.tm_isdst};
    std::memcpy(H(g), v, sizeof v);
    wr<i64>(g + 40, 0);
    static u64 zone = static_str("UTC");
    wr<u64>(g + 48, zone);
}
std::tm get_tm(u64 g) {
    std::tm t{};
    i32 v[9]; std::memcpy(v, H(g), sizeof v);
    t.tm_sec = v[0]; t.tm_min = v[1]; t.tm_hour = v[2]; t.tm_mday = v[3]; t.tm_mon = v[4];
    t.tm_year = v[5]; t.tm_wday = v[6]; t.tm_yday = v[7]; t.tm_isdst = v[8];
    return t;
}
S(time) { i64 t = i64(std::time(nullptr)); if (c.x(0)) wr<i64>(c.x(0), t); c.ret(u64(t)); }
S(gettimeofday) {
    i64 us = std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::system_clock::now().time_since_epoch()).count();
    if (c.x(0)) { wr<i64>(c.x(0), us / 1000000); wr<i64>(c.x(0) + 8, us % 1000000); }
    c.ret(0);
}
S(clock_gettime) {   // arm64 CLOCK_REALTIME is 0; every other clock as monotonic
    i64 ns = c.x(0) == 0
        ? std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::system_clock::now().time_since_epoch()).count()
        : std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
    wr<i64>(c.x(1), ns / 1000000000); wr<i64>(c.x(1) + 8, ns % 1000000000);
    c.ret(0);
}
S(localtime_r) {
    put_tm(c.x(1), local_tm(std::time_t(rd<i64>(c.x(0)))));
    c.ret(c.x(1));
}
S(localtime) {
    thread_local u64 buf = 0;
    if (!buf) buf = gcalloc(1, 64);
    put_tm(buf, local_tm(std::time_t(rd<i64>(c.x(0)))));
    c.ret(buf);
}
S(strftime) {
    std::tm t = get_tm(c.x(3));
    c.ret(std::strftime(hp(c.x(0)), c.x(1), hp(c.x(2)), &t));
}
S(wcsftime) {   // via strftime, widened to 32-bit wchar
    std::tm t = get_tm(c.x(3));
    std::string fmt;
    for (u64 p = c.x(2); rd<u32>(p); p += 4) fmt += char(rd<u32>(p));
    char buf[512];
    size_t n = std::strftime(buf, sizeof buf, fmt.c_str(), &t);
    if (n + 1 > c.x(1)) { c.ret(0); return; }
    for (size_t i = 0; i <= n; ++i) wr<u32>(c.x(0) + 4 * i, u32(u8(buf[i])));
    c.ret(n);
}
S(nanosleep) {
    std::this_thread::sleep_for(std::chrono::seconds(rd<i64>(c.x(0))) + std::chrono::nanoseconds(rd<i64>(c.x(0) + 8)));
    c.ret(0);
}
S(usleep) { std::this_thread::sleep_for(std::chrono::microseconds(c.x(0))); c.ret(0); }
S(gettid) { c.ret(u64(i64(guest_tid()))); }
S(syscall) {
    if (c.x(0) == 178) { c.ret(u64(i64(guest_tid()))); return; }   // gettid on arm64
    logf("magbridge: syscall(%llu) refused\n", (unsigned long long)c.x(0));
    set_errno(38);
    c.ret(u64(i64(-1)));
}
S(uname) {
    u64 u = c.x(0);
    std::memset(H(u), 0, 6 * 65);
    const char* f[] = {"Linux", "localhost", "4.19.0", "#1 SMP", "aarch64", "(none)"};
    for (int i = 0; i < 6; ++i) std::strcpy(hp(u + 65 * u64(i)), f[i]);
    c.ret(0);
}

S(__errno) { c.ret(current_tls() + 0x100); }

// ---- Android ----
const char* prio_name(u64 p) {
    static const char* n[] = {"?", "?", "V", "D", "I", "W", "E", "F"};
    return p < 8 ? n[p] : "?";
}
S(__android_log_print) {
    RegVa va(c, 3);
    std::string s = gformat(hp(c.x(2)), va);
    logf("%s/%s: %s\n", prio_name(c.x(0)), c.x(1) ? hp(c.x(1)) : "", s.c_str());
    c.ret(1);
}
S(__android_log_write) {
    logf("%s/%s: %s\n", prio_name(c.x(0)), c.x(1) ? hp(c.x(1)) : "", c.x(2) ? hp(c.x(2)) : "");
    c.ret(1);
}
S(AndroidBitmap_getInfo) { c.ret(u64(i64(-1))); }
S(AndroidBitmap_lockPixels) { c.ret(u64(i64(-1))); }
S(AndroidBitmap_unlockPixels) { c.ret(u64(i64(-1))); }
S(__google_potentially_blocking_region_begin) {}
S(__google_potentially_blocking_region_end) {}

// ---- dynamic linker ----
S(dlopen) {
    if (g_trace) logf("dlopen(%s) -> null\n", c.x(0) ? hp(c.x(0)) : "(null)");
    c.ret(0);
}
S(dlsym) {
    if (g_trace) logf("dlsym(%s) -> null\n", c.x(1) ? hp(c.x(1)) : "(null)");
    c.ret(0);
}
S(dl_iterate_phdr) {   // the unwinder looks for .eh_frame_hdr: offer the one library
    u64 info = gcalloc(1, 64);
    static u64 name = static_str("libcoresdk.so");
    wr<u64>(info, g_image.bias);
    wr<u64>(info + 8, name);
    wr<u64>(info + 16, g_image.phdr);
    wr<u16>(info + 24, g_image.phnum);
    u64 r = call(c.x(0), {info, 64, c.x(1)});
    gfree(info);
    c.ret(r);
}

// ---- C++ runtime ----
S(__cxa_atexit) { c.ret(0); }
S(__cxa_finalize) {}
S(__stack_chk_fail) { fatal("stack corruption detected in the vendor library (lr %#llx)", (unsigned long long)c.lr()); }

// ---- locale / wide chars (C locale, 32-bit wchar_t) ----
S(setlocale) { static u64 cl = static_str("C"); c.ret(cl); }
S(__ctype_get_mb_cur_max) { c.ret(1); }
S(btowc) { i32 v = i32(c.x(0)); c.ret(v >= 0 && v < 128 ? u64(v) : u64(u32(-1))); }
S(wctob) { u32 v = u32(c.x(0)); c.ret(v < 128 ? u64(v) : u64(i64(-1))); }
S(mbrtowc) {
    u64 pwc = c.x(0), s = c.x(1), n = c.x(2);
    if (!s) { c.ret(0); return; }
    if (!n) { c.ret(u64(i64(-2))); return; }
    u8 ch = rd<u8>(s);
    if (pwc) wr<u32>(pwc, ch);
    c.ret(ch ? 1 : 0);
}
S(wcrtomb) {
    u64 s = c.x(0); u32 w = u32(c.x(1));
    if (!s) { c.ret(1); return; }
    if (w > 0xff) { set_errno(84); c.ret(u64(i64(-1))); return; }
    wr<u8>(s, u8(w));
    c.ret(1);
}
S(wctype) {
    static const char* names[] = {"alnum", "alpha", "blank", "cntrl", "digit", "graph", "lower",
                                  "print", "punct", "space", "upper", "xdigit"};
    const char* n = hp(c.x(0));
    for (int i = 0; i < 12; ++i) if (!std::strcmp(n, names[i])) { c.ret(u64(i + 1)); return; }
    c.ret(0);
}
S(iswctype) {
    u32 w = u32(c.x(0)); u64 t = c.x(1);
    if (w >= 128) { c.ret(0); return; }
    int ch = int(w); bool r = false;
    switch (t) {
    case 1: r = std::isalnum(ch); break; case 2: r = std::isalpha(ch); break;
    case 3: r = ch == ' ' || ch == '\t'; break; case 4: r = std::iscntrl(ch); break;
    case 5: r = std::isdigit(ch); break; case 6: r = std::isgraph(ch); break;
    case 7: r = std::islower(ch); break; case 8: r = std::isprint(ch); break;
    case 9: r = std::ispunct(ch); break; case 10: r = std::isspace(ch); break;
    case 11: r = std::isupper(ch); break; case 12: r = std::isxdigit(ch); break;
    default: break;
    }
    c.ret(r ? 1 : 0);
}
S(towlower) { u32 w = u32(c.x(0)); c.ret(w < 128 ? u64(std::tolower(int(w))) : w); }
S(towupper) { u32 w = u32(c.x(0)); c.ret(w < 128 ? u64(std::toupper(int(w))) : w); }
S(wcslen) { u64 n = 0; for (u64 p = c.x(0); rd<u32>(p); p += 4) ++n; c.ret(n); }
S(wcscoll) {
    for (u64 a = c.x(0), b = c.x(1);; a += 4, b += 4) {
        u32 x = rd<u32>(a), y = rd<u32>(b);
        if (x != y || !x) { c.ret(x < y ? u64(i64(-1)) : x > y ? 1 : 0); return; }
    }
}
S(wcsxfrm) {
    u64 n = 0; for (u64 p = c.x(1); rd<u32>(p); p += 4) ++n;
    if (c.x(2) > n) std::memcpy(H(c.x(0)), H(c.x(1)), 4 * (n + 1));
    c.ret(n);
}
S(wmemchr) {
    u32 w = u32(c.x(1));
    for (u64 i = 0, p = c.x(0); i < c.x(2); ++i, p += 4) if (rd<u32>(p) == w) { c.ret(p); return; }
    c.ret(0);
}
S(wmemcmp) {
    for (u64 i = 0, a = c.x(0), b = c.x(1); i < c.x(2); ++i, a += 4, b += 4) {
        u32 x = rd<u32>(a), y = rd<u32>(b);
        if (x != y) { c.ret(x < y ? u64(i64(-1)) : 1); return; }
    }
    c.ret(0);
}
S(wmemcpy) { std::memcpy(H(c.x(0)), H(c.x(1)), 4 * c.x(2)); c.ret(c.x(0)); }
S(wmemmove) { std::memmove(H(c.x(0)), H(c.x(1)), 4 * c.x(2)); c.ret(c.x(0)); }
S(wmemset) { for (u64 i = 0; i < c.x(2); ++i) wr<u32>(c.x(0) + 4 * i, u32(c.x(1))); c.ret(c.x(0)); }

// ---- mmap: anonymous only (file mappings are read into memory) ----
S(mmap) {
    u64 len = c.x(1); i32 fd = i32(c.x(4));
    u64 p = gmmap(len);
    if (fd >= 0) {
        i64 off = i64(c.x(5));
#ifdef _WIN32   // a copy of the file's bytes, read at [off] without moving the fd
        i64 r = -1;
        i64 was = ::_lseeki64(fd, 0, SEEK_CUR);
        if (was >= 0 && ::_lseeki64(fd, off, SEEK_SET) >= 0) {
            r = ::_read(fd, H(p), unsigned(len));
            ::_lseeki64(fd, was, SEEK_SET);
        }
#else
        i64 r = ::pread(fd, H(p), len, off);
#endif
        if (r < 0) { gmunmap(p, len); set_errno(errno); c.ret(u64(i64(-1))); return; }
    }
    c.ret(p);
}
S(munmap) { gmunmap(c.x(0), c.x(1)); c.ret(0); }
#undef S

const ImportDef kDefs[] = {
#define E(n) {#n, sh_##n}
    E(time), E(gettimeofday), E(clock_gettime), E(localtime_r), E(localtime), E(strftime),
    E(wcsftime), E(nanosleep), E(usleep), E(gettid), E(syscall), E(uname), E(__errno),
    E(__android_log_print), E(__android_log_write), E(AndroidBitmap_getInfo),
    E(AndroidBitmap_lockPixels), E(AndroidBitmap_unlockPixels),
    E(__google_potentially_blocking_region_begin), E(__google_potentially_blocking_region_end),
    E(dlopen), E(dlsym), E(dl_iterate_phdr), E(__cxa_atexit), E(__cxa_finalize),
    E(__stack_chk_fail), E(setlocale), E(__ctype_get_mb_cur_max), E(btowc), E(wctob),
    E(mbrtowc), E(wcrtomb), E(wctype), E(iswctype), E(towlower), E(towupper), E(wcslen),
    E(wcscoll), E(wcsxfrm), E(wmemchr), E(wmemcmp), E(wmemcpy), E(wmemmove), E(wmemset),
    E(mmap), E(munmap),
#undef E
};
}  // namespace

void register_misc() { register_imports(kDefs, sizeof kDefs / sizeof kDefs[0]); }

}  // namespace mb
