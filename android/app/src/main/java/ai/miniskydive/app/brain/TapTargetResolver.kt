package ai.miniskydive.app.brain

import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Accessibility bounds of one on-screen element, in physical screen pixels.
 * Pure data type so tap resolution can be unit-tested without Android.
 */
data class TapNode(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val label: String = "",
    val clickable: Boolean = true,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val area: Long get() = width.toLong().coerceAtLeast(0) * height.toLong().coerceAtLeast(0)
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f

    fun contains(x: Float, y: Float): Boolean = x >= left && x <= right && y >= top && y <= bottom

    /** Distance from (x, y) to the closest point of this rectangle (0 when inside). */
    fun distanceTo(x: Float, y: Float): Float {
        val dx = when {
            x < left -> left - x
            x > right -> x - right
            else -> 0f
        }
        val dy = when {
            y < top -> top - y
            y > bottom -> y - bottom
            else -> 0f
        }
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }
}

/**
 * Snaps imprecise model-generated click coordinates to real accessibility buttons/labels and resolves
 * `click_text "label"` targets. Works entirely on physical-screen tap nodes collected by the
 * AccessibilityService, so both the Accessibility and Shizuku executors can use the refined tap.
 */
object TapTargetResolver {
    private const val MAX_HUGE_AREA_FRACTION = 0.45f
    private const val MAX_SNAP_CLICKABLE_AREA_FRACTION = 0.22f

    private val LIKE_ALIASES = setOf(
        "like", "likes", "liked", "like button",
        "ถูกใจ", "ไลก์", "กดไลค์", "หัวใจ", "heart",
    )

    private fun normalize(raw: String): String {
        return raw.lowercase(Locale.ROOT)
            .replace(Regex("[\\p{P}\\p{S}]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun canonical(norm: String): String {
        return if (norm in LIKE_ALIASES) "like" else norm
    }

    private fun tokens(norm: String): List<String> {
        if (norm.isBlank()) return emptyList()
        return norm.split(' ').filter { it.isNotEmpty() }
    }

    private fun valid(node: TapNode, screenW: Int, screenH: Int): Boolean {
        if (screenW <= 0 || screenH <= 0) return false
        if (node.width <= 0 || node.height <= 0) return false
        if (node.right <= 0 || node.bottom <= 0 || node.left >= screenW || node.top >= screenH) return false
        val screenArea = screenW.toLong() * screenH.toLong()
        return node.area <= (screenArea * MAX_HUGE_AREA_FRACTION).toLong()
    }

    private fun containsBoundary(text: String, query: String): Boolean {
        if (query.isEmpty()) return false
        var idx = text.indexOf(query)
        while (idx >= 0) {
            val before = if (idx == 0) null else text[idx - 1]
            val afterIdx = idx + query.length
            val after = if (afterIdx >= text.length) null else text[afterIdx]
            val latinQuery = query.any { it in 'a'..'z' }
            val beforeOk = !latinQuery || before == null || before !in 'a'..'z'
            val afterOk = !latinQuery || after == null || after !in 'a'..'z'
            if (beforeOk && afterOk) return true
            idx = text.indexOf(query, idx + 1)
        }
        return false
    }

    /** Returns a match score (0 = no match), higher is better. */
    private fun matchScore(queryNorm: String, candidateNorm: String): Int {
        if (queryNorm.isEmpty() || candidateNorm.isEmpty()) return 0
        val qCanon = canonical(queryNorm)
        val cCanon = canonical(candidateNorm)
        if (queryNorm == candidateNorm || qCanon == cCanon) return 1000
        if (candidateNorm.startsWith("$queryNorm ") || candidateNorm.startsWith("$qCanon ")) return 900
        if (queryNorm.startsWith("$candidateNorm ")) return 880
        val qTokens = tokens(queryNorm)
        val cTokens = tokens(candidateNorm)
        if (qTokens.isNotEmpty() && qTokens.all { it in cTokens || canonical(it) in cTokens.map(::canonical) }) {
            return 800
        }
        if (qCanon.length >= 2 && containsBoundary(candidateNorm, queryNorm)) return 700
        if (qCanon != queryNorm && qCanon.length >= 2 && containsBoundary(candidateNorm, qCanon)) return 700
        return 0
    }

    /**
     * Snap a physical-pixel tap to the most likely intended control.
     * - inside small clickable nodes: smallest clickable node wins
     * - else inside labeled nodes: smallest labeled node wins
     * - else nearest small clickable / labeled node within a tight radius
     */
    fun snapPoint(
        px: Float,
        py: Float,
        nodes: List<TapNode>,
        screenW: Int,
        screenH: Int,
    ): Pair<Float, Float>? {
        if (nodes.isEmpty() || screenW <= 0 || screenH <= 0) return null
        val screenArea = screenW.toLong() * screenH.toLong()
        val maxClickArea = (screenArea * MAX_SNAP_CLICKABLE_AREA_FRACTION).toLong()
        val candidates = nodes.filter { valid(it, screenW, screenH) }
        if (candidates.isEmpty()) return null

        val clickableContaining = candidates.filter {
            it.clickable && it.contains(px, py) && it.area <= maxClickArea
        }.minByOrNull { it.area }
        val labeledContaining = candidates.filter {
            it.label.isNotBlank() && it.contains(px, py)
        }.minByOrNull { it.area }
        val containing = listOfNotNull(clickableContaining, labeledContaining)
            .sortedWith(compareBy<TapNode> { it.area }.thenBy { if (it.clickable) 0 else 1 })
            .firstOrNull()
        if (containing != null) {
            return containing.centerX to containing.centerY
        }

        val radius = max(48f, min(screenW, screenH) * 0.055f)
        val nearClickable = candidates.filter {
            it.clickable && it.area <= maxClickArea && it.distanceTo(px, py) <= radius
        }
        val nearLabeled = candidates.filter {
            it.label.isNotBlank() && it.distanceTo(px, py) <= radius
        }
        val nearest = (nearClickable + nearLabeled)
            .sortedWith(compareBy<TapNode> { it.distanceTo(px, py) }
                .thenBy { if (it.clickable) 0 else 1 }
                .thenBy { it.area })
            .firstOrNull()
        if (nearest != null) {
            return nearest.centerX to nearest.centerY
        }
        return null
    }

    /**
     * Find an on-screen control by its visible label / content description (supports LIKE synonyms
     * such as "Like", "ถูกใจ", "กดไลค์"). Optional hint coordinates pick the nearest matching node,
     * e.g. the correct "Like" button when several feed posts are visible.
     */
    fun findLabel(
        label: String,
        hintX: Float?,
        hintY: Float?,
        nodes: List<TapNode>,
        screenW: Int,
        screenH: Int,
    ): Pair<Float, Float>? {
        val query = normalize(label)
        if (query.isEmpty() || nodes.isEmpty() || screenW <= 0 || screenH <= 0) return null
        val hasHint = hintX != null && hintY != null
        val scored = ArrayList<Pair<TapNode, Int>>()
        for (node in nodes) {
            if (!valid(node, screenW, screenH)) continue
            val norm = normalize(node.label)
            if (norm.isEmpty()) continue
            val score = matchScore(query, norm)
            if (score > 0) scored.add(node to score)
        }
        if (scored.isEmpty()) return null
        val best = scored.sortedWith(
            compareByDescending<Pair<TapNode, Int>> { it.second + if (it.first.clickable) 5 else 0 }
                .thenBy {
                    if (hasHint) it.first.distanceTo(hintX!!, hintY!!) else 0f
                }
                .thenBy { it.first.area }
                .thenBy { if (it.first.clickable) 0 else 1 }
                .thenBy { it.first.top }
                .thenBy { it.first.left }
        ).first().first
        return best.centerX to best.centerY
    }
}
