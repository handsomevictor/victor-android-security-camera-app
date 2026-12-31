// Kotlin 和 C++ 之间的那一层。对应 app/ocam/mark/Native.kt。
// 规矩：每个长度都在这里再查一遍；C++ 的异常不出这个文件，一律转成 Java 的异常；句柄要在登记表里查得到才用。
#include <jni.h>

#include <mutex>
#include <new>
#include <unordered_set>

#include "ocam.h"

namespace {

std::mutex g_lock;
std::unordered_set<ocam::Jpg*> g_open;                  // 现在开着的句柄

void raise(JNIEnv* env, const char* cls, const char* msg) {
    if (env->ExceptionCheck()) return;
    jclass c = env->FindClass(cls);
    if (c != nullptr) {
        env->ThrowNew(c, msg);
        env->DeleteLocalRef(c);
    }
}

template <class F>
void run(JNIEnv* env, F f) {                            // 所有入口都包在这里面
    try {
        f();
    } catch (const ocam::Error& e) {
        raise(env, e.bad_data ? "java/io/IOException" : "java/lang/IllegalArgumentException", e.what.empty() ? "JPEG 读不了" : e.what.c_str());
    } catch (const std::bad_alloc&) {
        raise(env, "java/lang/OutOfMemoryError", "内存不够");
    } catch (...) {
        raise(env, "java/lang/IllegalStateException", "libocam 出错");
    }
}

ocam::Jpg* handle(jlong h) {
    auto* j = reinterpret_cast<ocam::Jpg*>(static_cast<intptr_t>(h));
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_open.count(j) == 0) throw ocam::Error{false, "这张 JPEG 已经关掉了"};
    return j;
}

struct Buffer {                                         // 直接缓冲区：地址和容量都要拿得到
    uint8_t* p;
    size_t n;
    Buffer(JNIEnv* env, jobject b) : p(nullptr), n(0) {
        if (b == nullptr) throw ocam::Error{false, "缓冲区是空的"};
        void* a = env->GetDirectBufferAddress(b);
        const jlong c = env->GetDirectBufferCapacity(b);
        if (a == nullptr || c < 0) throw ocam::Error{false, "要用直接缓冲区"};
        p = static_cast<uint8_t*>(a);
        n = static_cast<size_t>(c);
    }
};

void need(bool ok, const char* what) {
    if (!ok) throw ocam::Error{false, what};
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_app_ocam_mark_Native_nOpen(JNIEnv* env, jclass, jbyteArray jpg) {
    jlong out = 0;
    run(env, [&] {
        need(jpg != nullptr, "没有 JPEG");
        const jsize n = env->GetArrayLength(jpg);
        if (n < 4 || static_cast<size_t>(n) > ocam::kMaxJpegBytes) throw ocam::Error{true, "JPEG 的大小不对"};       // 文件的问题，不是调用的人的问题
        std::vector<uint8_t> copy(static_cast<size_t>(n));
        env->GetByteArrayRegion(jpg, 0, n, reinterpret_cast<jbyte*>(copy.data()));
        if (env->ExceptionCheck()) return;
        ocam::Jpg* j = ocam::jpg_open(copy.data(), copy.size());
        try {
            std::lock_guard<std::mutex> lock(g_lock);
            g_open.insert(j);
        } catch (...) {
            ocam::jpg_close(j);
            throw;
        }
        out = static_cast<jlong>(reinterpret_cast<intptr_t>(j));
    });
    return out;
}

JNIEXPORT void JNICALL Java_app_ocam_mark_Native_nClose(JNIEnv* env, jclass, jlong h) {
    run(env, [&] {
        auto* j = reinterpret_cast<ocam::Jpg*>(static_cast<intptr_t>(h));
        {
            std::lock_guard<std::mutex> lock(g_lock);
            if (g_open.erase(j) == 0) return;           // 关两次不出错
        }
        ocam::jpg_close(j);
    });
}

JNIEXPORT void JNICALL Java_app_ocam_mark_Native_nInfo(JNIEnv* env, jclass, jlong h, jintArray out) {
    run(env, [&] {
        need(out != nullptr && env->GetArrayLength(out) == 70, "要 70 个数的位置");
        const ocam::Info i = ocam::jpg_info(handle(h));
        jint v[70] = {i.width, i.height, i.components, i.blocks_w, i.blocks_h, i.warnings};
        for (int k = 0; k < 64; k++) v[6 + k] = i.q[k];
        env->SetIntArrayRegion(out, 0, 70, v);
    });
}

JNIEXPORT jbyteArray JNICALL Java_app_ocam_mark_Native_nWrite(JNIEnv* env, jclass, jlong h) {
    jbyteArray out = nullptr;
    run(env, [&] {
        const std::vector<uint8_t> b = ocam::jpg_write(handle(h));
        need(b.size() <= static_cast<size_t>(INT32_MAX), "文件太大");
        out = env->NewByteArray(static_cast<jsize>(b.size()));
        if (out == nullptr || env->ExceptionCheck()) return;
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(b.size()), reinterpret_cast<const jbyte*>(b.data()));
    });
    return out;
}

JNIEXPORT void JNICALL Java_app_ocam_mark_Native_nDecode(JNIEnv* env, jclass, jlong h, jint channels, jint o) {
    run(env, [&] { ocam::jpg_decode(handle(h), channels, o); });
}

JNIEXPORT jobject JNICALL Java_app_ocam_mark_Native_nPixels(JNIEnv* env, jclass, jlong h, jintArray size) {
    jobject out = nullptr;
    run(env, [&] {                                      // 这块内存归句柄所有：关掉或者再解一次以后就不能再用
        need(size != nullptr && env->GetArrayLength(size) == 3, "要 3 个数的位置");
        jint v[3];
        const std::vector<uint8_t>& p = ocam::jpg_pixels(handle(h), &v[0], &v[1], &v[2]);
        env->SetIntArrayRegion(size, 0, 3, v);
        out = env->NewDirectByteBuffer(const_cast<uint8_t*>(p.data()), static_cast<jlong>(p.size()));
    });
    return out;
}

JNIEXPORT void JNICALL Java_app_ocam_mark_Native_nCell(JNIEnv* env, jclass, jlong h, jint x0, jint y0, jint x1, jint y1, jint channel, jfloatArray dst) {
    run(env, [&] {
        need(dst != nullptr && env->GetArrayLength(dst) == 256 * 256, "结果要 256x256 的位置");
        std::vector<float> out(256 * 256);
        ocam::jpg_cell(handle(h), x0, y0, x1, y1, channel, out.data());
        env->SetFloatArrayRegion(dst, 0, 256 * 256, out.data());
    });
}

JNIEXPORT void JNICALL Java_app_ocam_mark_Native_nPlace(JNIEnv* env, jclass, jlong h, jfloatArray q, jint x0, jint y0, jint x1, jint y1, jdouble sigma, jint taper) {
    run(env, [&] {
        need(q != nullptr && env->GetArrayLength(q) == 256 * 256, "网络的输出要 256x256");
        std::vector<float> in(256 * 256);
        env->GetFloatArrayRegion(q, 0, 256 * 256, in.data());
        if (env->ExceptionCheck()) return;
        for (float v : in) need(v == v && v > -1e6f && v < 1e6f, "网络的输出不是正常的数");
        ocam::jpg_place(handle(h), in.data(), x0, y0, x1, y1, sigma, taper);
    });
}

JNIEXPORT jobject JNICALL Java_app_ocam_mark_Native_nResidual(JNIEnv* env, jclass, jlong h) {
    jobject out = nullptr;
    run(env, [&] {                                      // 这块内存归句柄所有：关掉或者再解一次以后就不能再用
        std::vector<float>& r = ocam::jpg_residual(handle(h));
        out = env->NewDirectByteBuffer(r.data(), static_cast<jlong>(r.size() * sizeof(float)));
    });
    return out;
}

JNIEXPORT void JNICALL Java_app_ocam_mark_Native_nJnd(JNIEnv* env, jclass, jlong h, jfloat strength) {
    run(env, [&] { ocam::jpg_jnd(handle(h), strength); });
}

JNIEXPORT void JNICALL Java_app_ocam_mark_Native_nCoefficients(JNIEnv* env, jclass, jlong h, jshortArray dst) {
    run(env, [&] {
        need(dst != nullptr, "没有放系数的位置");
        const jsize n = env->GetArrayLength(dst);
        std::vector<int16_t> out(static_cast<size_t>(n));
        ocam::jpg_coefficients(handle(h), out.data(), out.size());
        env->SetShortArrayRegion(dst, 0, n, out.data());
    });
}

JNIEXPORT jint JNICALL Java_app_ocam_mark_Native_nEmbed(JNIEnv* env, jclass, jlong h, jbyteArray k) {
    jint wide = 0;
    run(env, [&] {
        need(k != nullptr && env->GetArrayLength(k) == 64, "步长要 64 个字节的位置");
        uint8_t step[64];
        wide = ocam::jpg_embed(handle(h), step);
        env->SetByteArrayRegion(k, 0, 64, reinterpret_cast<const jbyte*>(step));
    });
    return wide;
}

JNIEXPORT jobject JNICALL Java_app_ocam_mark_Native_nBody(JNIEnv* env, jclass, jlong h, jlong n) {
    jobject out = nullptr;
    run(env, [&] {                                      // n < 0：取已有的补丁；否则新开 n 个字节。内存归句柄所有
        ocam::Jpg* j = handle(h);
        if (n >= 0) ocam::jpg_body_alloc(j, static_cast<size_t>(n));
        std::vector<uint8_t>& b = ocam::jpg_body(j);
        out = env->NewDirectByteBuffer(b.data(), static_cast<jlong>(b.size()));
    });
    return out;
}

JNIEXPORT void JNICALL Java_app_ocam_mark_Native_nUnpatch(JNIEnv* env, jclass, jlong h, jboolean wide, jint bh, jint bw, jbyteArray k) {
    run(env, [&] {
        need(k != nullptr && env->GetArrayLength(k) == 64, "步长要 64 个字节");
        uint8_t step[64];
        env->GetByteArrayRegion(k, 0, 64, reinterpret_cast<jbyte*>(step));
        if (env->ExceptionCheck()) return;
        ocam::jpg_unpatch(handle(h), wide == JNI_TRUE, bh, bw, step);
    });
}

JNIEXPORT void JNICALL Java_app_ocam_mark_Native_nShrink(JNIEnv* env, jclass, jobject src, jint w, jint h, jint channels, jint channel, jint x0, jint y0, jint x1, jint y1, jfloatArray dst) {
    run(env, [&] {                                      // 不是从 JPEG 来的图（比如裁剪图放回原位以后）也要缩
        const Buffer b(env, src);
        need(w > 0 && h > 0 && w <= ocam::kMaxSide && h <= ocam::kMaxSide && (channels == 1 || channels == 3 || channels == 4) && channel >= 0 && channel < channels, "图像的参数不对");
        need(static_cast<size_t>(w) * h <= b.n / static_cast<size_t>(channels), "图像的缓冲区太小");
        need(0 <= x0 && x0 < x1 && x1 <= w && 0 <= y0 && y0 < y1 && y1 <= h, "这一块超出了图像");
        need(dst != nullptr && env->GetArrayLength(dst) == 256 * 256, "结果要 256x256 的位置");
        std::vector<float> out(256 * 256);
        ocam::shrink(b.p + (static_cast<size_t>(y0) * w + x0) * channels + channel, w * channels, channels, x1 - x0, y1 - y0, out.data());
        env->SetFloatArrayRegion(dst, 0, 256 * 256, out.data());
    });
}

}  // extern "C"
