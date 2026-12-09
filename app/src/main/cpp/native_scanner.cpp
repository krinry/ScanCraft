#include "native_scanner.h"

#include <cstring>
#include <limits>
#include <cmath>

namespace {

// Android bitmap rows may have padding. The CV kernels operate on tightly packed
// uint32 pixels, so only stage a copy when the platform stride requires it.
class BitmapPixels {
public:
    BitmapPixels(JNIEnv* env, jobject bitmap, bool writeBack)
        : env_(env), bitmap_(bitmap), writeBack_(writeBack) {
        if (AndroidBitmap_getInfo(env_, bitmap_, &info_) < 0 ||
            info_.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
            info_.width == 0 || info_.height == 0 ||
            info_.width > static_cast<uint32_t>(std::numeric_limits<int>::max()) ||
            info_.height > static_cast<uint32_t>(std::numeric_limits<int>::max()) ||
            static_cast<uint64_t>(info_.width) * info_.height >
                static_cast<uint64_t>(std::numeric_limits<int>::max())) {
            return;
        }
        if (AndroidBitmap_lockPixels(env_, bitmap_, &rawPixels_) < 0) {
            rawPixels_ = nullptr;
            return;
        }
        locked_ = true;
        if (info_.stride < info_.width * sizeof(uint32_t)) {
            unlock();
            return;
        }

        if (info_.stride == info_.width * sizeof(uint32_t)) {
            pixels_ = static_cast<uint32_t*>(rawPixels_);
            return;
        }

        try {
            packed_.resize(static_cast<size_t>(info_.width) * info_.height);
            auto* bytes = static_cast<uint8_t*>(rawPixels_);
            for (uint32_t y = 0; y < info_.height; ++y) {
                std::memcpy(packed_.data() + static_cast<size_t>(y) * info_.width,
                            bytes + static_cast<size_t>(y) * info_.stride,
                            static_cast<size_t>(info_.width) * sizeof(uint32_t));
            }
            pixels_ = packed_.data();
        } catch (...) {
            packed_.clear();
            unlock();
        }
    }

    ~BitmapPixels() {
        if (locked_ && writeBack_ && !packed_.empty()) {
            auto* bytes = static_cast<uint8_t*>(rawPixels_);
            for (uint32_t y = 0; y < info_.height; ++y) {
                std::memcpy(bytes + static_cast<size_t>(y) * info_.stride,
                            packed_.data() + static_cast<size_t>(y) * info_.width,
                            static_cast<size_t>(info_.width) * sizeof(uint32_t));
            }
        }
        unlock();
    }

    explicit operator bool() const { return locked_ && pixels_ != nullptr; }
    uint32_t* pixels() const { return pixels_; }
    const AndroidBitmapInfo& info() const { return info_; }

private:
    void unlock() {
        if (locked_) {
            AndroidBitmap_unlockPixels(env_, bitmap_);
            locked_ = false;
            rawPixels_ = nullptr;
        }
    }

    JNIEnv* env_ = nullptr;
    jobject bitmap_ = nullptr;
    AndroidBitmapInfo info_{};
    void* rawPixels_ = nullptr;
    uint32_t* pixels_ = nullptr;
    bool writeBack_ = false;
    bool locked_ = false;
    std::vector<uint32_t> packed_;
};

bool validPixelCount(jint width, jint height, jsize bufferLength) {
    if (width <= 0 || height <= 0) return false;
    const int64_t count = static_cast<int64_t>(width) * height;
    return count <= bufferLength && count <= std::numeric_limits<int>::max();
}

} // namespace

extern "C" {

JNIEXPORT jfloatArray JNICALL
Java_com_krinry_scancraft_cv_NativeScannerEngine_detectBounds(
    JNIEnv* env, jobject, jbyteArray yuvData, jint width, jint height) {
    if (yuvData == nullptr || !validPixelCount(width, height, env->GetArrayLength(yuvData))) {
        return nullptr;
    }

    jbyte* yuv = env->GetByteArrayElements(yuvData, nullptr);
    if (!yuv) return nullptr;

    Quad quad{};
    try {
        quad = detectDocumentBounds(reinterpret_cast<const uint8_t*>(yuv), width, height);
    } catch (...) {
        env->ReleaseByteArrayElements(yuvData, yuv, JNI_ABORT);
        return nullptr;
    }
    env->ReleaseByteArrayElements(yuvData, yuv, JNI_ABORT);

    jfloatArray result = env->NewFloatArray(8);
    if (!result) return nullptr;
    const jfloat pts[8] = {
        quad.tl.x, quad.tl.y, quad.tr.x, quad.tr.y,
        quad.br.x, quad.br.y, quad.bl.x, quad.bl.y
    };
    env->SetFloatArrayRegion(result, 0, 8, pts);
    return result;
}

JNIEXPORT void JNICALL
Java_com_krinry_scancraft_cv_NativeScannerEngine_warpPerspective(
    JNIEnv* env, jobject, jobject srcBitmap, jobject dstBitmap, jfloatArray quadPoints) {
    auto throwRuntime = [env](const char* message) {
        jclass exceptionClass = env->FindClass("java/lang/RuntimeException");
        if (exceptionClass != nullptr) env->ThrowNew(exceptionClass, message);
    };

    if (srcBitmap == nullptr || dstBitmap == nullptr || quadPoints == nullptr ||
        env->GetArrayLength(quadPoints) < 8) {
        throwRuntime("Invalid bitmap or quadrilateral passed to native warp");
        return;
    }

    const char* failure = nullptr;
    try {
        {
            BitmapPixels src(env, srcBitmap, false);
            BitmapPixels dst(env, dstBitmap, true);
            if (!src || !dst) {
                failure = "Unable to access native warp bitmap pixels";
            } else {
                jfloat pts[8];
                env->GetFloatArrayRegion(quadPoints, 0, 8, pts);
                if (env->ExceptionCheck()) return;
                bool validQuad = true;
                for (float point : pts) validQuad = validQuad && std::isfinite(point);
                if (!validQuad) {
                    failure = "Native warp quadrilateral contains non-finite coordinates";
                } else {
                    const Quad quad = {
                        {pts[0], pts[1]}, {pts[2], pts[3]},
                        {pts[4], pts[5]}, {pts[6], pts[7]}
                    };
                    try {
                        const bool warped = warpPerspectiveNative(
                            src.pixels(), static_cast<int>(src.info().width),
                            static_cast<int>(src.info().height), dst.pixels(),
                            static_cast<int>(dst.info().width),
                            static_cast<int>(dst.info().height), quad);
                        if (!warped) failure = "Native perspective warp could not compute a valid transform";
                    } catch (...) {
                        failure = "Native perspective warp failed while processing the image";
                    }
                }
            }
        } // Release all bitmap pixel locks before raising an exception into Java.
    } catch (...) {
        failure = "Native perspective warp failed while preparing image buffers";
    }

    if (failure != nullptr) throwRuntime(failure);
}

JNIEXPORT void JNICALL
Java_com_krinry_scancraft_cv_NativeScannerEngine_applyFilter(
    JNIEnv* env, jobject, jobject bitmap, jint filterMode) {
    BitmapPixels image(env, bitmap, true);
    if (!image) return;
    try {
        uint32_t* px = image.pixels();
        const int width = static_cast<int>(image.info().width);
        const int height = static_cast<int>(image.info().height);
        switch (filterMode) {
            case 1: applyMagicColorNative(px, width, height); break;
            case 2: applyBradleySauvolaBWNative(px, width, height, 0.20f); break;
            case 3: applyBradleySauvolaBWNative(px, width, height, 0.28f); break;
            case 4: applyGrayscaleNative(px, width, height); break;
            case 5: applyLightenNative(px, width, height); break;
            case 6: applyNoShadowNative(px, width, height); break;
            case 7: applyDeblurNative(px, width, height); break;
            case 8: applyColorDocNative(px, width, height); break;
            case 9: applyBlueprintInvertNative(px, width, height); break;
            case 10: applyEcoTextNative(px, width, height); break;
            case 11: applyStampSealNative(px, width, height); break;
            case 12: applyWarmPaperNative(px, width, height); break;
            default: break;
        }
    } catch (...) {
        // Do not allow C++ allocation failures to escape through JNI.
    }
}

JNIEXPORT void JNICALL
Java_com_krinry_scancraft_cv_NativeScannerEngine_adjustTones(
    JNIEnv* env, jobject, jobject bitmap, jint brightness, jint contrast) {
    BitmapPixels image(env, bitmap, true);
    if (!image) return;
    try {
        applyBrightnessContrastNative(image.pixels(), static_cast<int>(image.info().width),
                                      static_cast<int>(image.info().height), brightness, contrast);
    } catch (...) {
        // Do not allow C++ allocation failures to escape through JNI.
    }
}

JNIEXPORT jfloatArray JNICALL
Java_com_krinry_scancraft_cv_NativeScannerEngine_snapPointInBitmap(
    JNIEnv* env, jobject, jobject bitmap, jfloat ptX, jfloat ptY, jfloat searchRadius) {
    BitmapPixels image(env, bitmap, false);
    if (!image) return nullptr;

    bool isSnapped = false;
    Point2D snapped{ptX, ptY};
    try {
        snapped = snapPointToNearestEdge(image.pixels(), static_cast<int>(image.info().width),
                                         static_cast<int>(image.info().height), ptX, ptY,
                                         searchRadius, isSnapped);
    } catch (...) {
        return nullptr;
    }

    jfloatArray result = env->NewFloatArray(3);
    if (!result) return nullptr;
    const jfloat values[3] = {snapped.x, snapped.y, isSnapped ? 1.0f : 0.0f};
    env->SetFloatArrayRegion(result, 0, 3, values);
    return result;
}

} // extern "C"
