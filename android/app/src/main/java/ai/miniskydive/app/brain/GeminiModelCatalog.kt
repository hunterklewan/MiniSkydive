package ai.miniskydive.app.brain

import org.json.JSONObject

/**
 * Catalogue of currently free Gemini worker-agent models plus helper functions for
 * mapping a user-selected speed/smarts trade-off to Gemini `thinkingConfig`.
 *
 * The Live voice model stays separate (`AgentSettings.llmModel`) so a fast/cheap
 * worker can read the screen without changing the live conversation model.
 */
object GeminiModelCatalog {
    const val DEFAULT_WORKER_MODEL = "gemini-3.5-flash-lite"
    const val DEFAULT_ASR_MODEL = "gemini-3.5-flash-lite"
    const val DEFAULT_LIVE_MODEL = "gemini-4-live"

    data class WorkerPreset(
        val id: String,
        val label: String,
        val badge: String,
        val description: String,
        val thinkingLevel: String,
    )

    /** Order: recommended default first, then smarter/escalation options. */
    val WORKER_PRESETS: List<WorkerPreset> = listOf(
        WorkerPreset(
            id = "gemini-3.5-flash-lite",
            label = "3.5 Flash-Lite",
            badge = "แนะนำ · เร็วสุด",
            description = "รับภาพ/เสียง/ข้อความ · thinking minimal · เหมาะกับ UI action loop",
            thinkingLevel = "minimal",
        ),
        WorkerPreset(
            id = "gemini-3.6-flash",
            label = "3.6 Flash",
            badge = "สมดุล",
            description = "agentic + spatial reasoning ดีขึ้น · ตั้ง thinking low เพื่อความเร็ว",
            thinkingLevel = "low",
        ),
        WorkerPreset(
            id = "gemini-3.8-flash",
            label = "3.8 Flash",
            badge = "ฉลาดสุดในตระกูล Flash",
            description = "งานยาก / long-horizon · thinking low (รุ่นนี้ไม่รองรับ minimal)",
            thinkingLevel = "low",
        ),
        WorkerPreset(
            id = "gemini-helium",
            label = "Helium",
            badge = "ฉลาด + เร็ว",
            description = "computer use / subagents · ตั้ง thinking low ไม่ให้ช้า",
            thinkingLevel = "low",
        ),
        WorkerPreset(
            id = "gemini-4-hydrogen",
            label = "4 Hydrogen",
            badge = "สำรอง · 1M context",
            description = "ฟรี 1M context · ค่าเริ่มต้นคิดหนัก ตั้ง thinking low",
            thinkingLevel = "low",
        ),
        WorkerPreset(
            id = "gemini-3.1-flash-lite",
            label = "3.1 Flash-Lite",
            badge = "รุ่นเก่า · เบา",
            description = "รุ่นก่อนหน้า ใช้เมื่อ 3.5 Flash-Lite ไม่ว่าง",
            thinkingLevel = "minimal",
        ),
    )

    val THINKING_LEVELS: List<String> = listOf("minimal", "low", "medium", "high")

    fun presetFor(model: String): WorkerPreset? {
        val clean = cleanModel(model)
        return WORKER_PRESETS.firstOrNull { it.id == clean }
    }

    fun cleanModel(raw: String?): String =
        AppPreferences.sanitizeAsciiField(raw.orEmpty()).trim().removePrefix("models/")

    /** Fallback to the fast default if a blank or live-only model was left in the worker field. */
    fun resolveWorkerModel(raw: String?): String {
        val clean = cleanModel(raw)
        if (clean.isBlank()) return DEFAULT_WORKER_MODEL
        val lower = clean.lowercase()
        if (lower.startsWith("gpt-") || lower == "gemini-4-live" || lower.startsWith("gemini-live")) {
            return DEFAULT_WORKER_MODEL
        }
        return clean
    }

    fun normalizeThinkingLevel(raw: String?): String {
        val clean = raw.orEmpty().trim().lowercase()
        return if (clean in THINKING_LEVELS) clean else "minimal"
    }

    /**
     * Some models do not accept every thinking level: 3.8 Flash and 4 Hydrogen
     * have no `minimal` mode, while 2.5-era models use `thinkingBudget` instead.
     */
    fun resolveThinkingLevel(model: String, requested: String?): String {
        val clean = cleanModel(model).lowercase()
        var level = normalizeThinkingLevel(requested)
        if (clean.startsWith("gemini-3.8") || clean.contains("hydrogen")) {
            if (level == "minimal") level = "low"
        }
        return level
    }

    /**
     * Builds the generationConfig thinking block appropriate for the selected model.
     * Returns null for models where no thinking override should be sent.
     */
    fun thinkingConfig(model: String, requested: String?): JSONObject? {
        val clean = cleanModel(model).lowercase()
        if (clean.startsWith("gemini-2.5")) {
            return JSONObject().put("thinkingBudget", 0)
        }
        if (clean.startsWith("gemini-2.0") || clean.startsWith("gemini-1.5") || clean.startsWith("gemini-pro")) {
            // Older models reject thinkingConfig entirely.
            return null
        }
        return JSONObject().put("thinkingLevel", resolveThinkingLevel(clean, requested))
    }
}
