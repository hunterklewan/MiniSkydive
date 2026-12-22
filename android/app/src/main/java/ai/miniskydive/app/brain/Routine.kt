package ai.miniskydive.app.brain

import android.content.Context
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToLong

/**
 * A local, zero-LLM recurring routine such as "เปิด facebook แล้วเลื่อนจอทุก 1 วินาที".
 * The loop runs entirely on-device via RoutineScheduler; no API tokens are spent per tick.
 */
data class RoutineSpec(
    val appName: String? = null,
    val action: String = "scroll_down",
    val intervalMs: Long = 1000L,
    val displayLabel: String = "",
) {
    fun scrollCommand(): ActionCommand = when (action) {
        "scroll_up" -> ActionCommand(verb = "scroll", raw = "routine", x = 0.5f, y = 0.5f, dx = 0, dy = 5)
        "scroll_left" -> ActionCommand(verb = "scroll", raw = "routine", x = 0.5f, y = 0.5f, dx = 5, dy = 0)
        "scroll_right" -> ActionCommand(verb = "scroll", raw = "routine", x = 0.5f, y = 0.5f, dx = -5, dy = 0)
        else -> ActionCommand(verb = "scroll", raw = "routine", x = 0.5f, y = 0.5f, dx = 0, dy = -5)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("appName", appName ?: "")
        .put("action", action)
        .put("intervalMs", intervalMs)
        .put("displayLabel", displayLabel)

    companion object {
        fun fromJson(raw: String): RoutineSpec? = runCatching {
            val o = JSONObject(raw)
            val interval = o.optLong("intervalMs", 0L)
            if (interval < 500L) return null
            RoutineSpec(
                appName = o.optString("appName", "").ifBlank { null },
                action = o.optString("action", "scroll_down"),
                intervalMs = interval,
                displayLabel = o.optString("displayLabel", "").ifBlank {
                    "เลื่อนจอทุก ${RoutineParser.intervalLabel(interval)}"
                },
            )
        }.getOrNull()
    }
}

object RoutineParser {
    private const val MIN_INTERVAL_MS = 500L
    private const val MAX_INTERVAL_MS = 24L * 60L * 60L * 1000L

    private val RECURRING_RE = Regex(
        """(?:ทุก(?:ๆ|\s)*|every\s+)(\d+(?:\.\d+)?)?\s*(วินาที|วิ|นาที|ชั่วโมง|seconds?|secs?|minutes?|mins?|hours?|hrs?|s|m|h)(?![A-Za-z])""",
        RegexOption.IGNORE_CASE,
    )
    private val OPEN_APP_RE = Regex("""(?:เปิด(?:แอป|แอพ)?|open|launch)\s*""", RegexOption.IGNORE_CASE)
    private val UP_RE = Regex("""\bup\b""", RegexOption.IGNORE_CASE)
    private val DOWN_RE = Regex("""\bdown\b""", RegexOption.IGNORE_CASE)
    private val LEFT_RE = Regex("""\bleft\b""", RegexOption.IGNORE_CASE)
    private val RIGHT_RE = Regex("""\bright\b""", RegexOption.IGNORE_CASE)
    private val STOP_PATTERNS = listOf(
        "หยุดเลื่อนจอ", "หยุดเลื่อนหน้าจอ", "หยุดเลื่อน", "หยุดสกรอล", "หยุด scroll",
        "เลิกเลื่อนจอ", "เลิกเลื่อน", "เลิกสกรอล", "ยกเลิกเลื่อนจอ", "ยกเลิก routine",
        "stop scrolling", "stop scroll", "stop routine", "stop the routine", "cancel routine",
    )

    fun parse(rawText: String): RoutineSpec? {
        val text = normalizeDigits(rawText).trim()
        if (text.isEmpty()) return null
        val lower = text.lowercase(Locale.ROOT)
        if (!hasScrollIntent(lower)) return null
        val match = RECURRING_RE.find(lower) ?: return null
        val amount = match.groupValues[1].toDoubleOrNull() ?: 1.0
        if (amount <= 0.0) return null
        val unit = match.groupValues[2].lowercase(Locale.ROOT)
        val ms = when {
            unit.startsWith("ชั่วโมง") || unit.startsWith("hour") || unit.startsWith("hr") || unit == "h" -> amount * 3_600_000.0
            unit.startsWith("นาที") || unit.startsWith("min") || unit == "m" -> amount * 60_000.0
            else -> amount * 1000.0
        }
        val intervalMs = ms.roundToLong().coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
        val action = when {
            lower.contains("ขึ้น") || UP_RE.containsMatchIn(lower) -> "scroll_up"
            lower.contains("ซ้าย") || LEFT_RE.containsMatchIn(lower) -> "scroll_left"
            lower.contains("ขวา") || RIGHT_RE.containsMatchIn(lower) -> "scroll_right"
            else -> "scroll_down"
        }
        val directionLabel = when (action) {
            "scroll_up" -> "ขึ้น"
            "scroll_left" -> "ซ้าย"
            "scroll_right" -> "ขวา"
            else -> "ลง"
        }
        val appName = extractAppName(text)
        return RoutineSpec(
            appName = appName,
            action = action,
            intervalMs = intervalMs,
            displayLabel = "เลื่อนจอ${directionLabel}ทุก ${intervalLabel(intervalMs)}",
        )
    }

    fun looksLikeRoutine(rawText: String): Boolean {
        val lower = normalizeDigits(rawText).lowercase(Locale.ROOT)
        if (!hasScrollIntent(lower)) return false
        return lower.contains("ทุก") || lower.contains("every") ||
            lower.contains("เปิด") || lower.contains("open") || lower.contains("launch")
    }

    fun isStopCommand(rawText: String): Boolean {
        val lower = normalizeDigits(rawText).trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return false
        return STOP_PATTERNS.any { lower.contains(it) }
    }

    fun intervalLabel(ms: Long): String = when {
        ms >= 3_600_000L && ms % 3_600_000L == 0L -> "${ms / 3_600_000L} ชั่วโมง"
        ms >= 60_000L && ms % 60_000L == 0L -> "${ms / 60_000L} นาที"
        ms >= 1000L && ms % 1000L == 0L -> "${ms / 1000L} วินาที"
        else -> String.format(Locale.US, "%.1f วินาที", ms / 1000.0)
    }

    private fun hasScrollIntent(lower: String): Boolean {
        if (lower.contains("เลื่อนจอ") || lower.contains("เลื่อนหน้าจอ") || lower.contains("สกรอล") ||
            lower.contains("scroll") || lower.contains("swipe")
        ) return true
        return (lower.contains("เลื่อนลง") || lower.contains("เลื่อนขึ้น")) &&
            (lower.contains("ทุก") || lower.contains("every"))
    }

    private fun extractAppName(text: String): String? {
        val match = OPEN_APP_RE.find(text) ?: return null
        var rest = text.substring(match.range.last + 1)
        val lower = rest.lowercase(Locale.ROOT)
        val delimiters = listOf("แล้ว", "และ", "พร้อม", "ค่อย", "เลื่อน", "สกรอล", "scroll", "ทุก", "every", " and ")
        var cut = rest.length
        for (d in delimiters) {
            val idx = lower.indexOf(d)
            if (idx in 0 until cut) cut = idx
        }
        rest = rest.substring(0, cut).trim().trim('"', '\'', ',', '.')
        rest = rest.removePrefix("แอป").removePrefix("แอพ").trim()
        return rest.ifBlank { null }
    }

    private fun normalizeDigits(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            sb.append(
                when (ch) {
                    in '๐'..'๙' -> '0' + (ch - '๐')
                    in '٠'..'٩' -> '0' + (ch - '٠')
                    else -> ch
                }
            )
        }
        return sb.toString()
    }
}

/** Persists the active routine so it can resume when the companion service restarts. */
class RoutineStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("miniskydive_routine", Context.MODE_PRIVATE)

    fun save(spec: RoutineSpec) {
        prefs.edit().putString("active", spec.toJson().toString()).apply()
    }

    fun load(): RoutineSpec? {
        val raw = prefs.getString("active", null) ?: return null
        return RoutineSpec.fromJson(raw)
    }

    fun clear() {
        prefs.edit().remove("active").apply()
    }
}
