// zlib gz* shims (the vendor library reads its gzipped calibration files with them).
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

}  // namespace

void register_zlib() { register_imports(kDefs, sizeof kDefs / sizeof kDefs[0]); }


}  // namespace mb
