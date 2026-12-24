package com.topaz.enhancer.native

class NativeFaceRestorer {

    companion object {
        init {
            System.loadLibrary("topaz_upscaler")
        }
    }

    external fun initFromFile(paramPath: String, binPath: String): Boolean

    external fun isUsingVulkan(): Boolean

    external fun restoreFaceRgba(
        cropRgba: ByteArray,
        width: Int,
        height: Int
    ): ByteArray?

    external fun release()
}
