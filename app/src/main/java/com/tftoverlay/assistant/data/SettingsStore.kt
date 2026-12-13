package com.tftoverlay.assistant.data

import android.content.Context
import com.tftoverlay.assistant.model.AiMode
import com.tftoverlay.assistant.model.AppSettings

class SettingsStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): AppSettings {
        return AppSettings(
            aiMode = AiMode.fromKey(prefs.getString(KEY_AI_MODE, AiMode.LOCAL_LLAMA.key)),
            geminiApiKey = prefs.getString(KEY_GEMINI_API_KEY, "") ?: "",
            geminiModel = prefs.getString(KEY_GEMINI_MODEL, AppSettings.DEFAULT_GEMINI_MODEL)
                .orEmpty()
                .ifBlank { AppSettings.DEFAULT_GEMINI_MODEL },
            localEndpoint = prefs.getString(KEY_LOCAL_ENDPOINT, AppSettings.DEFAULT_LOCAL_ENDPOINT)
                .orEmpty()
                .ifBlank { AppSettings.DEFAULT_LOCAL_ENDPOINT },
            localModel = prefs.getString(KEY_LOCAL_MODEL, AppSettings.DEFAULT_LOCAL_MODEL)
                .orEmpty()
                .ifBlank { AppSettings.DEFAULT_LOCAL_MODEL },
            localModelPath = prefs.getString(KEY_LOCAL_MODEL_PATH, AppSettings.DEFAULT_LOCAL_MODEL_PATH)
                .orEmpty()
                .ifBlank { AppSettings.DEFAULT_LOCAL_MODEL_PATH },
            cpuThreads = prefs.getInt(KEY_CPU_THREADS, AppSettings.DEFAULT_CPU_THREADS)
                .coerceIn(1, 8),
            contextSize = prefs.getInt(KEY_CONTEXT_SIZE, AppSettings.DEFAULT_CONTEXT_SIZE)
                .coerceIn(512, 8192),
            lockedUnitsCsv = prefs.getString(KEY_LOCKED_UNITS, "") ?: "",
            temperature = prefs.getFloat(KEY_TEMPERATURE, AppSettings.DEFAULT_TEMPERATURE)
                .coerceIn(0.0f, 1.5f),
            maxTokens = prefs.getInt(KEY_MAX_TOKENS, AppSettings.DEFAULT_MAX_TOKENS)
                .coerceIn(48, 1024),
            latencyAlertMs = prefs.getLong(KEY_LATENCY_ALERT_MS, AppSettings.DEFAULT_LATENCY_ALERT_MS)
                .coerceIn(500L, 15_000L),
            showThinkingBlock = prefs.getBoolean(KEY_SHOW_THINKING, false),
            ultraLowLatencyMode = prefs.getBoolean(KEY_ULTRA_LOW_LATENCY, true),
            autoAnalyzeOnNewRound = prefs.getBoolean(KEY_AUTO_ANALYZE_ROUND, true),
            autoLaunchTft = prefs.getBoolean(KEY_AUTO_LAUNCH_TFT, true)
        )
    }

    fun save(settings: AppSettings) {
        prefs.edit()
            .putString(KEY_AI_MODE, settings.aiMode.key)
            .putString(KEY_GEMINI_API_KEY, settings.geminiApiKey.trim())
            .putString(
                KEY_GEMINI_MODEL,
                settings.geminiModel.trim().ifBlank { AppSettings.DEFAULT_GEMINI_MODEL }
            )
            .putString(
                KEY_LOCAL_ENDPOINT,
                settings.localEndpoint.trim().ifBlank { AppSettings.DEFAULT_LOCAL_ENDPOINT }
            )
            .putString(
                KEY_LOCAL_MODEL,
                settings.localModel.trim().ifBlank { AppSettings.DEFAULT_LOCAL_MODEL }
            )
            .putString(
                KEY_LOCAL_MODEL_PATH,
                settings.localModelPath.trim().ifBlank { AppSettings.DEFAULT_LOCAL_MODEL_PATH }
            )
            .putInt(KEY_CPU_THREADS, settings.sanitizedCpuThreads())
            .putInt(KEY_CONTEXT_SIZE, settings.sanitizedContextSize())
            .putString(KEY_LOCKED_UNITS, settings.lockedUnitsCsv.trim())
            .putFloat(KEY_TEMPERATURE, settings.sanitizedTemperature())
            .putInt(KEY_MAX_TOKENS, settings.sanitizedMaxTokens())
            .putLong(KEY_LATENCY_ALERT_MS, settings.sanitizedLatencyAlertMs())
            .putBoolean(KEY_SHOW_THINKING, settings.showThinkingBlock)
            .putBoolean(KEY_ULTRA_LOW_LATENCY, settings.ultraLowLatencyMode)
            .putBoolean(KEY_AUTO_ANALYZE_ROUND, settings.autoAnalyzeOnNewRound)
            .putBoolean(KEY_AUTO_LAUNCH_TFT, settings.autoLaunchTft)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "tft_overlay_assistant_prefs"
        private const val KEY_AI_MODE = "ai_mode"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_LOCAL_ENDPOINT = "local_endpoint"
        private const val KEY_LOCAL_MODEL = "local_model"
        private const val KEY_LOCAL_MODEL_PATH = "local_model_path"
        private const val KEY_CPU_THREADS = "cpu_threads"
        private const val KEY_CONTEXT_SIZE = "context_size"
        private const val KEY_LOCKED_UNITS = "locked_units_csv"
        private const val KEY_TEMPERATURE = "temperature"
        private const val KEY_MAX_TOKENS = "max_tokens"
        private const val KEY_LATENCY_ALERT_MS = "latency_alert_ms"
        private const val KEY_SHOW_THINKING = "show_thinking_block"
        private const val KEY_ULTRA_LOW_LATENCY = "ultra_low_latency_mode"
        private const val KEY_AUTO_ANALYZE_ROUND = "auto_analyze_on_new_round"
        private const val KEY_AUTO_LAUNCH_TFT = "auto_launch_tft"
    }
}
