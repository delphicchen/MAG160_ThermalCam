// uvcraw: raw frames from a UVC camera through the OS's own camera stack, no driver to
// install — V4L2 on Linux (uvcraw_v4l2.cpp), Media Foundation on Windows (uvcraw_mf.cpp).
// The thermal modules (Tiny1C / Tiny1B / Tiny2C / HIK) put temperatures in a YUYV or Y16
// stream's bytes, so the bytes are handed over untouched: no colour conversion.
#pragma once
#include <cstdint>
#include <string>
#include <vector>

struct UvcFormat {
    uint32_t fourcc;          // 'YUYV' as V4L2 spells it (Windows' YUY2 maps to it)
    int w, h;
};

struct UvcDevice {
    std::string id;           // /dev/videoN, or the Windows symbolic link
    std::string name;
    std::vector<UvcFormat> formats;
};

std::vector<UvcDevice> uvc_list();
/** Null on failure, the reason in err. */
void* uvc_open(const std::string& id, int w, int h, uint32_t fourcc, std::string& err);
/** Bytes of one frame copied into dst (at most cap), 0 on timeout, −1 on error. */
int uvc_read(void* h, uint8_t* dst, int cap, int timeout_ms);
void uvc_close(void* h);

inline uint32_t uvc_fourcc(const char* s) {
    return uint32_t(uint8_t(s[0])) | uint32_t(uint8_t(s[1])) << 8 | uint32_t(uint8_t(s[2])) << 16 |
           uint32_t(uint8_t(s[3])) << 24;
}
