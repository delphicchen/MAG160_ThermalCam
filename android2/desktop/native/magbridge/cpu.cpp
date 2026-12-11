// The ARM64 JIT (Dynarmic), trampolines into host shims, guest calls and guest threads.
#include "mb.h"

#include <atomic>
#include <chrono>
#include <map>
#include <memory>
#include <mutex>
#include <thread>

#include <dynarmic/interface/A64/a64.h>
#include <dynarmic/interface/A64/config.h>
#include <dynarmic/interface/exclusive_monitor.h>

namespace mb {

namespace {
constexpr u32 kSvcReturn = 0xffff;            // "the guest function returned"
constexpr u32 kSvcMax = kStubSize / 8;
constexpr int kMaxCpus = 64;

struct StubEntry { const char* name; Shim fn; };
std::vector<StubEntry> g_stubs(1, StubEntry{"<none>", nullptr});
std::mutex g_stub_mu;

void** g_page_table = nullptr;
std::unique_ptr<Dynarmic::ExclusiveMonitor> g_monitor;
std::mutex g_cpu_id_mu;
bool g_cpu_id_used[kMaxCpus];

u32 svc(u32 imm) { return 0xd4000001u | (imm << 5); }
constexpr u32 kRet = 0xd65f03c0u;

template <class T> bool cas(u64 a, T value, T expected) {
    return __atomic_compare_exchange_n(reinterpret_cast<T*>(H(a)), &expected, value, false,
                                       __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST);
}
}  // namespace

// One JIT per guest thread per nesting depth (a shim that calls back into the guest
// runs that call on the next depth's JIT: a JIT is not re-entrant).
struct Cpu::Impl final : Dynarmic::A64::UserCallbacks {
    Cpu* self;
    std::unique_ptr<Dynarmic::A64::Jit> jit;
    u64 tpidr = 0;
    int cpu_id = -1;

    explicit Impl(Cpu* s, u64 tls) : self(s), tpidr(tls) {
        {
            std::lock_guard lk(g_cpu_id_mu);
            for (int i = 0; i < kMaxCpus; ++i) if (!g_cpu_id_used[i]) { g_cpu_id_used[i] = true; cpu_id = i; break; }
        }
        if (cpu_id < 0) fatal("more than %d guest CPUs", kMaxCpus);
        Dynarmic::A64::UserConfig cfg;
        cfg.callbacks = this;
        cfg.processor_id = size_t(cpu_id);
        cfg.global_monitor = g_monitor.get();
        cfg.tpidr_el0 = &tpidr;
        cfg.page_table = g_page_table;
        cfg.page_table_address_space_bits = 32;
        cfg.silently_mirror_page_table = false;
        cfg.enable_cycle_counting = false;
        cfg.wall_clock_cntpct = false;
        cfg.code_cache_size = 64u << 20;
        jit = std::make_unique<Dynarmic::A64::Jit>(cfg);
    }
    ~Impl() override {
        std::lock_guard lk(g_cpu_id_mu);
        g_cpu_id_used[cpu_id] = false;
    }

    [[noreturn]] void bad(u64 a, const char* what) {
        fatal("guest %s at %#llx (pc %#llx, lr %#llx)", what, (unsigned long long)a,
              (unsigned long long)jit->GetPC(), (unsigned long long)jit->GetRegister(30));
    }
    template <class T> T load(u64 a) { if (!in_guest(a, sizeof(T))) bad(a, "read"); return rd<T>(a); }
    template <class T> void store(u64 a, T v) { if (!in_guest(a, sizeof(T))) bad(a, "write"); wr<T>(a, v); }

    std::optional<u32> MemoryReadCode(u64 a) override {
        if (!in_guest(a, 4)) bad(a, "instruction fetch");
        return rd<u32>(a);
    }
    u8 MemoryRead8(u64 a) override { return load<u8>(a); }
    u16 MemoryRead16(u64 a) override { return load<u16>(a); }
    u32 MemoryRead32(u64 a) override { return load<u32>(a); }
    u64 MemoryRead64(u64 a) override { return load<u64>(a); }
    Dynarmic::A64::Vector MemoryRead128(u64 a) override { return {load<u64>(a), load<u64>(a + 8)}; }
    void MemoryWrite8(u64 a, u8 v) override { store(a, v); }
    void MemoryWrite16(u64 a, u16 v) override { store(a, v); }
    void MemoryWrite32(u64 a, u32 v) override { store(a, v); }
    void MemoryWrite64(u64 a, u64 v) override { store(a, v); }
    void MemoryWrite128(u64 a, Dynarmic::A64::Vector v) override { store(a, v[0]); store(a + 8, v[1]); }
    bool MemoryWriteExclusive8(u64 a, u8 v, u8 e) override { if (!in_guest(a, 1)) bad(a, "write"); return cas<u8>(a, v, e); }
    bool MemoryWriteExclusive16(u64 a, u16 v, u16 e) override { if (!in_guest(a, 2)) bad(a, "write"); return cas<u16>(a, v, e); }
    bool MemoryWriteExclusive32(u64 a, u32 v, u32 e) override { if (!in_guest(a, 4)) bad(a, "write"); return cas<u32>(a, v, e); }
    bool MemoryWriteExclusive64(u64 a, u64 v, u64 e) override { if (!in_guest(a, 8)) bad(a, "write"); return cas<u64>(a, v, e); }
    bool MemoryWriteExclusive128(u64 a, Dynarmic::A64::Vector v, Dynarmic::A64::Vector e) override {
        if (!in_guest(a, 16)) bad(a, "write");
        unsigned __int128 ev = (unsigned __int128)e[1] << 64 | e[0], nv = (unsigned __int128)v[1] << 64 | v[0];
        return __sync_bool_compare_and_swap(reinterpret_cast<unsigned __int128*>(H(a)), ev, nv);   // -mcx16
    }

    void InterpreterFallback(u64 pc, size_t) override {
        fatal("instruction Dynarmic does not implement at %#llx: %08x", (unsigned long long)pc, rd<u32>(pc));
    }
    void CallSVC(u32 swi) override;
    void ExceptionRaised(u64 pc, Dynarmic::A64::Exception e) override {
        using E = Dynarmic::A64::Exception;
        if (e == E::Yield || e == E::WaitForEvent || e == E::SendEvent || e == E::SendEventLocal ||
            e == E::WaitForInterrupt) return;
        fatal("guest exception %d at %#llx (insn %08x, lr %#llx)", int(e), (unsigned long long)pc,
              in_guest(pc, 4) ? rd<u32>(pc) : 0u, (unsigned long long)jit->GetRegister(30));
    }
    void AddTicks(u64) override {}
    u64 GetTicksRemaining() override { return 1ull << 40; }
    u64 GetCNTPCT() override {
        auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count();
        return u64(ns) * 6 / 10;   // cntfrq 600 MHz
    }
};

u64 Cpu::x(int i) const { return i == 31 ? impl->jit->GetSP() : impl->jit->GetRegister(size_t(i)); }
void Cpu::set_x(int i, u64 v) { impl->jit->SetRegister(size_t(i), v); }
double Cpu::d(int i) const { u64 b = impl->jit->GetVector(size_t(i))[0]; double v; std::memcpy(&v, &b, 8); return v; }
float Cpu::f(int i) const { u32 b = u32(impl->jit->GetVector(size_t(i))[0]); float v; std::memcpy(&v, &b, 4); return v; }
void Cpu::ret_d(double v) { u64 b; std::memcpy(&b, &v, 8); impl->jit->SetVector(0, {b, 0}); }
void Cpu::ret_f(float v) { u32 b; std::memcpy(&b, &v, 4); impl->jit->SetVector(0, {u64(b), 0}); }
void Cpu::ret_q(u64 lo, u64 hi) { impl->jit->SetVector(0, {lo, hi}); }
u64 Cpu::sp() const { return impl->jit->GetSP(); }
u64 Cpu::pc() const { return impl->jit->GetPC(); }

// ---- guest threads -------------------------------------------------------------------
struct ThreadCtx {
    std::vector<std::unique_ptr<Cpu>> cpus;   // by nesting depth
    int depth = -1;
    u64 stack_lo = 0, stack_hi = 0, tls = 0;
    i32 tid = 0;
};

namespace {
thread_local ThreadCtx* t_ctx = nullptr;
std::mutex g_thread_mu;
std::vector<u64> g_free_stacks;
u64 g_next_stack = kStackBase;
std::atomic<i32> g_next_tid{1000};

void alloc_stack(ThreadCtx& t) {
    std::lock_guard lk(g_thread_mu);
    u64 lo;
    if (!g_free_stacks.empty()) { lo = g_free_stacks.back(); g_free_stacks.pop_back(); }
    else {
        lo = g_next_stack;
        if (lo + kStackSize > kGuestSize) fatal("too many guest threads");
        g_next_stack += kStackSize;
    }
    t.stack_lo = lo;
    t.stack_hi = lo + kStackSize;
    t.tls = lo;                                  // the TLS page: bionic slots
    std::memset(H(t.tls), 0, kPageSize);
    wr<u64>(t.tls + 0x28, 0x5f3759df0badc0deull);  // TLS_SLOT_STACK_GUARD
    t.tid = g_next_tid++;
}

void free_stack(ThreadCtx& t) {
    std::lock_guard lk(g_thread_mu);
    g_free_stacks.push_back(t.stack_lo);
}

ThreadCtx& ctx() {
    if (!t_ctx) {                                // a host thread entering the guest first time
        t_ctx = new ThreadCtx;
        alloc_stack(*t_ctx);
    }
    return *t_ctx;
}

struct GThread {
    std::thread host;
    u64 ret = 0;
    bool detached = false;
};
std::map<u64, std::unique_ptr<GThread>> g_threads;
u64 g_next_thread_id = 1;
}  // namespace

i32 guest_tid() { return ctx().tid; }
u64 current_tls() { return ctx().tls; }

void Cpu::Impl::CallSVC(u32 swi) {
    if (swi == kSvcReturn) { jit->HaltExecution(); return; }
    if (swi >= g_stubs.size() || !g_stubs[swi].fn) fatal("svc #%u with no shim", swi);
    const StubEntry& s = g_stubs[swi];
    if (g_trace) {
        if (g_trace >= 2)
            logf("[%d] %s(%#llx, %#llx, %#llx, %#llx) lr=%#llx\n", ctx().tid, s.name,
                 (unsigned long long)jit->GetRegister(0), (unsigned long long)jit->GetRegister(1),
                 (unsigned long long)jit->GetRegister(2), (unsigned long long)jit->GetRegister(3),
                 (unsigned long long)jit->GetRegister(30));
        else logf("[%d] %s\n", ctx().tid, s.name);
    }
    s.fn(*self);
}

void cpu_init() {
    g_monitor = std::make_unique<Dynarmic::ExclusiveMonitor>(kMaxCpus);
    g_page_table = new void*[1ull << 20]();
    for (u64 page = kStubBase / kPageSize; page < kGuestSize / kPageSize; ++page)
        g_page_table[page] = H(page * kPageSize);
    wr<u32>(kStubBase, svc(kSvcReturn));   // stub 0 = the return trap
    wr<u32>(kStubBase + 4, kRet);
}

u32 add_stub(const char* name, Shim fn) {
    std::lock_guard lk(g_stub_mu);
    u32 idx = u32(g_stubs.size());
    if (idx >= kSvcMax || idx == kSvcReturn) fatal("out of stubs");
    g_stubs.push_back({name, fn});
    wr<u32>(stub_addr(idx), svc(idx));
    wr<u32>(stub_addr(idx) + 4, kRet);
    return idx;
}
u64 stub_addr(u32 idx) { return kStubBase + u64(idx) * 8; }
const char* stub_name(u32 idx) { return idx < g_stubs.size() ? g_stubs[idx].name : "?"; }
u64 make_callback(const char* name, Shim fn) { return stub_addr(add_stub(name, fn)); }

void hook_function(u64 fn, const char* name, Shim shim) {
    u32 idx = add_stub(name, shim);
    wr<u32>(fn, svc(idx));
    wr<u32>(fn + 4, kRet);
}

u64 call(u64 fn, std::initializer_list<u64> args) {
    ThreadCtx& t = ctx();
    int d = t.depth + 1;
    while (int(t.cpus.size()) <= d) {
        auto c = std::make_unique<Cpu>();
        c->impl = new Cpu::Impl(c.get(), t.tls);
        t.cpus.push_back(std::move(c));
    }
    Cpu& c = *t.cpus[size_t(d)];
    u64 sp = d == 0 ? t.stack_hi : ((t.cpus[size_t(d - 1)]->sp() - 512) & ~u64(15));
    if (args.size() > 8) {
        u64 n = args.size() - 8;
        sp = (sp - n * 8) & ~u64(15);
        u64 i = 0;
        for (auto it = args.begin() + 8; it != args.end(); ++it) wr<u64>(sp + 8 * i++, *it);
    }
    auto& jit = *c.impl->jit;
    jit.ClearHalt();
    int i = 0;
    for (u64 a : args) { if (i < 8) jit.SetRegister(size_t(i), a); ++i; }
    jit.SetRegister(30, kStubBase);             // returns into "svc #0xffff"
    jit.SetSP(sp);
    jit.SetPC(fn);
    jit.SetPstate(0);
    c.impl->tpidr = t.tls;
    int saved = t.depth;
    t.depth = d;
    jit.Run();
    t.depth = saved;
    u64 pc = jit.GetPC();
    if (pc != kStubBase + 4) fatal("guest call to %#llx halted at pc %#llx", (unsigned long long)fn, (unsigned long long)pc);
    return jit.GetRegister(0);
}

u64 spawn_thread(u64 start, u64 arg, bool detached) {
    auto gt = std::make_unique<GThread>();
    GThread* g = gt.get();
    g->detached = detached;
    u64 id;
    {
        std::lock_guard lk(g_thread_mu);
        id = g_next_thread_id++;
        g_threads[id] = std::move(gt);
    }
    g->host = std::thread([g, start, arg] {
        ctx();
        if (g_trace) logf("[%d] thread start %#llx(%#llx)\n", t_ctx->tid, (unsigned long long)start, (unsigned long long)arg);
        g->ret = call(start, {arg});
        if (g_trace) logf("[%d] thread end\n", t_ctx->tid);
        free_stack(*t_ctx);
        // the JITs stay with t_ctx until the host thread exits
        for (auto& c : t_ctx->cpus) { delete c->impl; c->impl = nullptr; }
        delete t_ctx; t_ctx = nullptr;
    });
    if (detached) g->host.detach();
    return id;
}

bool join_thread(u64 id, u64* ret) {
    GThread* g;
    {
        std::lock_guard lk(g_thread_mu);
        auto it = g_threads.find(id);
        if (it == g_threads.end()) return false;
        g = it->second.get();
    }
    if (g->host.joinable()) g->host.join();
    if (ret) *ret = g->ret;
    std::lock_guard lk(g_thread_mu);
    g_threads.erase(id);
    return true;
}

// ---- varargs -------------------------------------------------------------------------
RegVa::RegVa(Cpu& c_, int fixed_gr, int fixed_vr) : c(c_), gr(fixed_gr), vr(fixed_vr), stack(c_.sp()) {}
u64 RegVa::next_int() {
    if (gr < 8) return c.x(gr++);
    u64 v = rd<u64>(stack); stack += 8; return v;
}
double RegVa::next_double() {
    if (vr < 8) return c.d(vr++);
    double v; std::memcpy(&v, H(stack), 8); stack += 8; return v;
}

ListVa::ListVa(u64 p) {
    stack = rd<u64>(p); gr_top = rd<u64>(p + 8); vr_top = rd<u64>(p + 16);
    gr_offs = rd<i32>(p + 24); vr_offs = rd<i32>(p + 28);
}
u64 ListVa::next_int() {
    if (gr_offs < 0) { u64 v = rd<u64>(gr_top + i64(gr_offs)); gr_offs += 8; return v; }
    u64 v = rd<u64>(stack); stack += 8; return v;
}
double ListVa::next_double() {
    double v;
    if (vr_offs < 0) { std::memcpy(&v, H(vr_top + i64(vr_offs)), 8); vr_offs += 16; return v; }
    std::memcpy(&v, H(stack), 8); stack += 8; return v;
}

}  // namespace mb
