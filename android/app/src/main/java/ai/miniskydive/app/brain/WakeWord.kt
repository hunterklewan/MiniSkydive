package ai.miniskydive.app.brain

/**
 * Zero-token wake-word matching on top of the embedded offline Thai ASR transcript.
 *
 * The app already ships Silero VAD + Typhoon Thai ASR. In standby mode the voice loop only runs
 * VAD and the local Thai decoder on finished speech segments (no network, no Gemini quota); this
 * matcher decides whether the segment starts/contains a selected wake word and splits off an
 * optional command spoken right after it ("ไอโบ เปิด facebook" → command "เปิด facebook").
 */
data class WakeMatch(
    val word: String,
    val command: String,
    val transcript: String,
)

object WakeWordMatcher {
    const val DEFAULT_WAKE_WORD = "ไอโบ"

    /** Presets shown as checkboxes in settings; users can also type any custom Thai/English word. */
    val PRESET_WAKE_WORDS = listOf("ไอโบ", "จาร์วิส", "โบโบ", "ฮัลโหล")

    private val PUNCT = Regex("[\\p{Punct}。，！？…~～、\"'“”‘’()（）\\[\\]【】]+")
    private val SPACES = Regex("\\s+")
    private val POLITE_PREFIX = Regex("^(ครับ|ค่ะ|คะ|นะ|จ้า|เด้อ|please)(?:\\s+|$)?", RegexOption.IGNORE_CASE)
    private val ALIASES = mapOf(
        "ไอโบ" to listOf("ไอโบ", "ไอบอ", "อัยโบ"),
        "จาร์วิส" to listOf("จาร์วิส", "จาวิส", "jarvis"),
        "โบโบ" to listOf("โบโบ", "โบ โบ"),
    )

    /** Split the comma/newline separated preference into clean, unique wake words (default ไอโบ). */
    fun parseWords(raw: String?): List<String> {
        val parts = raw.orEmpty()
            .split(',', '\n', ';', '|', '、')
            .map { normalizeText(it) }
            .filter { it.isNotEmpty() }
            .distinctBy { compact(it) }
        return parts.ifEmpty { listOf(DEFAULT_WAKE_WORD) }
    }

    fun serializeWords(raw: String?): String = parseWords(raw).joinToString(", ")

    fun primaryWord(raw: String?): String = parseWords(raw).first()

    fun normalizeText(raw: String): String =
        raw.lowercase().replace(PUNCT, " ").replace(SPACES, " ").trim()

    private fun compact(s: String): String = s.replace(" ", "")

    /**
     * Match a wake word anywhere in the utterance (standby mode). Longest wake word is tried
     * first, and an optional polite particle right after the wake word is removed from the command.
     */
    fun match(rawText: String, wakeWordsRaw: String?): WakeMatch? =
        find(rawText, parseWords(wakeWordsRaw), leadingOnly = false)

    /** Match only when the utterance begins with a wake word (used while already awake). */
    fun matchLeading(rawText: String, wakeWordsRaw: String?): WakeMatch? =
        find(rawText, parseWords(wakeWordsRaw), leadingOnly = true)

    private fun find(rawText: String, words: List<String>, leadingOnly: Boolean): WakeMatch? {
        val text = normalizeText(rawText)
        if (text.isEmpty()) return null
        val ordered = words.sortedByDescending { compact(it).length }
        for (word in ordered) {
            val candidates = ALIASES[compact(word)] ?: listOf(word)
            for (candidate in candidates.sortedByDescending { compact(it).length }) {
                val pattern = patternFor(candidate)
                val match = Regex(pattern).find(text) ?: continue
                if (leadingOnly && match.range.first != 0) continue
                val after = text.substring(match.range.last + 1).trim()
                val command = stripPolite(after)
                return WakeMatch(word = word, command = command, transcript = rawText.trim())
            }
        }
        return null
    }

    private fun patternFor(word: String): String {
        val chars = word.filter { !it.isWhitespace() }
        if (chars.isEmpty()) return "(?!x)x"
        // Allow ASR to insert/remove spaces between syllables ("ไอ โบ" matches "ไอโบ").
        return chars.map { Regex.escape(it.toString()) }.joinToString("\\s*")
    }

    private fun stripPolite(command: String): String {
        var out = command.trim()
        // Remove at most two leading polite/filler particles: "ครับ เปิด..." / "นะครับ เปิด..."
        repeat(2) {
            val m = POLITE_PREFIX.find(out)
            if (m != null && m.value.isNotEmpty()) {
                out = out.substring(m.range.last + 1).trim()
            } else {
                return out
            }
        }
        return out
    }
}
