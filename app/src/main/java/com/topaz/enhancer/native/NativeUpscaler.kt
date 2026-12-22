package com.topaz.enhancer.native

import android.content.res.AssetManager
import android.graphics.Bitmap

class NativeUpscaler {

    fun interface ProgressCallback {
        fun onProgress(percent: Int)
    }

    companion object {
        init {
            System.loadLibrary("topaz_upscaler")
        }

        const val RESULT_SUCCESS = 0
        const val RESULT_CANCELLED = 1
        const val RESULT_ERROR = -1
    }

    external fun nativeInit(assetManager: AssetManager, modelBasePath: String): Boolean
    external fun nativeIsUsingVulkan(): Boolean
    external fun nativeCancel()
    external fun nativeRelease()
    external fun nativeUpscaleBitmap(
        inputBitmap: Bitmap,
        outputBitmap: Bitmap,
        progressCallback: ProgressCallback?
    ): Int
}
