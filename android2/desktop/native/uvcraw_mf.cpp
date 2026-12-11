// uvcraw on Windows: a Media Foundation source reader on the camera's own (native) media
// type, converters off, so the bytes are the camera's (uvcraw.h). The stock UVC driver
// serves the thermal modules: nothing to install.
#include "uvcraw.h"

#include <windows.h>
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <mfreadwrite.h>

#include <cstring>
#include <mutex>

namespace {

/** COM on every thread that calls in (JNI calls come from several), never undone: the
 *  multithreaded apartment must outlive objects shared between those threads. */
void comThread() {
    thread_local bool done = false;
    if (!done) { CoInitializeEx(nullptr, COINIT_MULTITHREADED); done = true; }
}

std::once_flag mfOnce;
bool mfOk = false;
bool mfStart() {
    comThread();
    std::call_once(mfOnce, [] { mfOk = SUCCEEDED(MFStartup(MF_VERSION, MFSTARTUP_FULL)); });
    return mfOk;
}

template <class T> void release(T*& p) { if (p) { p->Release(); p = nullptr; } }

std::string narrow(const wchar_t* w) {
    int n = WideCharToMultiByte(CP_UTF8, 0, w, -1, nullptr, 0, nullptr, nullptr);
    if (n <= 1) return {};
    std::string s(size_t(n - 1), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w, -1, &s[0], n, nullptr, nullptr);
    return s;
}

std::wstring widen(const std::string& s) {
    int n = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), -1, nullptr, 0);
    if (n <= 1) return {};
    std::wstring w(size_t(n - 1), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.c_str(), -1, &w[0], n);
    return w;
}

/** MF's video subtypes are FOURCC GUIDs (Data1); YUY2 is V4L2's YUYV. */
uint32_t fourccOf(const GUID& sub) {
    uint32_t f = sub.Data1;
    return f == uvc_fourcc("YUY2") ? uvc_fourcc("YUYV") : f;
}

void frameSize(IMFMediaType* t, int& w, int& h) {
    UINT64 v = 0;
    t->GetUINT64(MF_MT_FRAME_SIZE, &v);
    w = int(v >> 32); h = int(v & 0xffffffffu);
}

IMFMediaSource* createSource(const std::wstring& link) {
    IMFAttributes* a = nullptr;
    IMFMediaSource* src = nullptr;
    if (FAILED(MFCreateAttributes(&a, 2))) return nullptr;
    a->SetGUID(MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE, MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_GUID);
    a->SetString(MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_SYMBOLIC_LINK, link.c_str());
    MFCreateDeviceSource(a, &src);
    release(a);
    return src;
}

IMFSourceReader* createReader(IMFMediaSource* src) {
    IMFAttributes* a = nullptr;
    IMFSourceReader* r = nullptr;
    if (FAILED(MFCreateAttributes(&a, 1))) return nullptr;
    a->SetUINT32(MF_READWRITE_DISABLE_CONVERTERS, TRUE);   // the camera's own bytes
    MFCreateSourceReaderFromMediaSource(src, a, &r);
    release(a);
    return r;
}

struct Cam {
    IMFMediaSource* src = nullptr;
    IMFSourceReader* rd = nullptr;
};

void closeCam(Cam* c) {
    release(c->rd);
    if (c->src) { c->src->Shutdown(); release(c->src); }
    delete c;
}

} // namespace

std::vector<UvcDevice> uvc_list() {
    std::vector<UvcDevice> out;
    if (!mfStart()) return out;
    IMFAttributes* a = nullptr;
    IMFActivate** devs = nullptr;
    UINT32 n = 0;
    if (FAILED(MFCreateAttributes(&a, 1))) return out;
    a->SetGUID(MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE, MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_GUID);
    if (SUCCEEDED(MFEnumDeviceSources(a, &devs, &n))) {
        for (UINT32 i = 0; i < n; i++) {
            WCHAR* name = nullptr; WCHAR* link = nullptr; UINT32 len = 0;
            devs[i]->GetAllocatedString(MF_DEVSOURCE_ATTRIBUTE_FRIENDLY_NAME, &name, &len);
            devs[i]->GetAllocatedString(MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_SYMBOLIC_LINK, &link, &len);
            UvcDevice d{link ? narrow(link) : std::string(), name ? narrow(name) : std::string("?"), {}};
            IMFMediaSource* src = nullptr;
            if (SUCCEEDED(devs[i]->ActivateObject(IID_PPV_ARGS(&src)))) {
                IMFSourceReader* rd = createReader(src);
                for (DWORD k = 0; rd; k++) {
                    IMFMediaType* t = nullptr;
                    if (FAILED(rd->GetNativeMediaType(MF_SOURCE_READER_FIRST_VIDEO_STREAM, k, &t))) break;
                    GUID sub{};
                    t->GetGUID(MF_MT_SUBTYPE, &sub);
                    UvcFormat f{fourccOf(sub), 0, 0};
                    frameSize(t, f.w, f.h);
                    bool dup = false;
                    for (auto& g : d.formats) dup |= g.fourcc == f.fourcc && g.w == f.w && g.h == f.h;
                    if (!dup) d.formats.push_back(f);
                    release(t);
                }
                release(rd);
                src->Shutdown();
                release(src);
                devs[i]->ShutdownObject();
            }
            CoTaskMemFree(name);
            CoTaskMemFree(link);
            if (!d.id.empty() && !d.formats.empty()) out.push_back(d);
            devs[i]->Release();
        }
        CoTaskMemFree(devs);
    }
    release(a);
    return out;
}

void* uvc_open(const std::string& id, int w, int h, uint32_t fourcc, std::string& err) {
    if (!mfStart()) { err = "Media Foundation is not available"; return nullptr; }
    auto* c = new Cam();
    c->src = createSource(widen(id));
    if (!c->src) { err = "cannot open the camera"; closeCam(c); return nullptr; }
    c->rd = createReader(c->src);
    if (!c->rd) { err = "no source reader"; closeCam(c); return nullptr; }
    IMFMediaType* pick = nullptr;
    for (DWORD k = 0; !pick; k++) {
        IMFMediaType* t = nullptr;
        if (FAILED(c->rd->GetNativeMediaType(MF_SOURCE_READER_FIRST_VIDEO_STREAM, k, &t))) break;
        GUID sub{};
        t->GetGUID(MF_MT_SUBTYPE, &sub);
        int tw = 0, th = 0;
        frameSize(t, tw, th);
        if (fourccOf(sub) == fourcc && tw == w && th == h) pick = t; else release(t);
    }
    if (!pick) { err = "the camera has no such format"; closeCam(c); return nullptr; }
    HRESULT hr = c->rd->SetCurrentMediaType(MF_SOURCE_READER_FIRST_VIDEO_STREAM, nullptr, pick);
    release(pick);
    if (FAILED(hr)) { err = "SetCurrentMediaType failed"; closeCam(c); return nullptr; }
    c->rd->SetStreamSelection(DWORD(MF_SOURCE_READER_ALL_STREAMS), FALSE);
    c->rd->SetStreamSelection(DWORD(MF_SOURCE_READER_FIRST_VIDEO_STREAM), TRUE);
    return c;
}

// Synchronous: waits for the next frame (the timeout is not used — a pulled camera ends
// the wait with an error); the caller reads and closes on one thread.
int uvc_read(void* h, uint8_t* dst, int cap, int /*timeout_ms*/) {
    comThread();
    auto* c = static_cast<Cam*>(h);
    for (int tries = 0; tries < 50; tries++) {
        DWORD stream = 0, flags = 0;
        LONGLONG ts = 0;
        IMFSample* s = nullptr;
        if (FAILED(c->rd->ReadSample(DWORD(MF_SOURCE_READER_FIRST_VIDEO_STREAM), 0, &stream, &flags, &ts, &s))) return -1;
        if (flags & (MF_SOURCE_READERF_ENDOFSTREAM | MF_SOURCE_READERF_ERROR)) { release(s); return -1; }
        if (!s) continue;                                   // a stream tick, no frame
        IMFMediaBuffer* b = nullptr;
        int n = -1;
        if (SUCCEEDED(s->ConvertToContiguousBuffer(&b))) {
            BYTE* p = nullptr; DWORD mx = 0, len = 0;
            if (SUCCEEDED(b->Lock(&p, &mx, &len))) {
                n = int(len) < cap ? int(len) : cap;
                memcpy(dst, p, size_t(n));
                b->Unlock();
            }
        }
        release(b);
        release(s);
        return n;
    }
    return 0;
}

void uvc_close(void* h) { if (h) closeCam(static_cast<Cam*>(h)); }
