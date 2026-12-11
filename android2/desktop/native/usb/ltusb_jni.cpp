// Plain USB for the JVM (com.magnity.desktop.LibUsb): libusb-1.0 underneath what the phone's
// sources expect of Android's UsbDeviceConnection — control and bulk transfers, claiming an
// interface, the raw descriptors. The HIK 4117 runs the phone's Hik4117Source.kt on it.
//
// Linux: the system libusb; the kernel's driver (uvcvideo) is detached while an interface
// is claimed and put back on release. Windows: libusb's WinUSB backend — the device needs the
// WinUSB driver (Zadig), as the MAG160 does.

#include <jni.h>
#include <libusb.h>

#include <cstdint>
#include <cstdio>
#include <mutex>
#include <string>
#include <vector>

namespace {

libusb_context* g_ctx = nullptr;
std::mutex g_mx;
thread_local std::string g_err;

bool init() {
    std::lock_guard<std::mutex> l(g_mx);
    if (g_ctx) return true;
    int r = libusb_init(&g_ctx);
    if (r != 0) { g_err = std::string("libusb_init: ") + libusb_error_name(r); g_ctx = nullptr; return false; }
    return true;
}

void fail(const char* what, int r) { g_err = std::string(what) + ": " + libusb_error_name(r); }

void put(std::vector<uint8_t>& v, const void* p, size_t n) {
    auto b = static_cast<const uint8_t*>(p);
    v.insert(v.end(), b, b + n);
}

// The device's descriptors in wire order, as Android's getRawDescriptors gives them: the
// device descriptor, then the active configuration — rebuilt from libusb's parse (each
// descriptor's own bytes, then the class-specific ones libusb keeps in `extra`), which needs
// no transfer to the device.
std::vector<uint8_t> raw_descriptors(libusb_device* dev) {
    std::vector<uint8_t> v;
    libusb_device_descriptor dd{};
    if (libusb_get_device_descriptor(dev, &dd) != 0) return v;
    uint8_t d[18] = {18, LIBUSB_DT_DEVICE,
                     uint8_t(dd.bcdUSB), uint8_t(dd.bcdUSB >> 8), dd.bDeviceClass, dd.bDeviceSubClass,
                     dd.bDeviceProtocol, dd.bMaxPacketSize0, uint8_t(dd.idVendor), uint8_t(dd.idVendor >> 8),
                     uint8_t(dd.idProduct), uint8_t(dd.idProduct >> 8), uint8_t(dd.bcdDevice), uint8_t(dd.bcdDevice >> 8),
                     dd.iManufacturer, dd.iProduct, dd.iSerialNumber, dd.bNumConfigurations};
    put(v, d, 18);
    libusb_config_descriptor* c = nullptr;
    if (libusb_get_active_config_descriptor(dev, &c) != 0 &&
        libusb_get_config_descriptor(dev, 0, &c) != 0) return v;
    const size_t at = v.size();
    uint8_t ch[9] = {9, LIBUSB_DT_CONFIG, 0, 0, c->bNumInterfaces, c->bConfigurationValue,
                     c->iConfiguration, c->bmAttributes, c->MaxPower};
    put(v, ch, 9);
    put(v, c->extra, c->extra_length);
    for (int i = 0; i < c->bNumInterfaces; ++i) {
        const libusb_interface& itf = c->interface[i];
        for (int a = 0; a < itf.num_altsetting; ++a) {
            const libusb_interface_descriptor& id = itf.altsetting[a];
            uint8_t ih[9] = {9, LIBUSB_DT_INTERFACE, id.bInterfaceNumber, id.bAlternateSetting, id.bNumEndpoints,
                             id.bInterfaceClass, id.bInterfaceSubClass, id.bInterfaceProtocol, id.iInterface};
            put(v, ih, 9);
            put(v, id.extra, id.extra_length);
            for (int e = 0; e < id.bNumEndpoints; ++e) {
                const libusb_endpoint_descriptor& ed = id.endpoint[e];
                uint8_t eh[7] = {7, LIBUSB_DT_ENDPOINT, ed.bEndpointAddress, ed.bmAttributes,
                                 uint8_t(ed.wMaxPacketSize), uint8_t(ed.wMaxPacketSize >> 8), ed.bInterval};
                put(v, eh, 7);
                put(v, ed.extra, ed.extra_length);
            }
        }
    }
    const size_t total = v.size() - at;
    v[at + 2] = uint8_t(total); v[at + 3] = uint8_t(total >> 8);
    libusb_free_config_descriptor(c);
    return v;
}

struct Handle {
    libusb_device_handle* h;
    std::vector<uint8_t> raw;
    std::string manufacturer, product;
};

std::string str_desc(libusb_device_handle* h, uint8_t i) {
    if (!i) return "";
    unsigned char b[256];
    int n = libusb_get_string_descriptor_ascii(h, i, b, sizeof b);
    return n > 0 ? std::string(reinterpret_cast<char*>(b), size_t(n)) : "";
}

Handle* H(jlong h) { return reinterpret_cast<Handle*>(h); }

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL Java_com_magnity_desktop_LibUsb_nativeLastError(JNIEnv* env, jclass) {
    return env->NewStringUTF(g_err.c_str());
}

/** "bus\taddress\tvid\tpid" per device. */
JNIEXPORT jobjectArray JNICALL Java_com_magnity_desktop_LibUsb_nativeList(JNIEnv* env, jclass) {
    std::vector<std::string> rows;
    if (init()) {
        libusb_device** list = nullptr;
        ssize_t n = libusb_get_device_list(g_ctx, &list);
        for (ssize_t i = 0; i < n; ++i) {
            libusb_device_descriptor dd{};
            if (libusb_get_device_descriptor(list[i], &dd) != 0) continue;
            char b[64];
            std::snprintf(b, sizeof b, "%u\t%u\t%u\t%u", libusb_get_bus_number(list[i]),
                          libusb_get_device_address(list[i]), dd.idVendor, dd.idProduct);
            rows.emplace_back(b);
        }
        if (list) libusb_free_device_list(list, 1);
    }
    jobjectArray a = env->NewObjectArray(jsize(rows.size()), env->FindClass("java/lang/String"), nullptr);
    for (size_t i = 0; i < rows.size(); ++i) env->SetObjectArrayElement(a, jsize(i), env->NewStringUTF(rows[i].c_str()));
    return a;
}

/** The first device with [vid]:[pid] (bus/address when ≥ 0), opened; 0 on failure (lastError). */
JNIEXPORT jlong JNICALL Java_com_magnity_desktop_LibUsb_nativeOpen(JNIEnv*, jclass, jint vid, jint pid, jint bus, jint addr) {
    if (!init()) return 0;
    libusb_device** list = nullptr;
    ssize_t n = libusb_get_device_list(g_ctx, &list);
    libusb_device* dev = nullptr;
    for (ssize_t i = 0; i < n && !dev; ++i) {
        libusb_device_descriptor dd{};
        if (libusb_get_device_descriptor(list[i], &dd) != 0) continue;
        if (dd.idVendor != vid || dd.idProduct != pid) continue;
        if (bus >= 0 && (libusb_get_bus_number(list[i]) != bus || libusb_get_device_address(list[i]) != addr)) continue;
        dev = list[i];
    }
    if (!dev) { g_err = "not on USB"; if (list) libusb_free_device_list(list, 1); return 0; }
    libusb_device_handle* h = nullptr;
    int r = libusb_open(dev, &h);
    if (r != 0) { fail("open", r); libusb_free_device_list(list, 1); return 0; }
    libusb_set_auto_detach_kernel_driver(h, 1);   // LIBUSB_ERROR_NOT_SUPPORTED on Windows: fine
    libusb_device_descriptor dd{};
    libusb_get_device_descriptor(dev, &dd);
    auto* o = new Handle{h, raw_descriptors(dev), str_desc(h, dd.iManufacturer), str_desc(h, dd.iProduct)};
    libusb_free_device_list(list, 1);
    return reinterpret_cast<jlong>(o);
}

/** The descriptors of the device at [bus]/[addr] without opening it (a check of the rebuild
 *  against the kernel's copy; null when not found). */
JNIEXPORT jbyteArray JNICALL Java_com_magnity_desktop_LibUsb_nativeDescriptorsAt(JNIEnv* env, jclass, jint bus, jint addr) {
    if (!init()) return nullptr;
    libusb_device** list = nullptr;
    ssize_t n = libusb_get_device_list(g_ctx, &list);
    jbyteArray a = nullptr;
    for (ssize_t i = 0; i < n; ++i) {
        if (libusb_get_bus_number(list[i]) != bus || libusb_get_device_address(list[i]) != addr) continue;
        auto v = raw_descriptors(list[i]);
        a = env->NewByteArray(jsize(v.size()));
        env->SetByteArrayRegion(a, 0, jsize(v.size()), reinterpret_cast<const jbyte*>(v.data()));
        break;
    }
    if (list) libusb_free_device_list(list, 1);
    return a;
}

JNIEXPORT void JNICALL Java_com_magnity_desktop_LibUsb_nativeClose(JNIEnv*, jclass, jlong h) {
    if (!h) return;
    libusb_close(H(h)->h);
    delete H(h);
}

JNIEXPORT jbyteArray JNICALL Java_com_magnity_desktop_LibUsb_nativeDescriptors(JNIEnv* env, jclass, jlong h) {
    const auto& v = H(h)->raw;
    jbyteArray a = env->NewByteArray(jsize(v.size()));
    env->SetByteArrayRegion(a, 0, jsize(v.size()), reinterpret_cast<const jbyte*>(v.data()));
    return a;
}

/** {manufacturer, product}. */
JNIEXPORT jobjectArray JNICALL Java_com_magnity_desktop_LibUsb_nativeStrings(JNIEnv* env, jclass, jlong h) {
    jobjectArray a = env->NewObjectArray(2, env->FindClass("java/lang/String"), nullptr);
    env->SetObjectArrayElement(a, 0, env->NewStringUTF(H(h)->manufacturer.c_str()));
    env->SetObjectArrayElement(a, 1, env->NewStringUTF(H(h)->product.c_str()));
    return a;
}

JNIEXPORT jboolean JNICALL Java_com_magnity_desktop_LibUsb_nativeClaim(JNIEnv*, jclass, jlong h, jint itf) {
    int r = libusb_claim_interface(H(h)->h, itf);
    if (r != 0) { fail("claim interface", r); return JNI_FALSE; }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_magnity_desktop_LibUsb_nativeRelease(JNIEnv*, jclass, jlong h, jint itf) {
    int r = libusb_release_interface(H(h)->h, itf);
    if (r != 0) { fail("release interface", r); return JNI_FALSE; }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_magnity_desktop_LibUsb_nativeSetAlt(JNIEnv*, jclass, jlong h, jint itf, jint alt) {
    int r = libusb_set_interface_alt_setting(H(h)->h, itf, alt);
    if (r != 0) { fail("set alt setting", r); return JNI_FALSE; }
    return JNI_TRUE;
}

/** Bytes moved, or < 0 (Android's convention). */
JNIEXPORT jint JNICALL Java_com_magnity_desktop_LibUsb_nativeControl(JNIEnv* env, jclass, jlong h, jint type, jint req,
                                                                     jint value, jint index, jbyteArray buf, jint off,
                                                                     jint len, jint timeout) {
    std::vector<uint8_t> b(size_t(len > 0 ? len : 0));
    const bool out = (type & 0x80) == 0;
    if (out && len > 0) env->GetByteArrayRegion(buf, off, len, reinterpret_cast<jbyte*>(b.data()));
    int r = libusb_control_transfer(H(h)->h, uint8_t(type), uint8_t(req), uint16_t(value), uint16_t(index),
                                    b.data(), uint16_t(len), unsigned(timeout));
    if (r < 0) { fail("control transfer", r); return -1; }
    if (!out && r > 0) env->SetByteArrayRegion(buf, off, r, reinterpret_cast<const jbyte*>(b.data()));
    return r;
}

JNIEXPORT jint JNICALL Java_com_magnity_desktop_LibUsb_nativeBulk(JNIEnv* env, jclass, jlong h, jint ep, jbyteArray buf,
                                                                  jint off, jint len, jint timeout) {
    std::vector<uint8_t> b(size_t(len > 0 ? len : 0));
    const bool out = (ep & 0x80) == 0;
    if (out && len > 0) env->GetByteArrayRegion(buf, off, len, reinterpret_cast<jbyte*>(b.data()));
    int moved = 0;
    int r = libusb_bulk_transfer(H(h)->h, uint8_t(ep), b.data(), len, &moved, unsigned(timeout));
    if (r != 0 && !(r == LIBUSB_ERROR_TIMEOUT && moved > 0)) { fail("bulk transfer", r); return -1; }
    if (!out && moved > 0) env->SetByteArrayRegion(buf, off, moved, reinterpret_cast<const jbyte*>(b.data()));
    return moved;
}

}  // extern "C"
