// stdio, file descriptors, directories, on a Linux or a Windows host (MinGW: binary files,
// no symlinks, pipes polled by peeking).
#include "mb.h"

#include <cerrno>
#include <cstdio>
#include <map>
#include <mutex>

#include <dirent.h>
#include <fcntl.h>
#include <sys/stat.h>
#ifdef _WIN32
#include <chrono>
#include <direct.h>
#include <io.h>
#include <thread>
#include <windows.h>
#else
#include <poll.h>
#include <sys/uio.h>
#include <unistd.h>
#endif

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
    if (g & 01000) f |= O_TRUNC;
    if (g & 02000) f |= O_APPEND;
#ifdef _WIN32
    f |= O_BINARY;
#else
    if (g & 0400) f |= O_NOCTTY;
    if (g & 04000) f |= O_NONBLOCK;
    if (g & 040000) f |= O_DIRECTORY;
    if (g & 0100000) f |= O_NOFOLLOW;
    if (g & 02000000) f |= O_CLOEXEC;
#endif
    return f;
}

#ifdef _WIN32
using host_stat = struct _stat64;
int host_fstat(int fd, host_stat* st) { return _fstat64(fd, st); }
int host_pstat(const char* p, host_stat* st) { return _stat64(p, st); }
#else
using host_stat = struct stat;
int host_fstat(int fd, host_stat* st) { return ::fstat(fd, st); }
int host_pstat(const char* p, host_stat* st) { return ::stat(p, st); }
#endif

void put_stat(u64 g, const host_stat& st) {   // arm64 struct stat (128 bytes)
    std::memset(H(g), 0, 128);
    wr<u64>(g + 0, u64(st.st_dev)); wr<u64>(g + 8, u64(st.st_ino));
    wr<u32>(g + 16, u32(st.st_mode)); wr<u32>(g + 20, u32(st.st_nlink));
    wr<u32>(g + 24, u32(st.st_uid)); wr<u32>(g + 28, u32(st.st_gid));
    wr<u64>(g + 32, u64(st.st_rdev)); wr<i64>(g + 48, i64(st.st_size));
#ifdef _WIN32   // S_IFDIR / S_IFREG have the Linux values; whole seconds only
    wr<i32>(g + 56, 4096); wr<i64>(g + 64, (i64(st.st_size) + 511) / 512);
    wr<i64>(g + 72, i64(st.st_atime)); wr<i64>(g + 88, i64(st.st_mtime)); wr<i64>(g + 104, i64(st.st_ctime));
#else
    wr<i32>(g + 56, i32(st.st_blksize)); wr<i64>(g + 64, i64(st.st_blocks));
    wr<i64>(g + 72, i64(st.st_atim.tv_sec)); wr<i64>(g + 80, i64(st.st_atim.tv_nsec));
    wr<i64>(g + 88, i64(st.st_mtim.tv_sec)); wr<i64>(g + 96, i64(st.st_mtim.tv_nsec));
    wr<i64>(g + 104, i64(st.st_ctim.tv_sec)); wr<i64>(g + 112, i64(st.st_ctim.tv_nsec));
#endif
}

/** fopen modes: binary on Windows (the calibration files are). */
std::string file_mode(const char* m) {
    std::string s(m);
#ifdef _WIN32
    if (s.find('b') == std::string::npos) s += 'b';
#endif
    return s;
}

S(fopen) {
    const char* path = hp(c.x(0)); const char* mode = hp(c.x(1));
    FILE* f = std::fopen(path, file_mode(mode).c_str());
    if (g_trace) logf("fopen(%s, %s) -> %s\n", path, mode, f ? "ok" : "fail");
    if (!f) { fail(); c.ret(0); return; }
    c.ret(new_file_token(f));
}
S(fdopen) {
#ifdef _WIN32
    FILE* f = ::_fdopen(int(c.x(0)), file_mode(hp(c.x(1))).c_str());
#else
    FILE* f = ::fdopen(int(c.x(0)), hp(c.x(1)));
#endif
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
#ifdef _WIN32
S(fileno) { c.ret(u64(i64(_fileno(host_file(c.x(0)))))); }
#else
S(fileno) { c.ret(u64(i64(::fileno(host_file(c.x(0)))))); }
#endif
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
#ifdef _WIN32
    int fd = ::_open(path, open_flags(c.x(1)), _S_IREAD | _S_IWRITE);
#else
    int fd = ::open(path, open_flags(c.x(1)), mode_t(c.x(2)));
#endif
    if (g_trace) logf("open(%s) -> %d\n", path, fd);
    if (fd < 0) fail();
    c.ret(u64(i64(fd)));
}
S(close) { int r = ::close(int(c.x(0))); if (r) fail(); c.ret(u64(i64(r))); }
#ifdef _WIN32
S(read) { i64 r = ::_read(int(c.x(0)), H(c.x(1)), unsigned(c.x(2))); if (r < 0) fail(); c.ret(u64(r)); }
S(write) { i64 r = ::_write(int(c.x(0)), H(c.x(1)), unsigned(c.x(2))); if (r < 0) fail(); c.ret(u64(r)); }
S(writev) {
    i64 total = 0;
    for (int i = 0; i < int(c.x(2)); ++i) {
        u64 b = rd<u64>(c.x(1) + 16 * u64(i)), n = rd<u64>(c.x(1) + 16 * u64(i) + 8);
        int r = ::_write(int(c.x(0)), H(b), unsigned(n));
        if (r < 0) { fail(); c.ret(u64(i64(-1))); return; }
        total += r;
    }
    c.ret(u64(total));
}
S(lseek) { i64 r = ::_lseeki64(int(c.x(0)), i64(c.x(1)), int(c.x(2))); if (r < 0) fail(); c.ret(u64(r)); }
#else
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
#endif
S(fstat) {
    host_stat st; int r = host_fstat(int(c.x(0)), &st);
    if (r) fail(); else put_stat(c.x(1), st);
    c.ret(u64(i64(r)));
}
S(stat) {
    host_stat st; int r = host_pstat(hp(c.x(0)), &st);
    if (g_trace) logf("stat(%s) -> %d\n", hp(c.x(0)), r);
    if (r) fail(); else put_stat(c.x(1), st);
    c.ret(u64(i64(r)));
}
S(access) {
#ifdef _WIN32
    int r = ::_access(hp(c.x(0)), int(c.x(1)) & 6);   // no X_OK there
#else
    int r = ::access(hp(c.x(0)), int(c.x(1)));
#endif
    if (g_trace) logf("access(%s) -> %d\n", hp(c.x(0)), r);
    if (r) fail();
    c.ret(u64(i64(r)));
}
#ifdef _WIN32
S(mkdir) { int r = ::_mkdir(hp(c.x(0))); if (r) fail(); c.ret(u64(i64(r))); }
#else
S(mkdir) { int r = ::mkdir(hp(c.x(0)), mode_t(c.x(1))); if (r) fail(); c.ret(u64(i64(r))); }
#endif
S(remove) { int r = std::remove(hp(c.x(0))); if (r) fail(); c.ret(u64(i64(r))); }
#ifdef _WIN32
S(readlink) { set_errno(22); c.ret(u64(i64(-1))); }   // EINVAL: not a link
S(mkstemp) {
    char* t = hp(c.x(0));
    int fd = -1;
    if (::_mktemp_s(t, std::strlen(t) + 1) == 0) fd = ::_open(t, O_CREAT | O_EXCL | O_RDWR | O_BINARY, _S_IREAD | _S_IWRITE);
    if (fd < 0) fail();
    c.ret(u64(i64(fd)));
}
S(fcntl) { c.ret(0); }   // flags and close-on-exec: nothing to do there
#else
S(readlink) {
    i64 r = ::readlink(hp(c.x(0)), hp(c.x(1)), c.x(2));
    if (r < 0) fail();
    c.ret(u64(r));
}
S(mkstemp) { int fd = ::mkstemp(hp(c.x(0))); if (fd < 0) fail(); c.ret(u64(i64(fd))); }
S(fcntl) { int r = ::fcntl(int(c.x(0)), int(c.x(1)), long(c.x(2))); if (r < 0) fail(); c.ret(u64(i64(r))); }
#endif
S(ioctl) {
    logf("magbridge: ioctl(%d, %#llx) refused\n", int(c.x(0)), (unsigned long long)c.x(1));
    set_errno(ENOTTY);
    c.ret(u64(i64(-1)));
}
#ifdef _WIN32
S(pipe) { int r = ::_pipe(reinterpret_cast<int*>(H(c.x(0))), 65536, O_BINARY); if (r) fail(); c.ret(u64(i64(r))); }
S(poll) {   // pipes: readable when PeekNamedPipe sees bytes; anything else always ready
    struct gpollfd { i32 fd; i16 events, revents; };
    auto* p = reinterpret_cast<gpollfd*>(H(c.x(0)));
    u64 n = c.x(1);
    int timeout = int(c.x(2));
    auto until = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout < 0 ? 1 << 30 : timeout);
    for (;;) {
        int ready = 0;
        for (u64 i = 0; i < n; ++i) {
            p[i].revents = 0;
            if (p[i].fd < 0) continue;
            DWORD avail = 0;
            HANDLE h = reinterpret_cast<HANDLE>(_get_osfhandle(p[i].fd));
            if ((p[i].events & 1) && (GetFileType(h) != FILE_TYPE_PIPE || (PeekNamedPipe(h, nullptr, 0, nullptr, &avail, nullptr) && avail)))
                p[i].revents |= 1;
            if (p[i].events & 4) p[i].revents |= 4;
            if (p[i].revents) ++ready;
        }
        if (ready || std::chrono::steady_clock::now() >= until) { c.ret(u64(i64(ready))); return; }
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
}
#else
S(pipe) { int r = ::pipe(reinterpret_cast<int*>(H(c.x(0)))); if (r) fail(); c.ret(u64(i64(r))); }
S(poll) {   // struct pollfd has the same layout on both sides
    int r = ::poll(reinterpret_cast<pollfd*>(H(c.x(0))), nfds_t(c.x(1)), int(c.x(2)));
    if (r < 0) fail();
    c.ret(u64(i64(r)));
}
#endif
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
#ifdef _WIN32
    wr<u64>(b, 0); wr<i64>(b + 8, 0); wr<u16>(b + 16, 280); wr<u8>(b + 18, 0);   // DT_UNKNOWN
#else
    wr<u64>(b, u64(e->d_ino)); wr<i64>(b + 8, 0); wr<u16>(b + 16, 280); wr<u8>(b + 18, e->d_type);
#endif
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
