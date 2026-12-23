package org.skepsun.kototoro.reader.mangatranslate

/** One translated bubble. Coordinates are normalised to the page (0..1 on each axis). */
data class TranslateBlock(
    val original: String,
    val translated: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    /** One OCR line's height, normalised to the page height; 0 when unknown. */
    val lineHeight: Float = 0f,
    /** The block's own gap between line boxes, same units; 0 for one line. */
    val lineGap: Float = 0f,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}


/**
 * Whether two stacked text boxes are one bubble, judged in lines.
 *
 * A gap is only meaningful against the lettering that made it: manhwa line
 * spacing leaves 0.5-1.0 line heights between tight glyph boxes, while two
 * separate bubbles keep both bubbles' padding and the space between them in
 * that gap, typically two and a half lines or more. So a normal line gap
 * joins with modest overlap, a larger one only as far as the block's own
 * spacing explains it and only when the boxes really line up, and display
 * lettering never joins dialogue however close it sits. No text test: the
 * old "finished sentence, then a capital" veto fired on every all-caps
 * manhwa bubble that held two sentences.
 *
 * Coordinates may be pixels or page-normalised, as long as both boxes and
 * their line measurements share the space: vertical tests only ever compare
 * vertical quantities, horizontal tests only horizontal ones.
 */
object BubbleGrouping {

    class Box(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val lineHeight: Float,
        val lineGap: Float,
    )

    fun sameBubble(above: Box, below: Box): Boolean {
        val gap = below.top - above.bottom
        val overlap = minOf(above.right, below.right) - maxOf(above.left, below.left)
        val narrower = minOf(above.right - above.left, below.right - below.left)
        val wider = maxOf(above.right - above.left, below.right - below.left)
        if (narrower <= 0f || wider <= 0f || overlap <= 0f) return false
        val overlapRatio = overlap / narrower
        // Centred dialogue lines up by centre, narration by an edge; a short
        // first line passes either way, a neighbouring column passes neither.
        val centreDrift = kotlin.math.abs(
            (above.left + above.right) / 2f - (below.left + below.right) / 2f,
        )
        val aligned = centreDrift <= wider * 0.25f ||
            kotlin.math.abs(above.left - below.left) <= wider * 0.08f ||
            kotlin.math.abs(above.right - below.right) <= wider * 0.08f
        if (above.lineHeight <= 0f || below.lineHeight <= 0f) {
            // No line data (Lens, an old cache): a whole block's height must
            // never be read as a line height, so keep the old tight rule.
            val height = minOf(above.bottom - above.top, below.bottom - below.top)
            return height > 0f && gap >= -height * 0.5f && gap <= height * 0.18f &&
                overlapRatio > 0.6f && aligned
        }
        val line = minOf(above.lineHeight, below.lineHeight)
        // Shouted display lettering beside ordinary dialogue is its own thing.
        if (maxOf(above.lineHeight, below.lineHeight) > line * 2f) return false
        if (gap < -line * 0.5f) return false
        if (gap <= line * 0.95f) return overlapRatio > 0.25f && aligned
        // Past a normal line gap, only this lettering's own spacing can
        // explain the distance, and the boxes must genuinely line up.
        val known = maxOf(above.lineGap, below.lineGap)
        val allowed = minOf(line * 1.6f, maxOf(line * 1.3f, known * 1.6f))
        return gap <= allowed && overlapRatio >= 0.55f && aligned
    }

    /**
     * Groups [items], already in reading order, into bubbles. Every open
     * group is a candidate and the closest one wins: comparing only with the
     * last group meant a neighbouring bubble or a sound effect whose top
     * fell between one bubble's two halves kept those halves apart forever.
     */
    fun <T> group(items: List<T>, boxOf: (T) -> Box): List<List<T>> {
        val groups = ArrayList<MutableList<T>>()
        for (item in items) {
            val box = boxOf(item)
            var best: MutableList<T>? = null
            var bestGap = Float.MAX_VALUE
            for (candidate in groups) {
                val last = boxOf(candidate.last())
                if (!sameBubble(last, box)) continue
                val gap = box.top - last.bottom
                if (gap < bestGap) {
                    bestGap = gap
                    best = candidate
                }
            }
            if (best != null) best.add(item) else groups.add(mutableListOf(item))
        }
        return groups
    }
}
