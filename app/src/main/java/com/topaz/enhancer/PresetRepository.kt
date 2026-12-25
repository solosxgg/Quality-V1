package com.topaz.enhancer

import android.content.Context
import com.topaz.enhancer.native.NativeRife
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

class PresetRepository(context: Context) {

    companion object {
        private const val PREFS_NAME = "topaz_studio_presets_prefs"
        private const val KEY_PHOTO_SETTINGS = "photo_studio_settings_json"
        private const val KEY_VIDEO_SETTINGS = "video_studio_settings_json"
        private const val KEY_CUSTOM_PRESETS = "custom_presets_json"
        private const val CURRENT_SCHEMA_VERSION = 3
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun savePhotoSettings(settings: PhotoStudioSettings) {
        try {
            val obj = JSONObject().apply {
                put("schemaVersion", CURRENT_SCHEMA_VERSION)
                put("preset", settings.preset.name)
                put("modelAssetPath", settings.modelAssetPath)
                put("scale", settings.scale)
                put("topazParams", topazParamsToJson(settings.topazParams))
                put("maxOutputResolution", settings.maxOutputResolution.name)
                put("enableFaceRecovery", settings.enableFaceRecovery)
                put("faceStrength", settings.faceStrength.toDouble())
                put("activeCustomPresetId", settings.activeCustomPresetId ?: "")
            }
            prefs.edit().putString(KEY_PHOTO_SETTINGS, obj.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun loadPhotoSettings(): PhotoStudioSettings {
        val raw = prefs.getString(KEY_PHOTO_SETTINGS, null) ?: return PhotoStudioSettings()
        return try {
            val obj = JSONObject(raw)
            val schemaVersion = obj.optInt("schemaVersion", 1)
            if (schemaVersion < CURRENT_SCHEMA_VERSION) {
                return PhotoStudioSettings().also { savePhotoSettings(it) }
            }
            val preset = parsePreset(obj.optString("preset"), EnhancementPreset.THEIA)
            val scale = obj.optInt("scale", preset.defaultScale).let { if (it == 2 || it == 4) it else 4 }
            val modelPath = sanitizeModelPath(obj.optString("modelAssetPath", preset.modelAssetPath))
            val params = obj.optJSONObject("topazParams")?.let { jsonToTopazParams(it) } ?: preset.defaultParams
            val resCap = runCatching {
                PhotoResolutionCap.valueOf(obj.optString("maxOutputResolution", PhotoResolutionCap.CAP_4K.name))
            }.getOrDefault(PhotoResolutionCap.CAP_4K)
            val customId = obj.optString("activeCustomPresetId").takeIf { it.isNotBlank() }
            PhotoStudioSettings(
                preset = preset,
                modelAssetPath = modelPath,
                scale = scale,
                topazParams = params,
                maxOutputResolution = resCap,
                enableFaceRecovery = obj.optBoolean("enableFaceRecovery", preset.defaultFaceRecovery),
                faceStrength = obj.optDouble("faceStrength", preset.defaultFaceStrength.toDouble()).toFloat().coerceIn(0f, 1f),
                activeCustomPresetId = customId
            )
        } catch (_: Exception) {
            PhotoStudioSettings()
        }
    }

    fun saveVideoSettings(settings: VideoStudioSettings) {
        try {
            val obj = JSONObject().apply {
                put("schemaVersion", CURRENT_SCHEMA_VERSION)
                put("preset", settings.preset.name)
                put("modelAssetPath", settings.modelAssetPath)
                put("scale", settings.scale)
                put("topazParams", topazParamsToJson(settings.topazParams))
                put("enableFaceRecovery", settings.enableFaceRecovery)
                put("faceStrength", settings.faceStrength.toDouble())
                put("enableRife", settings.enableRife)
                put("sceneCutGuard", settings.sceneCutGuard)
                put("rifeSceneCutSensitivity", settings.rifeSceneCutSensitivity.toDouble())
                put("codec", settings.codec.name)
                put("bitrateTier", settings.bitrateTier.name)
                put("thermalAutoPause", settings.thermalAutoPause)
                put("trimDuration", settings.trimDuration.name)
                put("activeCustomPresetId", settings.activeCustomPresetId ?: "")
            }
            prefs.edit().putString(KEY_VIDEO_SETTINGS, obj.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun loadVideoSettings(): VideoStudioSettings {
        val raw = prefs.getString(KEY_VIDEO_SETTINGS, null) ?: return VideoStudioSettings()
        return try {
            val obj = JSONObject(raw)
            val schemaVersion = obj.optInt("schemaVersion", 1)
            if (schemaVersion < CURRENT_SCHEMA_VERSION) {
                return VideoStudioSettings().also { saveVideoSettings(it) }
            }
            val preset = parsePreset(obj.optString("preset"), EnhancementPreset.THEIA)
            val scale = obj.optInt("scale", 2).let { if (it == 1 || it == 2 || it == 4) it else 2 }
            val modelPath = sanitizeModelPath(obj.optString("modelAssetPath", preset.modelAssetPath))
            val params = obj.optJSONObject("topazParams")?.let { jsonToTopazParams(it) } ?: preset.defaultParams
            val codec = runCatching {
                VideoCodecOption.valueOf(obj.optString("codec", VideoCodecOption.H264.name))
            }.getOrDefault(VideoCodecOption.H264)
            val tier = runCatching {
                BitrateTier.valueOf(obj.optString("bitrateTier", BitrateTier.HIGH.name))
            }.getOrDefault(BitrateTier.HIGH)
            val trim = runCatching {
                VideoTrimDuration.valueOf(obj.optString("trimDuration", VideoTrimDuration.FIRST_3S.name))
            }.getOrDefault(VideoTrimDuration.FIRST_3S)
            val customId = obj.optString("activeCustomPresetId").takeIf { it.isNotBlank() }

            VideoStudioSettings(
                preset = preset,
                modelAssetPath = modelPath,
                scale = scale,
                topazParams = params,
                enableFaceRecovery = obj.optBoolean("enableFaceRecovery", preset.defaultFaceRecovery),
                faceStrength = obj.optDouble("faceStrength", 0.70).toFloat().coerceIn(0f, 1f),
                enableRife = obj.optBoolean("enableRife", false),
                sceneCutGuard = obj.optBoolean("sceneCutGuard", true),
                rifeSceneCutSensitivity = obj.optDouble(
                    "rifeSceneCutSensitivity",
                    NativeRife.DEFAULT_SCENE_CUT_THRESHOLD.toDouble()
                ).toFloat().coerceIn(0.10f, 0.50f),
                codec = codec,
                bitrateTier = tier,
                thermalAutoPause = obj.optBoolean("thermalAutoPause", true),
                trimDuration = trim,
                activeCustomPresetId = customId
            )
        } catch (_: Exception) {
            VideoStudioSettings()
        }
    }

    fun saveCustomPresets(presets: List<CustomPreset>) {
        try {
            val arr = JSONArray()
            presets.forEach { arr.put(customPresetToJson(it)) }
            prefs.edit().putString(KEY_CUSTOM_PRESETS, arr.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun loadCustomPresets(): List<CustomPreset> {
        val raw = prefs.getString(KEY_CUSTOM_PRESETS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList<CustomPreset> {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    runCatching { jsonToCustomPreset(obj, preserveId = true) }
                        .getOrNull()
                        ?.let { add(it) }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun exportPresetToJson(preset: CustomPreset): String {
        return customPresetToJson(preset).toString(2)
    }

    fun importPresetFromJson(rawJson: String): Result<CustomPreset> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Preset JSON is empty."))
        }
        return try {
            val obj = JSONObject(trimmed)
            val parsed = jsonToCustomPreset(obj, preserveId = false)
            Result.success(parsed)
        } catch (e: Exception) {
            Result.failure(IllegalArgumentException("Invalid preset JSON: ${e.message ?: "parse error"}"))
        }
    }

    private fun customPresetToJson(preset: CustomPreset): JSONObject {
        return JSONObject().apply {
            put("id", preset.id)
            put("name", preset.name)
            put("modelAssetPath", preset.modelAssetPath)
            put("scale", preset.scale)
            put("topazParams", topazParamsToJson(preset.topazParams))
            put("enableFaceRecovery", preset.enableFaceRecovery)
            put("faceStrength", preset.faceStrength.toDouble())
            put("enableRife", preset.enableRife)
            put("sceneCutGuard", preset.sceneCutGuard)
            put("rifeSceneCutSensitivity", preset.rifeSceneCutSensitivity.toDouble())
            put("codec", preset.codec.name)
            put("bitrateTier", preset.bitrateTier.name)
            put("createdAtMs", preset.createdAtMs)
        }
    }

    private fun jsonToCustomPreset(obj: JSONObject, preserveId: Boolean): CustomPreset {
        val rawName = obj.optString("name", "").trim()
        val name = if (rawName.isNotEmpty()) rawName.take(36) else "Imported Preset"
        val rawId = obj.optString("id", "").trim()
        val id = if (preserveId && rawId.isNotEmpty()) rawId else UUID.randomUUID().toString().substring(0, 8)

        val scale = obj.optInt("scale", 4).let { if (it == 1 || it == 2 || it == 4) it else 4 }
        val modelPath = sanitizeModelPath(obj.optString("modelAssetPath", ModelAssets.MODEL_GENERAL_V3))
        val params = obj.optJSONObject("topazParams")?.let { jsonToTopazParams(it) } ?: TopazParams()
        val codec = runCatching {
            VideoCodecOption.valueOf(obj.optString("codec", VideoCodecOption.H264.name))
        }.getOrDefault(VideoCodecOption.H264)
        val tier = runCatching {
            BitrateTier.valueOf(obj.optString("bitrateTier", BitrateTier.HIGH.name))
        }.getOrDefault(BitrateTier.HIGH)

        return CustomPreset(
            id = id,
            name = name,
            modelAssetPath = modelPath,
            scale = scale,
            topazParams = params,
            enableFaceRecovery = obj.optBoolean("enableFaceRecovery", false),
            faceStrength = obj.optDouble("faceStrength", 0.75).toFloat().coerceIn(0f, 1f),
            enableRife = obj.optBoolean("enableRife", false),
            sceneCutGuard = obj.optBoolean("sceneCutGuard", true),
            rifeSceneCutSensitivity = obj.optDouble(
                "rifeSceneCutSensitivity",
                NativeRife.DEFAULT_SCENE_CUT_THRESHOLD.toDouble()
            ).toFloat().coerceIn(0.10f, 0.50f),
            codec = codec,
            bitrateTier = tier,
            createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis())
        )
    }

    private fun topazParamsToJson(params: TopazParams): JSONObject {
        return JSONObject().apply {
            put("sharpen", params.sharpen.toDouble())
            put("recoverDetail", params.recoverDetail.toDouble())
            put("denoise", params.denoise.toDouble())
            put("antiHalo", params.antiHalo.toDouble())
            put("filmGrain", params.filmGrain.toDouble())
            put("originalMix", params.originalMix.toDouble())
        }
    }

    private fun jsonToTopazParams(obj: JSONObject): TopazParams {
        return TopazParams(
            sharpen = obj.optDouble("sharpen", 0.65).toFloat(),
            recoverDetail = obj.optDouble("recoverDetail", 0.55).toFloat(),
            denoise = obj.optDouble("denoise", 0.25).toFloat(),
            antiHalo = obj.optDouble("antiHalo", 0.70).toFloat(),
            filmGrain = obj.optDouble("filmGrain", 0.12).toFloat(),
            originalMix = obj.optDouble("originalMix", 0.15).toFloat()
        ).clamped()
    }

    private fun parsePreset(raw: String, fallback: EnhancementPreset): EnhancementPreset {
        return runCatching { EnhancementPreset.valueOf(raw) }.getOrDefault(fallback)
    }

    private fun sanitizeModelPath(path: String): String {
        return when (path) {
            ModelAssets.MODEL_X4PLUS -> ModelAssets.MODEL_X4PLUS
            ModelAssets.MODEL_ANIME_V3 -> ModelAssets.MODEL_ANIME_V3
            else -> ModelAssets.MODEL_GENERAL_V3
        }
    }
}
