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
/**
 * r83: the order a page is read in, not the order it is scanned in. Manga and
 * webtoons read right to left, top to bottom inside a column. Sorting by
 * top-then-left handed the engine the right column last on every two-column
 * page, and the prompt asks it to follow the order to work out who speaks.
 */
object MangaReadingOrder {

    /** A block wider than this share of the page is a separator, not a column member. */
    private const val SPANNING_WIDTH = 0.60f

    fun order(blocks: List<TranslateBlock>): List<TranslateBlock> {
        if (blocks.size <= 1) return blocks
        val out = ArrayList<TranslateBlock>(blocks.size)
        band(blocks.sortedWith(compareBy({ it.top }, { it.left })), out)
        return out
    }

    /** Everything above a full-width block is read before it, everything below after it. */
    private fun band(items: List<TranslateBlock>, out: MutableList<TranslateBlock>) {
        if (items.isEmpty()) return
        if (items.size == 1) {
            out.add(items[0])
            return
        }
        val spanning = items.filter { it.width >= SPANNING_WIDTH }.minByOrNull { it.top }
        if (spanning == null) {
            columns(items, out)
            return
        }
        val others = items.filter { it !== spanning }
        val above = others.filter { it.bottom <= spanning.top + 0.01f }
        val below = others.filter { it.top >= spanning.bottom - 0.01f }
        val rest = others.filter { it.bottom > spanning.top + 0.01f && it.top < spanning.bottom - 0.01f }
        band(above, out)
        out.add(spanning)
        if (rest.isNotEmpty()) columns(rest, out)
        band(below, out)
    }

    private fun columns(items: List<TranslateBlock>, out: MutableList<TranslateBlock>) {
        val columns = ArrayList<MutableList<TranslateBlock>>()
        for (block in items.sortedWith(compareBy({ it.left }, { it.top }))) {
            val home = columns.firstOrNull { column -> column.any { sharesColumn(it, block) } }
            if (home != null) home.add(block) else columns.add(mutableListOf(block))
        }
        // Right to left: the rightmost column is the one read first.
        columns.sortByDescending { column -> column.maxOf { it.right } }
        for (column in columns) {
            out.addAll(column.sortedWith(compareBy({ it.top }, { it.left })))
        }
    }

    /** One column: the two boxes sit over each other, not side by side. */
    private fun sharesColumn(a: TranslateBlock, b: TranslateBlock): Boolean {
        val overlap = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val narrower = minOf(a.right - a.left, b.right - b.left)
        return narrower > 0f && overlap >= narrower * 0.5f
    }

    /**
     * Where the bubble sits on the page, for the engine's reading-order hint:
     * top-right, bottom-left, centre. Never part of the text.
     */
    fun positionHint(block: TranslateBlock): String {
        val x = (block.left + block.right) / 2f
        val y = (block.top + block.bottom) / 2f
        val across = when {
            x < 0.34f -> "left"
            x > 0.66f -> "right"
            else -> "centre"
        }
        val down = when {
            y < 0.34f -> "top"
            y > 0.66f -> "bottom"
            else -> "middle"
        }
        return when {
            across == "centre" && down == "middle" -> "centre"
            across == "centre" -> down
            down == "middle" -> across
            else -> "$down-$across"
        }
    }
}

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
     *
     * r89: when [bubbleOf] answers, the detected bubble is the boundary. Two items
     * inside the same detected bubble join on the bubble's own spacing; two items in
     * different bubbles never join, however close their lettering sits; an item
     * inside no bubble (narration, a sound effect) is judged exactly as before.
     * With no detection at all [bubbleOf] is null and this is the old rule untouched.
     */
    fun <T> group(
        items: List<T>,
        boxOf: (T) -> Box,
        bubbleOf: ((T) -> Int)? = null,
    ): List<List<T>> {
        val groups = ArrayList<MutableList<T>>()
        for (item in items) {
            val box = boxOf(item)
            val mine = bubbleOf?.invoke(item) ?: -1
            var best: MutableList<T>? = null
            var bestGap = Float.MAX_VALUE
            for (candidate in groups) {
                val last = boxOf(candidate.last())
                val theirs = bubbleOf?.invoke(candidate.last()) ?: -1
                // r90: a wall only between two different detected bubbles. A block inside
                // a bubble and one outside every bubble (narration, or a line a tight box
                // clips) falls back to the geometry rule instead of being split for ever.
                if (mine >= 0 && theirs >= 0 && theirs != mine) continue
                val joins = if (mine >= 0 && theirs == mine) insideBubble(last, box) else sameBubble(last, box)
                if (!joins) continue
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

    /**
     * Two text boxes inside one detected bubble: the bubble says they are one bubble,
     * so only a jump too big for any lettering splits them, and only a real side-by-side
     * layout keeps them apart.
     */
    private fun insideBubble(above: Box, below: Box): Boolean {
        val gap = below.top - above.bottom
        val overlap = minOf(above.right, below.right) - maxOf(above.left, below.left)
        val narrower = minOf(above.right - above.left, below.right - below.left)
        if (narrower <= 0f || overlap <= 0f) return false
        val line = minOf(above.lineHeight, below.lineHeight).takeIf { it > 0f } ?: 0.02f
        return gap <= line * 3f && overlap / narrower > 0.2f
    }
}
