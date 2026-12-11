// JNI for com.magnity.desktop.UvcRaw (uvcraw.h).
#include <jni.h>
#include <mutex>
#include "uvcraw.h"

namespace { std::mutex errLock; std::string lastErr; }

extern "C" {

// each device: "id\tname\tFOURCC:WxH,FOURCC:WxH,…"
JNIEXPORT jobjectArray JNICALL Java_com_magnity_desktop_UvcRaw_nativeList(JNIEnv* env, jobject) {
    auto devs = uvc_list();
    jobjectArray arr = env->NewObjectArray(jsize(devs.size()), env->FindClass("java/lang/String"), nullptr);
    for (size_t i = 0; i < devs.size(); i++) {
        std::string s = devs[i].id + "\t" + devs[i].name + "\t";
        for (size_t k = 0; k < devs[i].formats.size(); k++) {
            const auto& f = devs[i].formats[k];
            char fc[5] = { char(f.fourcc), char(f.fourcc >> 8), char(f.fourcc >> 16), char(f.fourcc >> 24), 0 };
            if (k) s += ",";
            s += std::string(fc) + ":" + std::to_string(f.w) + "x" + std::to_string(f.h);
        }
        env->SetObjectArrayElement(arr, jsize(i), env->NewStringUTF(s.c_str()));
    }
    return arr;
}

JNIEXPORT jlong JNICALL Java_com_magnity_desktop_UvcRaw_nativeOpen(JNIEnv* env, jobject, jstring jid, jint w, jint h, jint fourcc) {
    const char* id = env->GetStringUTFChars(jid, nullptr);
    std::string err;
    void* c = uvc_open(id, w, h, uint32_t(fourcc), err);
    env->ReleaseStringUTFChars(jid, id);
    if (!c) { std::lock_guard<std::mutex> g(errLock); lastErr = err; }
    return jlong(c);
}

JNIEXPORT jstring JNICALL Java_com_magnity_desktop_UvcRaw_nativeLastError(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> g(errLock);
    return env->NewStringUTF(lastErr.c_str());
}

JNIEXPORT jint JNICALL Java_com_magnity_desktop_UvcRaw_nativeRead(JNIEnv* env, jobject, jlong h, jbyteArray buf, jint timeoutMs) {
    if (!h) return -1;
    jsize cap = env->GetArrayLength(buf);
    jbyte* p = env->GetByteArrayElements(buf, nullptr);
    int n = uvc_read(reinterpret_cast<void*>(h), reinterpret_cast<uint8_t*>(p), int(cap), int(timeoutMs));
    env->ReleaseByteArrayElements(buf, p, n > 0 ? 0 : JNI_ABORT);
    return n;
}

JNIEXPORT void JNICALL Java_com_magnity_desktop_UvcRaw_nativeClose(JNIEnv*, jobject, jlong h) {
    uvc_close(reinterpret_cast<void*>(h));
}

} // extern "C"
