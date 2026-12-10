/*
 * MagViewer.exe: starts MagViewer Desktop on Windows with the bundled Java runtime, no console.
 * One program, two layouts:
 *  - folder (the zip): next to runtime\ and lib\, it runs them in place;
 *  - single file: the app folder appended to this exe as a zip, then a Trailer. The first start
 *    unpacks it to %LOCALAPPDATA%\MagViewerDesktop\app\<tag>\ (a small window shows progress);
 *    later starts run from there, and a new version's start removes the old folders.
 * Arguments go on to the app (MagViewer.exe file.mgt, --camera 0, --snapshot …); the exit code
 * is the app's. Built by build.sh with MinGW-w64; the zip reader is miniz (third_party, MIT).
 */
#define WIN32_LEAN_AND_MEAN
#ifndef UNICODE
#define UNICODE
#endif
#include <windows.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <wchar.h>
#include "miniz.h"

#define MAIN_CLASS L"com.magnity.desktop.MainKt"
#define PATH_N 2048

/* The last 48 bytes of the single-file exe, written by build.gradle.kts (windowsExe). */
#pragma pack(push, 1)
typedef struct {
    uint64_t zipOffset, zipSize;
    char tag[24];   /* "<version>-<payload hash>", NUL-padded: the unpack folder's name */
    char magic[8];  /* "MVPACK01" */
} Trailer;
#pragma pack(pop)
_Static_assert(sizeof(Trailer) == 48, "trailer layout");

/* ---- messages in the system's UI language ---- */

enum { M_TITLE, M_UNPACK, M_UNPACK_FAIL, M_NO_JAVA };
static const wchar_t *const MSG_TW[] = {
    L"MagViewer Desktop", L"第一次啟動，正在準備檔案…", L"無法解壓到\n%ls\n\n%ls",
    L"無法啟動 Java 執行環境：\n%ls\n\n錯誤碼 %lu" };
static const wchar_t *const MSG_CN[] = {
    L"MagViewer Desktop", L"首次启动，正在准备文件…", L"无法解压到\n%ls\n\n%ls",
    L"无法启动 Java 运行环境：\n%ls\n\n错误码 %lu" };
static const wchar_t *const MSG_EN[] = {
    L"MagViewer Desktop", L"Preparing files for the first start…", L"Cannot unpack to\n%ls\n\n%ls",
    L"Cannot start the Java runtime:\n%ls\n\nerror %lu" };

static const wchar_t *msg(int id) {
    LANGID l = GetUserDefaultUILanguage();
    if (PRIMARYLANGID(l) != LANG_CHINESE) return MSG_EN[id];
    WORD s = SUBLANGID(l);
    return (s == SUBLANG_CHINESE_SIMPLIFIED || s == SUBLANG_CHINESE_SINGAPORE) ? MSG_CN[id] : MSG_TW[id];
}

static void fail(const wchar_t *text) { MessageBoxW(NULL, text, msg(M_TITLE), MB_OK | MB_ICONERROR); }

/* ---- files ---- */

static int exists(const wchar_t *p) { return GetFileAttributesW(p) != INVALID_FILE_ATTRIBUTES; }

/* Creates every folder on the way to the file `path` (its last part is not made). */
static void makeParents(wchar_t *path) {
    for (wchar_t *c = path + 3; *c; c++)
        if (*c == L'\\') { *c = 0; CreateDirectoryW(path, NULL); *c = L'\\'; }
}

/* Deletes a folder and everything in it; a link inside is removed, not followed. */
static void removeTree(const wchar_t *dir) {
    wchar_t p[PATH_N];
    _snwprintf(p, PATH_N, L"%ls\\*", dir); p[PATH_N - 1] = 0;
    WIN32_FIND_DATAW fd;
    HANDLE h = FindFirstFileW(p, &fd);
    if (h != INVALID_HANDLE_VALUE) {
        do {
            if (!wcscmp(fd.cFileName, L".") || !wcscmp(fd.cFileName, L"..")) continue;
            _snwprintf(p, PATH_N, L"%ls\\%ls", dir, fd.cFileName); p[PATH_N - 1] = 0;
            if (fd.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) { if (!RemoveDirectoryW(p)) DeleteFileW(p); }
            else if (fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) removeTree(p);
            else { SetFileAttributesW(p, FILE_ATTRIBUTE_NORMAL); DeleteFileW(p); }
        } while (FindNextFileW(h, &fd));
        FindClose(h);
    }
    RemoveDirectoryW(dir);
}

/* ---- the single-file payload ---- */

typedef struct {
    const wchar_t *exe, *dest;   /* in: this exe, the folder to fill */
    uint64_t offset, size;       /* in: where the zip is in the exe */
    volatile LONG64 done, total; /* progress, bytes */
    wchar_t error[512];          /* out: empty when it worked */
} Unpack;

static size_t writeOut(void *f, mz_uint64 ofs, const void *buf, size_t n) {
    (void)ofs;  /* miniz writes each file front to back */
    return fwrite(buf, 1, n, (FILE *)f);
}

/* An entry name made safe as a path under the destination: no drive, root or "..". */
static int entryPath(const Unpack *u, const char *name, wchar_t *out) {
    wchar_t w[PATH_N];
    if (!MultiByteToWideChar(CP_UTF8, 0, name, -1, w, PATH_N)) return 0;
    if (w[0] == L'/' || w[0] == L'\\' || wcschr(w, L':')) return 0;
    for (wchar_t *c = w; *c; c++) if (*c == L'/') *c = L'\\';
    for (const wchar_t *c = w; *c; ) {
        if (c[0] == L'.' && c[1] == L'.' && (c[2] == L'\\' || !c[2])) return 0;
        while (*c && *c != L'\\') c++;
        while (*c == L'\\') c++;
    }
    _snwprintf(out, PATH_N, L"%ls\\%ls", u->dest, w); out[PATH_N - 1] = 0;
    return 1;
}

static DWORD WINAPI unpackThread(void *arg) {
    Unpack *u = arg;
    FILE *in = _wfopen(u->exe, L"rb");
    if (!in || _fseeki64(in, (int64_t)u->offset, SEEK_SET)) {
        wcscpy(u->error, L"read"); if (in) fclose(in); return 0;
    }
    mz_zip_archive zip; memset(&zip, 0, sizeof zip);
    if (!mz_zip_reader_init_cfile(&zip, in, u->size, 0)) {
        _snwprintf(u->error, 511, L"zip: %hs", mz_zip_get_error_string(mz_zip_get_last_error(&zip)));
        fclose(in); return 0;
    }
    mz_uint n = mz_zip_reader_get_num_files(&zip);
    mz_zip_archive_file_stat st;
    for (mz_uint i = 0; i < n; i++)
        if (mz_zip_reader_file_stat(&zip, i, &st)) u->total += (LONG64)st.m_uncomp_size;
    CreateDirectoryW(u->dest, NULL);
    wchar_t path[PATH_N];
    for (mz_uint i = 0; i < n && !u->error[0]; i++) {
        if (!mz_zip_reader_file_stat(&zip, i, &st) || !entryPath(u, st.m_filename, path)) {
            _snwprintf(u->error, 511, L"bad entry %u", i); break;
        }
        makeParents(path);
        if (st.m_is_directory) { CreateDirectoryW(path, NULL); continue; }
        FILE *out = _wfopen(path, L"wb");
        if (!out) { _snwprintf(u->error, 511, L"%ls", path); break; }
        mz_bool ok = mz_zip_reader_extract_to_callback(&zip, i, writeOut, out, 0);
        if (fclose(out) || !ok) {
            _snwprintf(u->error, 511, L"%ls: %hs", path, mz_zip_get_error_string(mz_zip_get_last_error(&zip)));
            break;
        }
        u->done += (LONG64)st.m_uncomp_size;
    }
    mz_zip_reader_end(&zip);
    fclose(in);
    if (!u->error[0]) {  /* the mark that the folder is whole */
        _snwprintf(path, PATH_N, L"%ls\\.complete", u->dest); path[PATH_N - 1] = 0;
        FILE *m = _wfopen(path, L"wb");
        if (!m || fclose(m)) wcscpy(u->error, path);
    }
    return 0;
}

/* Unpacks on a worker thread while a small window shows how far it is. */
static void unpackWithWindow(Unpack *u) {
    HANDLE th = CreateThread(NULL, 0, unpackThread, u, 0, NULL);
    if (!th) { wcscpy(u->error, L"thread"); return; }
    NONCLIENTMETRICSW ncm = { sizeof ncm };
    SystemParametersInfoW(SPI_GETNONCLIENTMETRICS, sizeof ncm, &ncm, 0);
    HFONT font = CreateFontIndirectW(&ncm.lfMessageFont);
    int w = 440, h = 80;
    HWND win = CreateWindowExW(WS_EX_TOOLWINDOW, L"STATIC", msg(M_TITLE),
                               WS_POPUP | WS_BORDER | SS_CENTER | SS_CENTERIMAGE,
                               (GetSystemMetrics(SM_CXSCREEN) - w) / 2, (GetSystemMetrics(SM_CYSCREEN) - h) / 2,
                               w, h, NULL, NULL, GetModuleHandleW(NULL), NULL);
    if (win) { SendMessageW(win, WM_SETFONT, (WPARAM)font, FALSE); ShowWindow(win, SW_SHOWNORMAL); }
    for (;;) {
        if (win) {
            wchar_t t[256];
            LONG64 total = u->total;
            _snwprintf(t, 255, L"%ls  %ls  %d%%", msg(M_TITLE), msg(M_UNPACK),
                       total > 0 ? (int)(u->done * 100 / total) : 0);
            t[255] = 0;
            SetWindowTextW(win, t);
        }
        if (MsgWaitForMultipleObjects(1, &th, FALSE, 150, QS_ALLINPUT) == WAIT_OBJECT_0) break;
        MSG m;
        while (PeekMessageW(&m, NULL, 0, 0, PM_REMOVE)) { TranslateMessage(&m); DispatchMessageW(&m); }
    }
    CloseHandle(th);
    if (win) DestroyWindow(win);
    if (font) DeleteObject(font);
}

/* Other versions' folders in app\, and unpacks left by starts that were cut off. */
static void removeOld(const wchar_t *appDir, const wchar_t *keep) {
    wchar_t p[PATH_N];
    _snwprintf(p, PATH_N, L"%ls\\*", appDir); p[PATH_N - 1] = 0;
    WIN32_FIND_DATAW fd;
    HANDLE h = FindFirstFileW(p, &fd);
    if (h == INVALID_HANDLE_VALUE) return;
    do {
        if (!(fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) || fd.cFileName[0] == L'.' ||
            !wcscmp(fd.cFileName, keep)) continue;
        const wchar_t *part = wcsstr(fd.cFileName, L".part");
        if (part) {  /* another start still unpacking: leave it */
            HANDLE ph = OpenProcess(SYNCHRONIZE, FALSE, (DWORD)wcstoul(part + 5, NULL, 10));
            if (ph) { DWORD r = WaitForSingleObject(ph, 0); CloseHandle(ph); if (r == WAIT_TIMEOUT) continue; }
        }
        _snwprintf(p, PATH_N, L"%ls\\%ls", appDir, fd.cFileName); p[PATH_N - 1] = 0;
        removeTree(p);
    } while (FindNextFileW(h, &fd));
    FindClose(h);
}

/* The payload, if this exe carries one. */
static int readTrailer(const wchar_t *exe, Trailer *t) {
    FILE *f = _wfopen(exe, L"rb");
    if (!f) return 0;
    int ok = !_fseeki64(f, 0, SEEK_END);
    int64_t size = ok ? _ftelli64(f) : -1;
    ok = ok && size > (int64_t)sizeof *t && !_fseeki64(f, -(int64_t)sizeof *t, SEEK_END) &&
         fread(t, sizeof *t, 1, f) == 1 && !memcmp(t->magic, "MVPACK01", 8) &&
         t->zipOffset + t->zipSize + sizeof *t == (uint64_t)size;
    fclose(f);
    if (!ok) return 0;
    t->tag[sizeof t->tag - 1] = 0;
    for (const char *c = t->tag; *c; c++)  /* a folder name: letters, digits, . - _ */
        if (!((*c >= '0' && *c <= '9') || (*c >= 'a' && *c <= 'z') || (*c >= 'A' && *c <= 'Z') ||
              *c == '.' || *c == '-' || *c == '_')) return 0;
    return t->tag[0] != 0;
}

/* The app folder for the single-file exe: unpacked now if this version has not been yet. */
static int prepare(const wchar_t *exe, const Trailer *t, wchar_t *root) {
    wchar_t base[PATH_N], appDir[PATH_N], tag[32], mark[PATH_N], part[PATH_N];
    if (!GetEnvironmentVariableW(L"LOCALAPPDATA", base, PATH_N) &&
        !GetTempPathW(PATH_N, base)) return 0;
    MultiByteToWideChar(CP_UTF8, 0, t->tag, -1, tag, 32);
    _snwprintf(appDir, PATH_N, L"%ls\\MagViewerDesktop\\app", base); appDir[PATH_N - 1] = 0;
    _snwprintf(root, PATH_N, L"%ls\\%ls", appDir, tag); root[PATH_N - 1] = 0;
    _snwprintf(mark, PATH_N, L"%ls\\.complete", root); mark[PATH_N - 1] = 0;
    if (exists(mark)) return 1;

    _snwprintf(part, PATH_N, L"%ls.part%lu", root, GetCurrentProcessId()); part[PATH_N - 1] = 0;
    wchar_t probe[PATH_N];
    _snwprintf(probe, PATH_N, L"%ls\\x", part); probe[PATH_N - 1] = 0;
    makeParents(probe);
    removeTree(part);
    Unpack u = { .exe = exe, .dest = part, .offset = t->zipOffset, .size = t->zipSize };
    unpackWithWindow(&u);
    if (!u.error[0]) {
        if (exists(root) && !exists(mark)) removeTree(root);  /* not whole: replace it */
        /* a virus scanner still reading the new files can hold the rename up for a moment */
        DWORD err = 0;
        for (int i = 0; i < 40 && !exists(mark); i++) {
            if (MoveFileExW(part, root, 0)) break;
            err = GetLastError();
            Sleep(250);
        }
        if (!exists(mark)) _snwprintf(u.error, 511, L"rename: %lu", err);
    }
    if (exists(part)) removeTree(part);  /* failed, or another start got there first */
    if (u.error[0] && !exists(mark)) {
        wchar_t text[PATH_N + 600];
        _snwprintf(text, PATH_N + 599, msg(M_UNPACK_FAIL), root, u.error);
        text[PATH_N + 599] = 0;
        fail(text);
        return 0;
    }
    removeOld(appDir, tag);
    return 1;
}

/* What the command line has after the program's own name. */
static const wchar_t *argsAfterProgram(const wchar_t *c) {
    if (*c == L'"') { c++; while (*c && *c != L'"') c++; if (*c) c++; }
    else while (*c && *c != L' ' && *c != L'\t') c++;
    while (*c == L' ' || *c == L'\t') c++;
    return c;
}

int WINAPI wWinMain(HINSTANCE inst, HINSTANCE prev, PWSTR cmd, int show) {
    (void)inst; (void)prev; (void)cmd; (void)show;
    wchar_t exe[PATH_N], root[PATH_N];
    DWORD n = GetModuleFileNameW(NULL, exe, PATH_N);
    if (!n || n >= PATH_N) return 1;

    Trailer t;
    if (readTrailer(exe, &t)) {
        if (!prepare(exe, &t, root)) return 1;
    } else {  /* the folder layout: the app is next to this exe */
        wcscpy(root, exe);
        wchar_t *slash = wcsrchr(root, L'\\');
        if (slash) *slash = 0;
    }

    wchar_t java[PATH_N];
    _snwprintf(java, PATH_N, L"%ls\\runtime\\bin\\javaw.exe", root); java[PATH_N - 1] = 0;
    const wchar_t *args = argsAfterProgram(GetCommandLineW());
    size_t len = wcslen(java) + wcslen(root) + wcslen(args) + 128;
    wchar_t *line = HeapAlloc(GetProcessHeap(), 0, len * sizeof(wchar_t));
    if (!line) return 1;
    _snwprintf(line, len, L"\"%ls\" -cp \"%ls\\lib\\*\" " MAIN_CLASS L" %ls", java, root, args);
    line[len - 1] = 0;

    STARTUPINFOW si = { sizeof si };
    PROCESS_INFORMATION pi;
    if (!CreateProcessW(java, line, NULL, NULL, FALSE, 0, NULL, NULL, &si, &pi)) {
        wchar_t text[PATH_N + 200];
        _snwprintf(text, PATH_N + 199, msg(M_NO_JAVA), java, GetLastError());
        text[PATH_N + 199] = 0;
        fail(text);
        return 1;
    }
    CloseHandle(pi.hThread);
    WaitForSingleObject(pi.hProcess, INFINITE);  /* the app's exit code is this one's */
    DWORD code = 1;
    GetExitCodeProcess(pi.hProcess, &code);
    CloseHandle(pi.hProcess);
    return (int)code;
}
