package ai.miniskydive.app.brain

import android.content.Context
import android.content.SharedPreferences

data class AgentSettings(
    val llmBaseUrl: String = "https://api.openai.com/v1",
    val llmModel: String = "gpt-4o",
    val llmApiKey: String = "",
    // "local_th" (bundled offline Thai Typhoon) | "sensevoice" (bundled offline multilingual SenseVoice)
    // | "gemini" (Gemini API with same LLM key) | "remote" (external OpenAI-compatible ASR)
    val asrMode: String = "local_th",
    val asrEndpoint: String = "https://api.siliconflow.cn/v1/audio/transcriptions",
    val asrModel: String = "FunAudioLLM/SenseVoiceSmall",
    val asrApiKey: String = "",
    val earlyActionOnPartial: Boolean = true,
    val maxSteps: Int = 24,
    val llmMode: String = "openai", // "openai" (HTTP vision) | "gemini_live" (Gemini Live WebSocket + Gemini worker API)
    val useShizuku: Boolean = false, // execute taps/screenshots through Shizuku shell when authorized
    val workerModel: String = GeminiModelCatalog.DEFAULT_WORKER_MODEL, // Gemini screen-worker model (free tier choice)
    val workerThinkingLevel: String = "minimal", // minimal | low | medium | high
    val liveVoiceReply: Boolean = true, // speak replies through Gemini Live native audio (TTS fallback)
    val wakeWordEnabled: Boolean = true, // standby until selected wake word is heard (local Thai ASR, 0 quota)
    val wakeWords: String = WakeWordMatcher.DEFAULT_WAKE_WORD, // comma-separated selected wake words
    val wakeFollowUpSec: Int = 25, // seconds to stay awake for follow-up commands after waking
)

class AppPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("miniskydive_prefs", Context.MODE_PRIVATE)

    fun load(): AgentSettings {
        // v0.2.6: legacy stored "local" now means the bundled Thai Typhoon model (default);
        // the old multilingual SenseVoice model remains selectable as "sensevoice".
        val asrMode = normalizeAsrMode(prefs.getString("asr_mode", null))
        val rawAsrModel = sanitizeAsciiField(prefs.getString("asr_model", "FunAudioLLM/SenseVoiceSmall") ?: "FunAudioLLM/SenseVoiceSmall")
        // gemini-2.5-flash is deprecated and silently routed to 3.5 Flash-Lite; migrate the old saved default.
        val asrModel = if (asrMode == "gemini" && (rawAsrModel.isBlank() || rawAsrModel == "gemini-2.5-flash")) {
            GeminiModelCatalog.DEFAULT_ASR_MODEL
        } else {
            rawAsrModel
        }
        return AgentSettings(
            llmBaseUrl = sanitizeAsciiField(prefs.getString("llm_base_url", "https://api.openai.com/v1") ?: "https://api.openai.com/v1"),
            llmModel = sanitizeAsciiField(prefs.getString("llm_model", "gpt-4o") ?: "gpt-4o"),
            llmApiKey = sanitizeAsciiField(prefs.getString("llm_api_key", "") ?: ""),
            asrMode = asrMode,
            asrEndpoint = sanitizeAsciiField(
                prefs.getString("asr_endpoint", "https://api.siliconflow.cn/v1/audio/transcriptions")
                    ?: "https://api.siliconflow.cn/v1/audio/transcriptions"
            ),
            asrModel = asrModel,
            asrApiKey = sanitizeAsciiField(prefs.getString("asr_api_key", "") ?: ""),
            earlyActionOnPartial = prefs.getBoolean("early_action_on_partial", true),
            maxSteps = prefs.getInt("max_steps", 24),
            llmMode = normalizeLlmMode(prefs.getString("llm_mode", "openai")),
            useShizuku = prefs.getBoolean("use_shizuku", false),
            workerModel = sanitizeAsciiField(
                prefs.getString("worker_model", GeminiModelCatalog.DEFAULT_WORKER_MODEL)
                    ?: GeminiModelCatalog.DEFAULT_WORKER_MODEL
            ).ifBlank { GeminiModelCatalog.DEFAULT_WORKER_MODEL },
            workerThinkingLevel = GeminiModelCatalog.normalizeThinkingLevel(
                prefs.getString("worker_thinking_level", "minimal")
            ),
            liveVoiceReply = prefs.getBoolean("live_voice_reply", true),
            wakeWordEnabled = prefs.getBoolean("wake_word_enabled", true),
            wakeWords = WakeWordMatcher.serializeWords(
                prefs.getString("wake_words", WakeWordMatcher.DEFAULT_WAKE_WORD)
                    ?: WakeWordMatcher.DEFAULT_WAKE_WORD
            ),
            wakeFollowUpSec = (prefs.getInt("wake_follow_up_sec", 25)).coerceIn(10, 120),
        )
    }

    fun save(s: AgentSettings) {
        prefs.edit()
            .putString("llm_base_url", sanitizeAsciiField(s.llmBaseUrl).trimEnd('/'))
            .putString("llm_model", sanitizeAsciiField(s.llmModel))
            .putString("llm_api_key", sanitizeAsciiField(s.llmApiKey))
            .putString("asr_mode", normalizeAsrMode(s.asrMode))
            .putString("asr_endpoint", sanitizeAsciiField(s.asrEndpoint))
            .putString("asr_model", sanitizeAsciiField(s.asrModel))
            .putString("asr_api_key", sanitizeAsciiField(s.asrApiKey))
            .putBoolean("early_action_on_partial", s.earlyActionOnPartial)
            .putInt("max_steps", s.maxSteps.coerceIn(2, 48))
            .putString("llm_mode", normalizeLlmMode(s.llmMode))
            .putBoolean("use_shizuku", s.useShizuku)
            .putString("worker_model", GeminiModelCatalog.cleanModel(s.workerModel).ifBlank { GeminiModelCatalog.DEFAULT_WORKER_MODEL })
            .putString("worker_thinking_level", GeminiModelCatalog.normalizeThinkingLevel(s.workerThinkingLevel))
            .putBoolean("live_voice_reply", s.liveVoiceReply)
            .putBoolean("wake_word_enabled", s.wakeWordEnabled)
            .putString("wake_words", WakeWordMatcher.serializeWords(s.wakeWords))
            .putInt("wake_follow_up_sec", s.wakeFollowUpSec.coerceIn(10, 120))
            .apply()
    }

    companion object {
        private val UNICODE_DASHES = Regex("[\\u2010-\\u2015\\u2212\\uFE58\\uFE63\\uFF0D]")
        private val NON_VISIBLE_ASCII = Regex("[^\\x21-\\x7E]+")

        fun normalizeLlmMode(raw: String?): String =
            if (raw?.trim()?.lowercase() == "gemini_live") "gemini_live" else "openai"

        fun normalizeAsrMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
            "local_th", "local", "thai" -> "local_th"
            "sensevoice" -> "sensevoice"
            "gemini" -> "gemini"
            "remote" -> "remote"
            else -> "local_th"
        }

        /** Convert Chinese/mobile IME smart dashes (`–`, `—`, `－`) to ASCII `-` and strip non-ASCII/invisible chars. */
        fun sanitizeAsciiField(raw: String): String =
            raw.replace(UNICODE_DASHES, "-")
                .replace('：', ':')
                .replace('／', '/')
                .replace(NON_VISIBLE_ASCII, "")
    }
}
