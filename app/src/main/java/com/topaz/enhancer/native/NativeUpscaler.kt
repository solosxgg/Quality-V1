package com.topaz.enhancer.native

import android.content.res.AssetManager
import android.graphics.Bitmap
import com.topaz.enhancer.TopazParams

class NativeUpscaler {

    fun interface ProgressCallback {
        fun onProgress(percent: Int)
    }

    fun interface TileProgressCallback {
        fun onProgress(percent: Int, completedTiles: Int, totalTiles: Int)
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
        sharpen: Float,
        recoverDetail: Float,
        denoise: Float,
        antiHalo: Float,
        filmGrain: Float,
        originalMix: Float,
        scale: Int,
        progressCallback: TileProgressCallback?
    ): Int

    external fun nativeUpscaleRgba(
        inRgba: ByteArray,
        width: Int,
        height: Int,
        outRgba: ByteArray,
        sharpen: Float,
        recoverDetail: Float,
        denoise: Float,
        antiHalo: Float,
        filmGrain: Float,
        originalMix: Float,
        scale: Int,
        progressCallback: TileProgressCallback? = null
    ): Int

    external fun nativePolishRgba(
        rgba: ByteArray,
        width: Int,
        height: Int,
        sharpen: Float,
        recoverDetail: Float,
        denoise: Float,
        antiHalo: Float,
        filmGrain: Float,
        originalMix: Float,
        origRgba: ByteArray? = null,
        origWidth: Int = 0,
        origHeight: Int = 0
    )

    external fun nativePolishBitmap(
        bitmap: Bitmap,
        sharpen: Float,
        recoverDetail: Float,
        denoise: Float,
        antiHalo: Float,
        filmGrain: Float,
        originalMix: Float,
        origBitmap: Bitmap? = null
    )

    fun upscaleBitmap(
        inputBitmap: Bitmap,
        outputBitmap: Bitmap,
        params: TopazParams,
        scale: Int,
        progressCallback: ProgressCallback? = null
    ): Int {
        val adapter = progressCallback?.let { cb ->
            TileProgressCallback { pct, _, _ -> cb.onProgress(pct) }
        }
        return upscaleBitmapWithTiles(
            inputBitmap = inputBitmap,
            outputBitmap = outputBitmap,
            params = params,
            scale = scale,
            progressCallback = adapter
        )
    }

    fun upscaleBitmapWithTiles(
        inputBitmap: Bitmap,
        outputBitmap: Bitmap,
        params: TopazParams,
        scale: Int,
        progressCallback: TileProgressCallback? = null
    ): Int {
        return nativeUpscaleBitmap(
            inputBitmap = inputBitmap,
            outputBitmap = outputBitmap,
            sharpen = params.sharpen,
            recoverDetail = params.recoverDetail,
            denoise = params.denoise,
            antiHalo = params.antiHalo,
            filmGrain = params.filmGrain,
            originalMix = params.originalMix,
            scale = scale,
            progressCallback = progressCallback
        )
    }

    fun upscaleRgba(
        inRgba: ByteArray,
        width: Int,
        height: Int,
        outRgba: ByteArray,
        params: TopazParams,
        scale: Int,
        progressCallback: ProgressCallback? = null
    ): Int {
        val adapter = progressCallback?.let { cb ->
            TileProgressCallback { pct, _, _ -> cb.onProgress(pct) }
        }
        return upscaleRgbaWithTiles(
            inRgba = inRgba,
            width = width,
            height = height,
            outRgba = outRgba,
            params = params,
            scale = scale,
            progressCallback = adapter
        )
    }

    fun upscaleRgbaWithTiles(
        inRgba: ByteArray,
        width: Int,
        height: Int,
        outRgba: ByteArray,
        params: TopazParams,
        scale: Int,
        progressCallback: TileProgressCallback? = null
    ): Int {
        return nativeUpscaleRgba(
            inRgba = inRgba,
            width = width,
            height = height,
            outRgba = outRgba,
            sharpen = params.sharpen,
            recoverDetail = params.recoverDetail,
            denoise = params.denoise,
            antiHalo = params.antiHalo,
            filmGrain = params.filmGrain,
            originalMix = params.originalMix,
            scale = scale,
            progressCallback = progressCallback
        )
    }

    fun polishRgba(
        rgba: ByteArray,
        width: Int,
        height: Int,
        params: TopazParams,
        origRgba: ByteArray? = null,
        origWidth: Int = 0,
        origHeight: Int = 0
    ) {
        nativePolishRgba(
            rgba = rgba,
            width = width,
            height = height,
            sharpen = params.sharpen,
            recoverDetail = params.recoverDetail,
            denoise = params.denoise,
            antiHalo = params.antiHalo,
            filmGrain = params.filmGrain,
            originalMix = params.originalMix,
            origRgba = origRgba,
            origWidth = origWidth,
            origHeight = origHeight
        )
    }

    fun polishBitmap(
        bitmap: Bitmap,
        params: TopazParams,
        origBitmap: Bitmap? = null
    ) {
        nativePolishBitmap(
            bitmap = bitmap,
            sharpen = params.sharpen,
            recoverDetail = params.recoverDetail,
            denoise = params.denoise,
            antiHalo = params.antiHalo,
            filmGrain = params.filmGrain,
            originalMix = params.originalMix,
            origBitmap = origBitmap
        )
    }

    fun polishBitmap(bitmap: Bitmap, strength: Float) {
        polishBitmap(bitmap, TopazParams.fromLegacyStrength(strength))
    }
}
