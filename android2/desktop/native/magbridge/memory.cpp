// Guest memory block and the guest heap (malloc family, mmap, static data).
#include "mb.h"

#include <cstdio>
#include <cstdlib>
#include <map>
#include <mutex>

#ifdef _WIN32
#include <windows.h>
#else
#include <sys/mman.h>
#endif

namespace mb {

u8* g_mem = nullptr;
int g_trace = 0;

void logf(const char* fmt, ...) {
    va_list ap; va_start(ap, fmt);
    std::vfprintf(stderr, fmt, ap);
    va_end(ap);
    std::fflush(stderr);
}

void fatal(const char* fmt, ...) {
    va_list ap; va_start(ap, fmt);
    std::fprintf(stderr, "magbridge: fatal: ");
    std::vfprintf(stderr, fmt, ap);
    std::fprintf(stderr, "\n");
    va_end(ap);
    std::fflush(stderr);
    std::abort();
}

// ---- heap ---------------------------------------------------------------------------
// Small blocks (header + size <= 32 KiB) come from power-of-two bins; larger ones are
// page-rounded and kept in an address-ordered free map with coalescing. A 16-byte header
// in front of every block records its kind and the requested size.
namespace {
std::mutex g_heap_mu;
u64 g_heap_top = kHeapBase;
constexpr int kBins = 12;                     // 16 B .. 32 KiB
std::vector<u64> g_bins[kBins];
std::map<u64, u64> g_large_free;              // block start -> size
constexpr u64 kSmallTag = 0x5a00000000000000ull, kLargeTag = 0xa500000000000000ull;
constexpr u64 kTagMask = 0xff00000000000000ull;
u64 g_data_top = kDataBase;

u64 bump(u64 size, u64 align) {
    u64 p = (g_heap_top + align - 1) & ~(align - 1);
    if (p + size > kStackBase) fatal("guest heap exhausted (%llu MiB in use)",
                                     (unsigned long long)((g_heap_top - kHeapBase) >> 20));
    g_heap_top = p + size;
    return p;
}

u64 large_take(u64 size) {
    for (auto it = g_large_free.begin(); it != g_large_free.end(); ++it) {
        if (it->second < size) continue;
        u64 p = it->first, rest = it->second - size;
        g_large_free.erase(it);
        if (rest) g_large_free[p + size] = rest;
        return p;
    }
    return bump(size, kPageSize);
}

void large_give(u64 p, u64 size) {
    auto next = g_large_free.lower_bound(p);
    if (next != g_large_free.end() && p + size == next->first) {
        size += next->second; g_large_free.erase(next);
    }
    auto prev = g_large_free.lower_bound(p);
    if (prev != g_large_free.begin()) {
        --prev;
        if (prev->first + prev->second == p) { prev->second += size; return; }
    }
    g_large_free[p] = size;
}
}  // namespace

void mem_init() {
#ifdef _WIN32
    g_mem = static_cast<u8*>(VirtualAlloc(nullptr, kGuestSize, MEM_RESERVE | MEM_COMMIT, PAGE_READWRITE));
    if (!g_mem) fatal("VirtualAlloc of the guest space failed");
#else
    void* p = mmap(nullptr, kGuestSize, PROT_READ | PROT_WRITE,
                   MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (p == MAP_FAILED) fatal("mmap of the guest space failed");
    g_mem = static_cast<u8*>(p);
#endif
}

u64 gmalloc(u64 n) {
    if (n == 0) n = 1;
    std::lock_guard lk(g_heap_mu);
    u64 total = n + 16;
    if (total <= (16ull << (kBins - 1))) {
        int cls = 0;
        while ((16ull << cls) < total) ++cls;
        u64 h;
        if (!g_bins[cls].empty()) { h = g_bins[cls].back(); g_bins[cls].pop_back(); }
        else h = bump(16ull << cls, 16);
        wr<u64>(h, kSmallTag | u64(cls));
        wr<u64>(h + 8, n);
        return h + 16;
    }
    u64 size = (total + kPageSize - 1) & ~(kPageSize - 1);
    u64 h = large_take(size);
    wr<u64>(h, kLargeTag | size);
    wr<u64>(h + 8, n);
    return h + 16;
}

static u64 block_usable(u64 p) {
    u64 tag = rd<u64>(p - 16);
    if ((tag & kTagMask) == kSmallTag) return (16ull << (tag & 0xff)) - 16;
    if ((tag & kTagMask) == kLargeTag) return (tag & ~kTagMask) - 16;
    fatal("free/realloc of a pointer the guest heap did not hand out: %#llx", (unsigned long long)p);
}

void gfree(u64 p) {
    if (!p) return;
    std::lock_guard lk(g_heap_mu);
    u64 h = p - 16, tag = rd<u64>(h);
    if ((tag & kTagMask) == kSmallTag) { wr<u64>(h, 0); g_bins[tag & 0xff].push_back(h); return; }
    if ((tag & kTagMask) == kLargeTag) { wr<u64>(h, 0); large_give(h, tag & ~kTagMask); return; }
    fatal("free of a pointer the guest heap did not hand out: %#llx", (unsigned long long)p);
}

u64 gcalloc(u64 n, u64 size) {
    u64 total = n * size;
    if (size && total / size != n) return 0;
    u64 p = gmalloc(total);
    std::memset(H(p), 0, total ? total : 1);
    return p;
}

u64 grealloc(u64 p, u64 n) {
    if (!p) return gmalloc(n);
    if (n == 0) { gfree(p); return 0; }
    u64 have;
    { std::lock_guard lk(g_heap_mu); have = block_usable(p); }
    if (n <= have) { wr<u64>(p - 8, n); return p; }
    u64 q = gmalloc(n);
    u64 old_n = rd<u64>(p - 8);
    std::memcpy(H(q), H(p), old_n < n ? old_n : n);
    gfree(p);
    return q;
}

u64 gmmap(u64 len) {
    len = (len + kPageSize - 1) & ~(kPageSize - 1);
    u64 p;
    { std::lock_guard lk(g_heap_mu); p = large_take(len); }
    std::memset(H(p), 0, len);
    return p;
}

void gmunmap(u64 p, u64 len) {
    len = (len + kPageSize - 1) & ~(kPageSize - 1);
    std::lock_guard lk(g_heap_mu);
    large_give(p, len);
}

u64 gstrdup(const char* s) {
    u64 n = std::strlen(s) + 1, p = gmalloc(n);
    std::memcpy(H(p), s, n);
    return p;
}

u64 static_data(u64 size, u64 align) {
    std::lock_guard lk(g_heap_mu);
    u64 p = (g_data_top + align - 1) & ~(align - 1);
    if (p + size > kDataBase + kDataSize) fatal("static data area full");
    g_data_top = p + size;
    std::memset(H(p), 0, size);
    return p;
}

u64 static_str(const char* s) {
    u64 n = std::strlen(s) + 1, p = static_data(n, 1);
    std::memcpy(H(p), s, n);
    return p;
}

}  // namespace mb
