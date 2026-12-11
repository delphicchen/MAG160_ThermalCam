// stdio, file descriptors, directories (Linux host for now; Windows comes with step 3).
#include "mb.h"

#include <cerrno>
#include <cstdio>
#include <map>
#include <mutex>

#include <dirent.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/stat.h>
#include <sys/uio.h>
#include <unistd.h>

namespace mb {

namespace {
#define S(n) void sh_##n(Cpu& c)
char* hp(u64 g) { return reinterpret_cast<char*>(H(g)); }

std::mutex g_mu;
std::map<u64, FILE*> g_files;      // guest FILE* token -> host FILE*
std::map<u64, std::pair<DIR*, u64>> g_dirs;   // guest DIR* token -> host DIR*, dirent buffer

FILE* host_file(u64 g) {
    u64 sf = data_import("__sF");
    if (g >= sf && g < sf + 3 * 152) {
        u64 i = (g - sf) / 152;
        return i == 0 ? stdin : i == 1 ? stdout : stderr;
    }
    std::lock_guard lk(g_mu);
    auto it = g_files.find(g);
    if (it == g_files.end()) fatal("unknown FILE* %#llx", (unsigned long long)g);
    return it->second;
}
u64 new_file_token(FILE* f) {
    u64 t = gmalloc(16);
    std::lock_guard lk(g_mu);
    g_files[t] = f;
    return t;
}
void fail() { set_errno(errno); }

int open_flags(u64 g) {   // arm64 Linux O_* -> host
    int f = int(g & 3);
    if (g & 0100) f |= O_CREAT;
    if (g & 0200) f |= O_EXCL;
    if (g & 0400) f |= O_NOCTTY;
    if (g & 01000) f |= O_TRUNC;
    if (g & 02000) f |= O_APPEND;
    if (g & 04000) f |= O_NONBLOCK;
    if (g & 040000) f |= O_DIRECTORY;
    if (g & 0100000) f |= O_NOFOLLOW;
    if (g & 02000000) f |= O_CLOEXEC;
    return f;
}

void put_stat(u64 g, const struct stat& st) {   // arm64 struct stat (128 bytes)
    std::memset(H(g), 0, 128);
    wr<u64>(g + 0, u64(st.st_dev)); wr<u64>(g + 8, u64(st.st_ino));
    wr<u32>(g + 16, u32(st.st_mode)); wr<u32>(g + 20, u32(st.st_nlink));
    wr<u32>(g + 24, u32(st.st_uid)); wr<u32>(g + 28, u32(st.st_gid));
    wr<u64>(g + 32, u64(st.st_rdev)); wr<i64>(g + 48, i64(st.st_size));
    wr<i32>(g + 56, i32(st.st_blksize)); wr<i64>(g + 64, i64(st.st_blocks));
    wr<i64>(g + 72, i64(st.st_atim.tv_sec)); wr<i64>(g + 80, i64(st.st_atim.tv_nsec));
    wr<i64>(g + 88, i64(st.st_mtim.tv_sec)); wr<i64>(g + 96, i64(st.st_mtim.tv_nsec));
    wr<i64>(g + 104, i64(st.st_ctim.tv_sec)); wr<i64>(g + 112, i64(st.st_ctim.tv_nsec));
}

S(fopen) {
    const char* path = hp(c.x(0)); const char* mode = hp(c.x(1));
    FILE* f = std::fopen(path, mode);
    if (g_trace) logf("fopen(%s, %s) -> %s\n", path, mode, f ? "ok" : "fail");
    if (!f) { fail(); c.ret(0); return; }
    c.ret(new_file_token(f));
}
S(fdopen) {
    FILE* f = ::fdopen(int(c.x(0)), hp(c.x(1)));
    if (!f) { fail(); c.ret(0); return; }
    c.ret(new_file_token(f));
}
S(fclose) {
    FILE* f = host_file(c.x(0));
    { std::lock_guard lk(g_mu); g_files.erase(c.x(0)); }
    gfree(c.x(0));
    c.ret(u64(i64(std::fclose(f))));
}
S(fread) { c.ret(std::fread(H(c.x(0)), c.x(1), c.x(2), host_file(c.x(3)))); }
S(fwrite) { c.ret(std::fwrite(H(c.x(0)), c.x(1), c.x(2), host_file(c.x(3)))); }
S(fgets) {
    char* r = std::fgets(hp(c.x(0)), int(c.x(1)), host_file(c.x(2)));
    c.ret(r ? c.x(0) : 0);
}
S(fputs) { c.ret(u64(i64(std::fputs(hp(c.x(0)), host_file(c.x(1)))))); }
S(fputc) { c.ret(u64(i64(std::fputc(int(c.x(0)), host_file(c.x(1)))))); }
S(putc) { c.ret(u64(i64(std::fputc(int(c.x(0)), host_file(c.x(1)))))); }
S(getc) { c.ret(u64(i64(std::fgetc(host_file(c.x(0)))))); }
S(ungetc) { c.ret(u64(i64(std::ungetc(int(c.x(0)), host_file(c.x(1)))))); }
S(getwc) { c.ret(u64(i64(std::fgetc(host_file(c.x(0)))))); }
S(putwc) { u32 w = u32(c.x(0)); c.ret(u64(i64(std::fputc(w < 256 ? int(w) : '?', host_file(c.x(1)))))); }
S(ungetwc) { c.ret(u64(i64(std::ungetc(int(c.x(0)), host_file(c.x(1)))))); }
S(fseek) { c.ret(u64(i64(std::fseek(host_file(c.x(0)), long(i64(c.x(1))), int(c.x(2)))))); }
S(ftell) { c.ret(u64(i64(std::ftell(host_file(c.x(0)))))); }
S(rewind) { std::rewind(host_file(c.x(0))); }
S(feof) { c.ret(u64(std::feof(host_file(c.x(0))))); }
S(fflush) { c.ret(u64(i64(std::fflush(c.x(0) ? host_file(c.x(0)) : nullptr)))); }
S(fileno) { c.ret(u64(i64(::fileno(host_file(c.x(0)))))); }
S(setvbuf) { c.ret(0); }
S(fprintf) {
    RegVa va(c, 2);
    std::string s = gformat(hp(c.x(1)), va);
    c.ret(std::fwrite(s.data(), 1, s.size(), host_file(c.x(0))));
}
S(printf) {
    RegVa va(c, 1);
    std::string s = gformat(hp(c.x(0)), va);
    c.ret(std::fwrite(s.data(), 1, s.size(), stdout));
}
S(fscanf) {   // reads one line at most: enough for the vendor's config parsing
    FILE* f = host_file(c.x(0));
    char line[4096];
    long pos = std::ftell(f);
    if (!std::fgets(line, sizeof line, f)) { c.ret(u64(i64(-1))); return; }
    RegVa va(c, 2);
    int used = 0;
    int r = gscanf(line, hp(c.x(1)), va, &used);
    std::fseek(f, pos + used, SEEK_SET);
    c.ret(u64(i64(r)));
}

S(open) {
    const char* path = hp(c.x(0));
    int fd = ::open(path, open_flags(c.x(1)), mode_t(c.x(2)));
    if (g_trace) logf("open(%s) -> %d\n", path, fd);
    if (fd < 0) fail();
    c.ret(u64(i64(fd)));
}
S(close) { int r = ::close(int(c.x(0))); if (r) fail(); c.ret(u64(i64(r))); }
S(read) { i64 r = ::read(int(c.x(0)), H(c.x(1)), c.x(2)); if (r < 0) fail(); c.ret(u64(r)); }
S(write) { i64 r = ::write(int(c.x(0)), H(c.x(1)), c.x(2)); if (r < 0) fail(); c.ret(u64(r)); }
S(writev) {
    int n = int(c.x(2));
    std::vector<iovec> v(size_t(n > 0 ? n : 0));
    for (int i = 0; i < n; ++i) {
        v[size_t(i)].iov_base = H(rd<u64>(c.x(1) + 16 * u64(i)));
        v[size_t(i)].iov_len = rd<u64>(c.x(1) + 16 * u64(i) + 8);
    }
    i64 r = ::writev(int(c.x(0)), v.data(), n);
    if (r < 0) fail();
    c.ret(u64(r));
}
S(lseek) { i64 r = ::lseek(int(c.x(0)), off_t(c.x(1)), int(c.x(2))); if (r < 0) fail(); c.ret(u64(r)); }
S(fstat) {
    struct stat st; int r = ::fstat(int(c.x(0)), &st);
    if (r) fail(); else put_stat(c.x(1), st);
    c.ret(u64(i64(r)));
}
S(stat) {
    struct stat st; int r = ::stat(hp(c.x(0)), &st);
    if (g_trace) logf("stat(%s) -> %d\n", hp(c.x(0)), r);
    if (r) fail(); else put_stat(c.x(1), st);
    c.ret(u64(i64(r)));
}
S(access) {
    int r = ::access(hp(c.x(0)), int(c.x(1)));
    if (g_trace) logf("access(%s) -> %d\n", hp(c.x(0)), r);
    if (r) fail();
    c.ret(u64(i64(r)));
}
S(mkdir) { int r = ::mkdir(hp(c.x(0)), mode_t(c.x(1))); if (r) fail(); c.ret(u64(i64(r))); }
S(remove) { int r = std::remove(hp(c.x(0))); if (r) fail(); c.ret(u64(i64(r))); }
S(readlink) {
    i64 r = ::readlink(hp(c.x(0)), hp(c.x(1)), c.x(2));
    if (r < 0) fail();
    c.ret(u64(r));
}
S(mkstemp) { int fd = ::mkstemp(hp(c.x(0))); if (fd < 0) fail(); c.ret(u64(i64(fd))); }
S(fcntl) { int r = ::fcntl(int(c.x(0)), int(c.x(1)), long(c.x(2))); if (r < 0) fail(); c.ret(u64(i64(r))); }
S(ioctl) {
    logf("magbridge: ioctl(%d, %#llx) refused\n", int(c.x(0)), (unsigned long long)c.x(1));
    set_errno(ENOTTY);
    c.ret(u64(i64(-1)));
}
S(pipe) { int r = ::pipe(reinterpret_cast<int*>(H(c.x(0)))); if (r) fail(); c.ret(u64(i64(r))); }
S(poll) {   // struct pollfd has the same layout on both sides
    int r = ::poll(reinterpret_cast<pollfd*>(H(c.x(0))), nfds_t(c.x(1)), int(c.x(2)));
    if (r < 0) fail();
    c.ret(u64(i64(r)));
}
S(opendir) {
    DIR* d = ::opendir(hp(c.x(0)));
    if (!d) { fail(); c.ret(0); return; }
    u64 t = gmalloc(16), buf = gcalloc(1, 280);
    std::lock_guard lk(g_mu);
    g_dirs[t] = {d, buf};
    c.ret(t);
}
S(readdir) {
    std::pair<DIR*, u64> d;
    { std::lock_guard lk(g_mu); d = g_dirs.at(c.x(0)); }
    dirent* e = ::readdir(d.first);
    if (!e) { c.ret(0); return; }
    u64 b = d.second;
    wr<u64>(b, u64(e->d_ino)); wr<i64>(b + 8, 0); wr<u16>(b + 16, 280); wr<u8>(b + 18, e->d_type);
    std::strncpy(hp(b + 19), e->d_name, 255); wr<u8>(b + 19 + 255, 0);
    c.ret(b);
}
S(closedir) {
    std::pair<DIR*, u64> d;
    { std::lock_guard lk(g_mu); d = g_dirs.at(c.x(0)); g_dirs.erase(c.x(0)); }
    ::closedir(d.first);
    gfree(d.second); gfree(c.x(0));
    c.ret(0);
}
#undef S

const ImportDef kDefs[] = {
#define E(n) {#n, sh_##n}
    E(fopen), E(fdopen), E(fclose), E(fread), E(fwrite), E(fgets), E(fputs), E(fputc), E(putc),
    E(getc), E(ungetc), E(getwc), E(putwc), E(ungetwc), E(fseek), E(ftell), E(rewind), E(feof),
    E(fflush), E(fileno), E(setvbuf), E(fprintf), E(printf), E(fscanf), E(open), E(close),
    E(read), E(write), E(writev), E(lseek), E(fstat), E(stat), E(access), E(mkdir), E(remove),
    E(readlink), E(mkstemp), E(fcntl), E(ioctl), E(pipe), E(poll), E(opendir), E(readdir),
    E(closedir),
#undef E
};
}  // namespace

void register_stdio() { register_imports(kDefs, sizeof kDefs / sizeof kDefs[0]); }

}  // namespace mb
