#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <atomic>
#include <jni.h>
#include <memory>
#include <string>

#include "upscaler.h"

#define TAG "TopazJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {
std::unique_ptr<topaz::Upscaler> gUpscaler;
std::atomic<bool> gCancelFlag{false};
} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_topaz_enhancer_native_NativeUpscaler_nativeInit(
    JNIEnv* env,
    jobject /* thiz */,
    jobject assetManager,
    jstring modelBasePath
) {
    AAssetManager* mgr = AAssetManager_fromJava(env, assetManager);
    const char* pathChars = env->GetStringUTFChars(modelBasePath, nullptr);
    std::string path(pathChars ? pathChars : "");
    if (pathChars) {
        env->ReleaseStringUTFChars(modelBasePath, pathChars);
    }

    if (!gUpscaler) {
        gUpscaler = std::make_unique<topaz::Upscaler>();
    }
    return gUpscaler->init(mgr, path) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_topaz_enhancer_native_NativeUpscaler_nativeIsUsingVulkan(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    return (gUpscaler && gUpscaler->isUsingVulkan()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_topaz_enhancer_native_NativeUpscaler_nativeCancel(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    gCancelFlag.store(true, std::memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_com_topaz_enhancer_native_NativeUpscaler_nativeRelease(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    if (gUpscaler) {
        gUpscaler->release();
        gUpscaler.reset();
    }
}

JNIEXPORT jint JNICALL
Java_com_topaz_enhancer_native_NativeUpscaler_nativeUpscaleBitmap(
    JNIEnv* env,
    jobject /* thiz */,
    jobject inputBitmap,
    jobject outputBitmap,
    jobject progressCallback
) {
    if (!gUpscaler) {
        LOGE("Upscaler not initialized");
        return -1;
    }

    AndroidBitmapInfo inInfo{};
    AndroidBitmapInfo outInfo{};
    if (AndroidBitmap_getInfo(env, inputBitmap, &inInfo) != ANDROID_BITMAP_RESULT_SUCCESS ||
        AndroidBitmap_getInfo(env, outputBitmap, &outInfo) != ANDROID_BITMAP_RESULT_SUCCESS) {
        LOGE("Failed to get bitmap info");
        return -1;
    }

    if (inInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        outInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        LOGE("Bitmaps must be RGBA_8888");
        return -1;
    }

    void* inPixels = nullptr;
    void* outPixels = nullptr;
    if (AndroidBitmap_lockPixels(env, inputBitmap, &inPixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        LOGE("Failed to lock input bitmap pixels");
        return -1;
    }
    if (AndroidBitmap_lockPixels(env, outputBitmap, &outPixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        AndroidBitmap_unlockPixels(env, inputBitmap);
        LOGE("Failed to lock output bitmap pixels");
        return -1;
    }

    jmethodID onProgressMethod = nullptr;
    if (progressCallback != nullptr) {
        jclass cbClass = env->GetObjectClass(progressCallback);
        onProgressMethod = env->GetMethodID(cbClass, "onProgress", "(I)V");
        env->DeleteLocalRef(cbClass);
    }

    gCancelFlag.store(false, std::memory_order_relaxed);

    int result = gUpscaler->upscaleRgba(
        static_cast<const uint8_t*>(inPixels),
        static_cast<int>(inInfo.width),
        static_cast<int>(inInfo.height),
        static_cast<uint8_t*>(outPixels),
        256, // tileSize
        16,  // pad
        [&](int percent) {
            if (progressCallback != nullptr && onProgressMethod != nullptr) {
                env->CallVoidMethod(progressCallback, onProgressMethod, static_cast<jint>(percent));
            }
        },
        gCancelFlag
    );

    AndroidBitmap_unlockPixels(env, outputBitmap);
    AndroidBitmap_unlockPixels(env, inputBitmap);

    return static_cast<jint>(result);
}

} // extern "C"
