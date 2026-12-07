// MobIR 2S diagnostics (2.15.8-test3): copy the 512-byte info block that Guide's zm04c
// library keeps from the last frame it received. `UsbGetVideoInfo` is a plain C export of
// libguide_sdk_zm04c.so (int (void* buf, int len), len >= 512; 0 = copied, -1 = nothing
// yet): it only memcpy's that library's own cache — nothing is sent to the module.
#include <jni.h>
#include <dlfcn.h>

extern "C" JNIEXPORT jint JNICALL
Java_com_magnity_viewer_usb_MobirSource_nativeVideoInfo(JNIEnv* env, jobject, jbyteArray out) {
    using Fn = int (*)(void*, int);
    static Fn fn = nullptr;
    if (!fn) {
        // already loaded by the SDK's Java side; NOLOAD never loads a second copy
        void* h = dlopen("libguide_sdk_zm04c.so", RTLD_NOW | RTLD_NOLOAD);
        if (!h) return -100;
        fn = reinterpret_cast<Fn>(dlsym(h, "UsbGetVideoInfo"));
        if (!fn) return -101;
    }
    if (out == nullptr || env->GetArrayLength(out) < 512) return -102;
    jbyte buf[512];
    int r = fn(buf, 512);
    if (r == 0) env->SetByteArrayRegion(out, 0, 512, buf);
    return r;
}
