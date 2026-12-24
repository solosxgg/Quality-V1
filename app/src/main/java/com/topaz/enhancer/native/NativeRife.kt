package com.topaz.enhancer.native

import android.content.res.AssetManager

class NativeRife {

    companion object {
        init {
            System.loadLibrary("topaz_upscaler")
        }

        const val DEFAULT_MODEL_PATH = "models/rife-v4.6/flownet"
        const val DEFAULT_PAD_MULTIPLE = 32
        const val DEFAULT_SCENE_CUT_THRESHOLD = 0.25f

        const val RESULT_INTERPOLATED = 0
        const val RESULT_CANCELLED = 1
        const val RESULT_SCENE_CUT = 2
        const val RESULT_ERROR = -1
    }

    external fun nativeInit(
        assetManager: AssetManager,
        modelBasePath: String = DEFAULT_MODEL_PATH,
        padMultiple: Int = DEFAULT_PAD_MULTIPLE
    ): Boolean

    external fun nativeIsUsingVulkan(): Boolean

    external fun nativeCancel()

    external fun nativeRelease()

    external fun nativeInterpolateRgba(
        prevRgba: ByteArray,
        currRgba: ByteArray,
        outMidRgba: ByteArray,
        width: Int,
        height: Int,
        timestep: Float = 0.5f,
        sceneCutThreshold: Float = DEFAULT_SCENE_CUT_THRESHOLD
    ): Int
}
