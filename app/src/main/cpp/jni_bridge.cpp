#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <atomic>
#include <cstring>
#include <jni.h>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "face_restore.h"
#include "rife_interpolator.h"
#include "topaz_polish.h"
#include "upscaler.h"

#define TAG "TopazJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {
std::mutex gUpscalerMutex;
std::unique_ptr<topaz::Upscaler> gUpscaler;
std::atomic<bool> gCancelFlag{false};

std::unique_ptr<topaz::RifeInterpolator> gRife;
std::atomic<bool> gRifeCancelFlag{false};

std::unique_ptr<topaz::FaceRestorer> gFaceRestorer;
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
    const char* pathChars = modelBasePath ? env->GetStringUTFChars(modelBasePath, nullptr) : nullptr;
    std::string path(pathChars ? pathChars : "");
    if (pathChars) {
        env->ReleaseStringUTFChars(modelBasePath, pathChars);
    }

    gCancelFlag.store(false, std::memory_order_relaxed);
    std::lock_guard<std::mutex> lock(gUpscalerMutex);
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
    std::lock_guard<std::mutex> lock(gUpscalerMutex);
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
    std::lock_guard<std::mutex> lock(gUpscalerMutex);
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
    jfloat sharpen,
    jfloat recoverDetail,
    jfloat denoise,
    jfloat antiHalo,
    jfloat filmGrain,
    jfloat originalMix,
    jint scale,
    jobject progressCallback
) {
    std::lock_guard<std::mutex> lock(gUpscalerMutex);
    if (scale > 1 && !gUpscaler) {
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

    const int inW = static_cast<int>(inInfo.width);
    const int inH = static_cast<int>(inInfo.height);
    const int safeScale = (scale == 1 || scale == 2 || scale == 4) ? static_cast<int>(scale) : 4;
    if (static_cast<int>(outInfo.width) < inW * safeScale ||
        static_cast<int>(outInfo.height) < inH * safeScale) {
        LOGE("Output bitmap dimensions too small for scale %d", safeScale);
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

    jmethodID onTileProgressMethod = nullptr;
    jmethodID onLegacyProgressMethod = nullptr;
    if (progressCallback != nullptr) {
        jclass cbClass = env->GetObjectClass(progressCallback);
        onTileProgressMethod = env->GetMethodID(cbClass, "onProgress", "(III)V");
        if (onTileProgressMethod == nullptr) {
            env->ExceptionClear();
            onLegacyProgressMethod = env->GetMethodID(cbClass, "onProgress", "(I)V");
            if (onLegacyProgressMethod == nullptr) {
                env->ExceptionClear();
            }
        }
        env->DeleteLocalRef(cbClass);
    }

    gCancelFlag.store(false, std::memory_order_relaxed);

    auto progressCb = [&](int percent, int completedTiles, int totalTiles) {
        if (progressCallback == nullptr) return;
        if (onTileProgressMethod != nullptr) {
            env->CallVoidMethod(
                progressCallback,
                onTileProgressMethod,
                static_cast<jint>(percent),
                static_cast<jint>(completedTiles),
                static_cast<jint>(totalTiles)
            );
        } else if (onLegacyProgressMethod != nullptr) {
            env->CallVoidMethod(progressCallback, onLegacyProgressMethod, static_cast<jint>(percent));
        }
    };

    const topaz::TopazParams params{
        static_cast<float>(sharpen),
        static_cast<float>(recoverDetail),
        static_cast<float>(denoise),
        static_cast<float>(antiHalo),
        static_cast<float>(filmGrain),
        static_cast<float>(originalMix)
    };

    int result = -1;
    if (safeScale == 1 && !gUpscaler) {
        const size_t bytes = static_cast<size_t>(inW) * static_cast<size_t>(inH) * 4;
        std::memcpy(outPixels, inPixels, bytes);
        if (!params.isNoOp()) {
            topaz::applyTopazPolish(
                static_cast<uint8_t*>(outPixels),
                inW,
                inH,
                params,
                static_cast<const uint8_t*>(inPixels),
                inW,
                inH
            );
        }
        progressCb(100, 1, 1);
        result = 0;
    } else {
        const int tileSize = gUpscaler->recommendedTileSize();
        const int pad = gUpscaler->recommendedPad();
        result = gUpscaler->upscaleScaledRgba(
            static_cast<const uint8_t*>(inPixels),
            inW,
            inH,
            static_cast<uint8_t*>(outPixels),
            safeScale,
            params,
            tileSize,
            pad,
            progressCb,
            gCancelFlag
        );
    }

    AndroidBitmap_unlockPixels(env, outputBitmap);
    AndroidBitmap_unlockPixels(env, inputBitmap);

    return static_cast<jint>(result);
}

JNIEXPORT jint JNICALL
Java_com_topaz_enhancer_native_NativeUpscaler_nativeUpscaleRgba(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray inRgbaArray,
    jint width,
    jint height,
    jbyteArray outRgbaArray,
    jfloat sharpen,
    jfloat recoverDetail,
    jfloat denoise,
    jfloat antiHalo,
    jfloat filmGrain,
    jfloat originalMix,
    jint scale,
    jobject progressCallback
) {
    std::lock_guard<std::mutex> lock(gUpscalerMutex);
    if (scale > 1 && !gUpscaler) {
        LOGE("Upscaler not initialized");
        return -1;
    }

    jbyte* inBytes = env->GetByteArrayElements(inRgbaArray, nullptr);
    jbyte* outBytes = env->GetByteArrayElements(outRgbaArray, nullptr);
    if (!inBytes || !outBytes) {
        if (inBytes) env->ReleaseByteArrayElements(inRgbaArray, inBytes, JNI_ABORT);
        if (outBytes) env->ReleaseByteArrayElements(outRgbaArray, outBytes, JNI_ABORT);
        return -1;
    }

    jmethodID onTileProgressMethod = nullptr;
    jmethodID onLegacyProgressMethod = nullptr;
    if (progressCallback != nullptr) {
        jclass cbClass = env->GetObjectClass(progressCallback);
        onTileProgressMethod = env->GetMethodID(cbClass, "onProgress", "(III)V");
        if (onTileProgressMethod == nullptr) {
            env->ExceptionClear();
            onLegacyProgressMethod = env->GetMethodID(cbClass, "onProgress", "(I)V");
            if (onLegacyProgressMethod == nullptr) {
                env->ExceptionClear();
            }
        }
        env->DeleteLocalRef(cbClass);
    }

    gCancelFlag.store(false, std::memory_order_relaxed);

    auto progressCb = [&](int percent, int completedTiles, int totalTiles) {
        if (progressCallback == nullptr) return;
        if (onTileProgressMethod != nullptr) {
            env->CallVoidMethod(
                progressCallback,
                onTileProgressMethod,
                static_cast<jint>(percent),
                static_cast<jint>(completedTiles),
                static_cast<jint>(totalTiles)
            );
        } else if (onLegacyProgressMethod != nullptr) {
            env->CallVoidMethod(progressCallback, onLegacyProgressMethod, static_cast<jint>(percent));
        }
    };

    const topaz::TopazParams params{
        static_cast<float>(sharpen),
        static_cast<float>(recoverDetail),
        static_cast<float>(denoise),
        static_cast<float>(antiHalo),
        static_cast<float>(filmGrain),
        static_cast<float>(originalMix)
    };

    const int safeScale = (scale == 1 || scale == 2 || scale == 4) ? static_cast<int>(scale) : 4;
    int result = -1;
    if (safeScale == 1 && !gUpscaler) {
        const size_t bytes = static_cast<size_t>(width) * static_cast<size_t>(height) * 4;
        std::memcpy(outBytes, inBytes, bytes);
        if (!params.isNoOp()) {
            topaz::applyTopazPolish(
                reinterpret_cast<uint8_t*>(outBytes),
                static_cast<int>(width),
                static_cast<int>(height),
                params,
                reinterpret_cast<const uint8_t*>(inBytes),
                static_cast<int>(width),
                static_cast<int>(height)
            );
        }
        progressCb(100, 1, 1);
        result = 0;
    } else {
        const int tileSize = gUpscaler->recommendedTileSize();
        const int pad = gUpscaler->recommendedPad();
        result = gUpscaler->upscaleScaledRgba(
            reinterpret_cast<const uint8_t*>(inBytes),
            static_cast<int>(width),
            static_cast<int>(height),
            reinterpret_cast<uint8_t*>(outBytes),
            safeScale,
            params,
            tileSize,
            pad,
            progressCb,
            gCancelFlag
        );
    }

    env->ReleaseByteArrayElements(inRgbaArray, inBytes, JNI_ABORT);
    env->ReleaseByteArrayElements(outRgbaArray, outBytes, 0);

    return static_cast<jint>(result);
}

JNIEXPORT void JNICALL
Java_com_topaz_enhancer_native_NativeUpscaler_nativePolishRgba(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray rgbaArray,
    jint width,
    jint height,
    jfloat sharpen,
    jfloat recoverDetail,
    jfloat denoise,
    jfloat antiHalo,
    jfloat filmGrain,
    jfloat originalMix,
    jbyteArray origRgbaArray,
    jint origWidth,
    jint origHeight
) {
    const topaz::TopazParams params{
        static_cast<float>(sharpen),
        static_cast<float>(recoverDetail),
        static_cast<float>(denoise),
        static_cast<float>(antiHalo),
        static_cast<float>(filmGrain),
        static_cast<float>(originalMix)
    };
    if (!rgbaArray || width <= 0 || height <= 0 || params.isNoOp()) {
        return;
    }
    jbyte* bytes = env->GetByteArrayElements(rgbaArray, nullptr);
    if (!bytes) {
        return;
    }

    jbyte* origBytes = nullptr;
    if (origRgbaArray != nullptr && origWidth > 0 && origHeight > 0 && params.originalMix > 0.001f) {
        origBytes = env->GetByteArrayElements(origRgbaArray, nullptr);
    }

    topaz::applyTopazPolish(
        reinterpret_cast<uint8_t*>(bytes),
        static_cast<int>(width),
        static_cast<int>(height),
        params,
        reinterpret_cast<const uint8_t*>(origBytes),
        static_cast<int>(origWidth),
        static_cast<int>(origHeight)
    );

    if (origBytes) {
        env->ReleaseByteArrayElements(origRgbaArray, origBytes, JNI_ABORT);
    }
    env->ReleaseByteArrayElements(rgbaArray, bytes, 0);
}

JNIEXPORT void JNICALL
Java_com_topaz_enhancer_native_NativeUpscaler_nativePolishBitmap(
    JNIEnv* env,
    jobject /* thiz */,
    jobject bitmap,
    jfloat sharpen,
    jfloat recoverDetail,
    jfloat denoise,
    jfloat antiHalo,
    jfloat filmGrain,
    jfloat originalMix,
    jobject origBitmap
) {
    const topaz::TopazParams params{
        static_cast<float>(sharpen),
        static_cast<float>(recoverDetail),
        static_cast<float>(denoise),
        static_cast<float>(antiHalo),
        static_cast<float>(filmGrain),
        static_cast<float>(originalMix)
    };
    if (!bitmap || params.isNoOp()) {
        return;
    }
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        LOGE("nativePolishBitmap: invalid RGBA_8888 bitmap");
        return;
    }
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        LOGE("nativePolishBitmap: failed to lock pixels");
        return;
    }

    void* origPixels = nullptr;
    int origW = 0;
    int origH = 0;
    bool lockedOrig = false;
    if (origBitmap != nullptr && !env->IsSameObject(bitmap, origBitmap) && params.originalMix > 0.001f) {
        AndroidBitmapInfo origInfo{};
        if (AndroidBitmap_getInfo(env, origBitmap, &origInfo) == ANDROID_BITMAP_RESULT_SUCCESS &&
            origInfo.format == ANDROID_BITMAP_FORMAT_RGBA_8888 &&
            AndroidBitmap_lockPixels(env, origBitmap, &origPixels) == ANDROID_BITMAP_RESULT_SUCCESS &&
            origPixels != nullptr) {
            lockedOrig = true;
            origW = static_cast<int>(origInfo.width);
            origH = static_cast<int>(origInfo.height);
        }
    }

    topaz::applyTopazPolish(
        static_cast<uint8_t*>(pixels),
        static_cast<int>(info.width),
        static_cast<int>(info.height),
        params,
        static_cast<const uint8_t*>(origPixels),
        origW,
        origH
    );

    if (lockedOrig) {
        AndroidBitmap_unlockPixels(env, origBitmap);
    }
    AndroidBitmap_unlockPixels(env, bitmap);
}

JNIEXPORT jboolean JNICALL
Java_com_topaz_enhancer_native_NativeRife_nativeInit(
    JNIEnv* env,
    jobject /* thiz */,
    jobject assetManager,
    jstring modelBasePath,
    jint padMultiple
) {
    AAssetManager* mgr = AAssetManager_fromJava(env, assetManager);
    const char* pathChars = env->GetStringUTFChars(modelBasePath, nullptr);
    std::string path(pathChars ? pathChars : "");
    if (pathChars) {
        env->ReleaseStringUTFChars(modelBasePath, pathChars);
    }

    gRifeCancelFlag.store(false, std::memory_order_relaxed);
    if (!gRife) {
        gRife = std::make_unique<topaz::RifeInterpolator>();
    }
    return gRife->init(mgr, path, static_cast<int>(padMultiple)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_topaz_enhancer_native_NativeRife_nativeIsUsingVulkan(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    return (gRife && gRife->isUsingVulkan()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_topaz_enhancer_native_NativeRife_nativeCancel(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    gRifeCancelFlag.store(true, std::memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_com_topaz_enhancer_native_NativeRife_nativeRelease(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    if (gRife) {
        gRife->release();
        gRife.reset();
    }
    gRifeCancelFlag.store(false, std::memory_order_relaxed);
}

JNIEXPORT jint JNICALL
Java_com_topaz_enhancer_native_NativeRife_nativeInterpolateRgba(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray prevRgbaArray,
    jbyteArray currRgbaArray,
    jbyteArray outMidRgbaArray,
    jint width,
    jint height,
    jfloat timestep,
    jfloat sceneCutThreshold
) {
    if (!gRife) {
        LOGE("RIFE interpolator not initialized");
        return topaz::RifeInterpolator::kResultError;
    }

    jbyte* prevBytes = env->GetByteArrayElements(prevRgbaArray, nullptr);
    jbyte* currBytes = env->GetByteArrayElements(currRgbaArray, nullptr);
    jbyte* outMidBytes = env->GetByteArrayElements(outMidRgbaArray, nullptr);
    if (!prevBytes || !currBytes || !outMidBytes) {
        if (prevBytes) env->ReleaseByteArrayElements(prevRgbaArray, prevBytes, JNI_ABORT);
        if (currBytes) env->ReleaseByteArrayElements(currRgbaArray, currBytes, JNI_ABORT);
        if (outMidBytes) env->ReleaseByteArrayElements(outMidRgbaArray, outMidBytes, JNI_ABORT);
        return topaz::RifeInterpolator::kResultError;
    }

    const int result = gRife->interpolateRgba(
        reinterpret_cast<const uint8_t*>(prevBytes),
        reinterpret_cast<const uint8_t*>(currBytes),
        reinterpret_cast<uint8_t*>(outMidBytes),
        static_cast<int>(width),
        static_cast<int>(height),
        static_cast<float>(timestep),
        static_cast<float>(sceneCutThreshold),
        gRifeCancelFlag
    );

    env->ReleaseByteArrayElements(prevRgbaArray, prevBytes, JNI_ABORT);
    env->ReleaseByteArrayElements(currRgbaArray, currBytes, JNI_ABORT);
    env->ReleaseByteArrayElements(outMidRgbaArray, outMidBytes, 0);

    return static_cast<jint>(result);
}

JNIEXPORT jboolean JNICALL
Java_com_topaz_enhancer_native_NativeFaceRestorer_initFromFile(
    JNIEnv* env,
    jobject /* thiz */,
    jstring paramPath,
    jstring binPath
) {
    const char* paramChars = paramPath ? env->GetStringUTFChars(paramPath, nullptr) : nullptr;
    const char* binChars = binPath ? env->GetStringUTFChars(binPath, nullptr) : nullptr;
    std::string paramStr(paramChars ? paramChars : "");
    std::string binStr(binChars ? binChars : "");
    if (paramChars) env->ReleaseStringUTFChars(paramPath, paramChars);
    if (binChars) env->ReleaseStringUTFChars(binPath, binChars);

    if (!gFaceRestorer) {
        gFaceRestorer = std::make_unique<topaz::FaceRestorer>();
    }
    return gFaceRestorer->initFromFile(paramStr, binStr) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_topaz_enhancer_native_NativeFaceRestorer_isUsingVulkan(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    return (gFaceRestorer && gFaceRestorer->isUsingVulkan()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL
Java_com_topaz_enhancer_native_NativeFaceRestorer_restoreFaceRgba(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray cropRgbaArray,
    jint width,
    jint height
) {
    if (!gFaceRestorer || !cropRgbaArray || width <= 0 || height <= 0) {
        return nullptr;
    }

    const jsize inputLen = env->GetArrayLength(cropRgbaArray);
    const size_t expectedLen = static_cast<size_t>(width) * static_cast<size_t>(height) * 4;
    if (static_cast<size_t>(inputLen) < expectedLen) {
        LOGE("restoreFaceRgba: buffer too small (%d < %zu)", inputLen, expectedLen);
        return nullptr;
    }

    jbyte* cropBytes = env->GetByteArrayElements(cropRgbaArray, nullptr);
    if (!cropBytes) {
        return nullptr;
    }

    std::vector<uint8_t> outRgba;
    const bool ok = gFaceRestorer->restoreFaceRgba(
        reinterpret_cast<const uint8_t*>(cropBytes),
        static_cast<int>(width),
        static_cast<int>(height),
        outRgba
    );
    env->ReleaseByteArrayElements(cropRgbaArray, cropBytes, JNI_ABORT);

    if (!ok || outRgba.size() != expectedLen) {
        return nullptr;
    }

    jbyteArray resultArray = env->NewByteArray(static_cast<jsize>(outRgba.size()));
    if (!resultArray) {
        return nullptr;
    }
    env->SetByteArrayRegion(
        resultArray,
        0,
        static_cast<jsize>(outRgba.size()),
        reinterpret_cast<const jbyte*>(outRgba.data())
    );
    return resultArray;
}

JNIEXPORT void JNICALL
Java_com_topaz_enhancer_native_NativeFaceRestorer_release(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    if (gFaceRestorer) {
        gFaceRestorer->release();
        gFaceRestorer.reset();
    }
}

} // extern "C"
