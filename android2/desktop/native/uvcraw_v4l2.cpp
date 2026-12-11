// uvcraw on Linux: V4L2 capture, mmap'd buffers (uvcraw.h).
#include "uvcraw.h"

#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <linux/videodev2.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <unistd.h>

namespace {

int xioctl(int fd, unsigned long req, void* arg) {
    int r;
    do { r = ioctl(fd, req, arg); } while (r == -1 && errno == EINTR);
    return r;
}

struct Cam {
    int fd = -1;
    struct Buf { void* p; size_t n; };
    std::vector<Buf> bufs;
    bool streaming = false;
};

void close_cam(Cam* c) {
    if (c->streaming) {
        v4l2_buf_type t = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        xioctl(c->fd, VIDIOC_STREAMOFF, &t);
    }
    for (auto& b : c->bufs) munmap(b.p, b.n);
    if (c->fd >= 0) close(c->fd);
    delete c;
}

} // namespace

std::vector<UvcDevice> uvc_list() {
    std::vector<UvcDevice> out;
    for (int i = 0; i < 64; i++) {
        std::string path = "/dev/video" + std::to_string(i);
        int fd = open(path.c_str(), O_RDWR | O_NONBLOCK);
        if (fd < 0) continue;
        v4l2_capability cap{};
        if (xioctl(fd, VIDIOC_QUERYCAP, &cap) == 0) {
            uint32_t caps = (cap.capabilities & V4L2_CAP_DEVICE_CAPS) ? cap.device_caps : cap.capabilities;
            if ((caps & V4L2_CAP_VIDEO_CAPTURE) && (caps & V4L2_CAP_STREAMING)) {
                UvcDevice d{path, reinterpret_cast<const char*>(cap.card), {}};
                for (uint32_t k = 0;; k++) {
                    v4l2_fmtdesc f{};
                    f.index = k; f.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
                    if (xioctl(fd, VIDIOC_ENUM_FMT, &f) != 0) break;
                    for (uint32_t s = 0;; s++) {
                        v4l2_frmsizeenum z{};
                        z.index = s; z.pixel_format = f.pixelformat;
                        if (xioctl(fd, VIDIOC_ENUM_FRAMESIZES, &z) != 0) break;
                        if (z.type != V4L2_FRMSIZE_TYPE_DISCRETE) break;
                        d.formats.push_back({f.pixelformat, int(z.discrete.width), int(z.discrete.height)});
                    }
                }
                if (!d.formats.empty()) out.push_back(d);
            }
        }
        close(fd);
    }
    return out;
}

void* uvc_open(const std::string& id, int w, int h, uint32_t fourcc, std::string& err) {
    auto* c = new Cam();
    c->fd = open(id.c_str(), O_RDWR | O_NONBLOCK);
    if (c->fd < 0) { err = "open " + id + ": " + strerror(errno); delete c; return nullptr; }
    v4l2_format fmt{};
    fmt.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    fmt.fmt.pix.width = w; fmt.fmt.pix.height = h;
    fmt.fmt.pix.pixelformat = fourcc; fmt.fmt.pix.field = V4L2_FIELD_ANY;
    if (xioctl(c->fd, VIDIOC_S_FMT, &fmt) != 0) { err = std::string("S_FMT: ") + strerror(errno); close_cam(c); return nullptr; }
    if (int(fmt.fmt.pix.width) != w || int(fmt.fmt.pix.height) != h || fmt.fmt.pix.pixelformat != fourcc) {
        err = "the camera gave " + std::to_string(fmt.fmt.pix.width) + "x" + std::to_string(fmt.fmt.pix.height);
        close_cam(c); return nullptr;
    }
    v4l2_requestbuffers rb{};
    rb.count = 4; rb.type = V4L2_BUF_TYPE_VIDEO_CAPTURE; rb.memory = V4L2_MEMORY_MMAP;
    if (xioctl(c->fd, VIDIOC_REQBUFS, &rb) != 0 || rb.count < 2) { err = "REQBUFS failed"; close_cam(c); return nullptr; }
    for (uint32_t i = 0; i < rb.count; i++) {
        v4l2_buffer b{};
        b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE; b.memory = V4L2_MEMORY_MMAP; b.index = i;
        if (xioctl(c->fd, VIDIOC_QUERYBUF, &b) != 0) { err = "QUERYBUF failed"; close_cam(c); return nullptr; }
        void* p = mmap(nullptr, b.length, PROT_READ | PROT_WRITE, MAP_SHARED, c->fd, b.m.offset);
        if (p == MAP_FAILED) { err = "mmap failed"; close_cam(c); return nullptr; }
        c->bufs.push_back({p, b.length});
        if (xioctl(c->fd, VIDIOC_QBUF, &b) != 0) { err = "QBUF failed"; close_cam(c); return nullptr; }
    }
    v4l2_buf_type t = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    if (xioctl(c->fd, VIDIOC_STREAMON, &t) != 0) { err = std::string("STREAMON: ") + strerror(errno); close_cam(c); return nullptr; }
    c->streaming = true;
    return c;
}

int uvc_read(void* h, uint8_t* dst, int cap, int timeout_ms) {
    auto* c = static_cast<Cam*>(h);
    pollfd p{c->fd, POLLIN, 0};
    int r = poll(&p, 1, timeout_ms);
    if (r == 0) return 0;
    if (r < 0) return errno == EINTR ? 0 : -1;
    v4l2_buffer b{};
    b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE; b.memory = V4L2_MEMORY_MMAP;
    if (xioctl(c->fd, VIDIOC_DQBUF, &b) != 0) return errno == EAGAIN ? 0 : -1;
    int n = int(b.bytesused) < cap ? int(b.bytesused) : cap;
    memcpy(dst, c->bufs[b.index].p, n);
    xioctl(c->fd, VIDIOC_QBUF, &b);
    return n;
}

void uvc_close(void* h) { if (h) close_cam(static_cast<Cam*>(h)); }
