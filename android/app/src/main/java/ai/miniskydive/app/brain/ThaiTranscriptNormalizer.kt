package ai.miniskydive.app.brain

/**
 * Pure text cleanup for on-device speech recognition output.
 *
 * Typhoon ASR (Thai) writes sara am "ำ" as the decomposed sequence นิคหิต + า
 * (U+0E4D U+0E32) in some outputs. Normalize it back to U+0E33 so Thai commands
 * such as "ทำ" / "จำ" / "นำ" match the parsers in MiniSkydive.
 */
object ThaiTranscriptNormalizer {
    private val decomposedSaraAm = Regex("\u0E4D\\s*\u0E32")
    private val horizontalSpaces = Regex("[ \\t\\u000B\\u000C\\r]+")
    private val lineBreaks = Regex("\\s*\\n+\\s*")

    fun normalize(raw: String): String {
        if (raw.isEmpty()) return ""
        var text = raw.replace("\uFEFF", "").replace("\u200B", "")
        text = decomposedSaraAm.replace(text, "\u0E33")
        text = horizontalSpaces.replace(text, " ")
        text = lineBreaks.replace(text, " ")
        return text.trim()
    }
}
