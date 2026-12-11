// pthread shims. Guest mutex / cond objects carry a magic and a handle id to a host
// object (created lazily, so static initializers — all zeros, or bionic's recursive
// initializer — work).
#include "mb.h"

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <map>
#include <memory>
#include <mutex>
#include <thread>
#include <unordered_map>

namespace mb {

namespace {
#define S(n) void sh_##n(Cpu& c)
constexpr u32 kMutexMagic = 0x584d424d, kCondMagic = 0x434d424d;   // "MBMX", "MBMC"
constexpr int kEBUSY = 16, kETIMEDOUT = 110;

std::mutex g_mu;
std::map<u32, std::unique_ptr<std::recursive_mutex>> g_mutexes;
std::map<u32, std::unique_ptr<std::condition_variable_any>> g_conds;
u32 g_next = 1;

std::recursive_mutex& mutex_of(u64 m) {
    std::lock_guard lk(g_mu);
    if (rd<u32>(m + 8) != kMutexMagic) {
        u32 id = g_next++;
        g_mutexes[id] = std::make_unique<std::recursive_mutex>();
        wr<u32>(m + 12, id);
        wr<u32>(m + 8, kMutexMagic);
    }
    return *g_mutexes.at(rd<u32>(m + 12));
}
std::condition_variable_any& cond_of(u64 cv) {
    std::lock_guard lk(g_mu);
    if (rd<u32>(cv + 8) != kCondMagic) {
        u32 id = g_next++;
        g_conds[id] = std::make_unique<std::condition_variable_any>();
        wr<u32>(cv + 12, id);
        wr<u32>(cv + 8, kCondMagic);
    }
    return *g_conds.at(rd<u32>(cv + 12));
}

S(pthread_mutexattr_init) { wr<u32>(c.x(0), 0); c.ret(0); }
S(pthread_mutexattr_destroy) { c.ret(0); }
S(pthread_mutexattr_settype) { wr<u32>(c.x(0), u32(c.x(1))); c.ret(0); }
S(pthread_mutex_init) {
    u64 m = c.x(0);
    std::memset(H(m), 0, 40);
    wr<u32>(m, c.x(1) ? rd<u32>(c.x(1)) << 14 : 0);
    mutex_of(m);
    c.ret(0);
}
S(pthread_mutex_destroy) {
    u64 m = c.x(0);
    std::lock_guard lk(g_mu);
    if (rd<u32>(m + 8) == kMutexMagic) { g_mutexes.erase(rd<u32>(m + 12)); wr<u32>(m + 8, 0); }
    c.ret(0);
}
S(pthread_mutex_lock) { mutex_of(c.x(0)).lock(); c.ret(0); }
S(pthread_mutex_trylock) { c.ret(mutex_of(c.x(0)).try_lock() ? 0 : kEBUSY); }
S(pthread_mutex_unlock) { mutex_of(c.x(0)).unlock(); c.ret(0); }

S(pthread_cond_init) { std::memset(H(c.x(0)), 0, 48); cond_of(c.x(0)); c.ret(0); }
S(pthread_cond_destroy) {
    u64 cv = c.x(0);
    std::lock_guard lk(g_mu);
    if (rd<u32>(cv + 8) == kCondMagic) { g_conds.erase(rd<u32>(cv + 12)); wr<u32>(cv + 8, 0); }
    c.ret(0);
}
S(pthread_cond_signal) { cond_of(c.x(0)).notify_one(); c.ret(0); }
S(pthread_cond_broadcast) { cond_of(c.x(0)).notify_all(); c.ret(0); }
S(pthread_cond_wait) {
    auto& cv = cond_of(c.x(0));
    auto& m = mutex_of(c.x(1));
    cv.wait(m);
    c.ret(0);
}
S(pthread_cond_timedwait) {   // abstime is CLOCK_REALTIME
    auto& cv = cond_of(c.x(0));
    auto& m = mutex_of(c.x(1));
    u64 ts = c.x(2);
    auto until = std::chrono::system_clock::time_point(
        std::chrono::duration_cast<std::chrono::system_clock::duration>(
            std::chrono::seconds(rd<i64>(ts)) + std::chrono::nanoseconds(rd<i64>(ts + 8))));
    c.ret(cv.wait_until(m, until) == std::cv_status::timeout ? kETIMEDOUT : 0);
}

S(pthread_attr_init) { std::memset(H(c.x(0)), 0, 56); c.ret(0); }
S(pthread_attr_destroy) { c.ret(0); }
S(pthread_attr_setdetachstate) { wr<u32>(c.x(0), u32(c.x(1))); c.ret(0); }
S(pthread_create) {
    bool detached = c.x(1) && rd<u32>(c.x(1)) == 1;
    u64 id = spawn_thread(c.x(2), c.x(3), detached);
    wr<u64>(c.x(0), id);
    c.ret(0);
}
S(pthread_join) {
    u64 r = 0;
    if (!join_thread(c.x(0), &r)) { c.ret(3 /* ESRCH */); return; }
    if (c.x(1)) wr<u64>(c.x(1), r);
    c.ret(0);
}

std::atomic<u32> g_next_key{1};
thread_local std::unordered_map<u32, u64> t_specific;
S(pthread_key_create) { wr<u32>(c.x(0), g_next_key++); c.ret(0); }
S(pthread_key_delete) { c.ret(0); }
S(pthread_getspecific) {
    auto it = t_specific.find(u32(c.x(0)));
    c.ret(it == t_specific.end() ? 0 : it->second);
}
S(pthread_setspecific) { t_specific[u32(c.x(0))] = c.x(1); c.ret(0); }

S(pthread_once) {   // bionic pthread_once_t: an int, 0 = not run
    u64 once = c.x(0), fn = c.x(1);
    auto* st = reinterpret_cast<std::atomic<i32>*>(H(once));
    i32 expected = 0;
    if (st->compare_exchange_strong(expected, 1)) {
        call(fn);
        st->store(2);
    } else {
        while (st->load() != 2) std::this_thread::yield();
    }
    c.ret(0);
}
#undef S

const ImportDef kDefs[] = {
#define E(n) {#n, sh_##n}
    E(pthread_mutexattr_init), E(pthread_mutexattr_destroy), E(pthread_mutexattr_settype),
    E(pthread_mutex_init), E(pthread_mutex_destroy), E(pthread_mutex_lock),
    E(pthread_mutex_trylock), E(pthread_mutex_unlock), E(pthread_cond_init),
    E(pthread_cond_destroy), E(pthread_cond_signal), E(pthread_cond_broadcast),
    E(pthread_cond_wait), E(pthread_cond_timedwait), E(pthread_attr_init),
    E(pthread_attr_destroy), E(pthread_attr_setdetachstate), E(pthread_create),
    E(pthread_join), E(pthread_key_create), E(pthread_key_delete), E(pthread_getspecific),
    E(pthread_setspecific), E(pthread_once),
#undef E
};
}  // namespace

void register_pthread() { register_imports(kDefs, sizeof kDefs / sizeof kDefs[0]); }

}  // namespace mb
