package org.skepsun.kototoro.reader.mangatranslate

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import kotlin.math.max
import kotlin.math.min

/**
 * Paints the Arabic into the bubbles and hands back a finished page bitmap.
 *
 * Every rectangle arriving here is normalized to the page bitmap (0..1 on both axes), which is the
 * same bitmap this draws on, so the boxes and the text can never be in two different spaces.
 *
 * Two rules keep the page readable. Boxes that overlap or touch are merged into one before anything
 * is drawn, because two boxes over the same spot used to cover each other's text with an opaque
 * patch. And every patch is painted before every line of text, so a patch can never sit on top of a
 * translation. Text is never broken inside a word and never drawn clipped: a layout only counts
 * when every line of it is verified inside its box, a tight box grows into the bubble's own
 * whitespace before the text shrinks below [MIN_TEXT_SIZE], and a block that still cannot be laid
 * out is left as the original rather than drawn cut in half.
 */
object TranslateRenderer {

    /** r93: the plain white a bright bubble is painted, and how solid it is drawn. */
    private const val WHITE_PATCH = 0xFFFFFFFF.toInt()
    private const val PATCH_ALPHA = 242
    private const val BRIGHT_LUMA = 220
    private const val BRIGHT_SHARE = 0.62f

    /** What was painted, so the reader can report it from the device. */
    data class Report(
        val pageWidth: Int,
        val pageHeight: Int,
        val drawn: Int,
        val total: Int,
        val lastLeft: Int,
        val lastTop: Int,
        val lastRight: Int,
        val lastBottom: Int,
        val lastTextSize: Float,
        /** r90: the colour the last block was filled with, so a dark bubble reads from the log. */
        val lastFill: Int = 0,
    )

    private class Group(
        val rect: RectF,
        val patch: RectF,
        val blocks: MutableList<TranslateBlock>,
    ) {
        /**
         * The group's text, in reading order. A block whose text is already in the group is dropped,
         * and a block that merely extends it replaces it, so one bubble can never read twice even
         * when two overlapping boxes carried the same line.
         */
        val text: String
            get() {
                val joined = StringBuilder()
                for (block in blocks.sortedWith(compareBy({ it.top }, { -it.right }))) {
                    val piece = block.translated.trim().replace(Regex("\\s+"), " ")
                    if (piece.isEmpty()) continue
                    val soFar = joined.toString()
                    if (soFar.isNotEmpty()) {
                        val plain = comparable(piece)
                        val seen = comparable(soFar)
                        if (plain.isEmpty()) continue
                        // Containment only dedupes a substantial piece; a short distinct
                        // reply inside a merged group must not be eaten by a longer
                        // line that merely contains those letters.
                        if (plain.length >= 4 && seen.contains(plain)) continue
                        if (seen.length >= 4 && plain.contains(seen)) joined.setLength(0)
                    }
                    if (joined.isNotEmpty()) joined.append(' ')
                    joined.append(piece)
                }
                return joined.toString().trim()
            }
    }

    /** Letters and digits only, so punctuation or diacritics cannot hide the same line twice. */
    private fun comparable(text: String): String = buildString(text.length) {
        for (ch in text.lowercase()) {
            if (ch.isLetterOrDigit()) append(ch)
        }
    }

    private class Placed(
        val layout: StaticLayout,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val pad: Float,
        val size: Float,
        /** The original bubble colour sampled under this group; the patch is filled with it. */
        val fillColor: Int,
    )

    fun render(
        source: Bitmap,
        blocks: List<TranslateBlock>,
        fillBackground: Boolean,
        typeface: Typeface = Typeface.create("sans-serif", Typeface.NORMAL),
        scale: Float = 1f,
        bold: Boolean = false,
    ): Pair<Bitmap, Report> {
        val output = source.copy(Bitmap.Config.ARGB_8888, true) ?: source
        val canvas = Canvas(output)
        val background = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            alpha = 255
        }
        val groups = merge(blocks, output.width, output.height)
        val placed = ArrayList<Pair<Group, Placed>>(groups.size)
        for (group in groups) {
            val pad = max(4f, min(group.rect.width(), group.rect.height()) * 0.06f)
            // The bubble's own colour, read from the untouched page before any patch is drawn:
            // a black bubble stays black instead of getting a white box pasted into it.
            // r93: a bright region is a bubble or a caption panel, and it is painted plain
            // white the way the build he liked did. Anything else keeps the sampled colour,
            // so a black bubble stays black and the colour work is not lost.
            val bright = isBrightRegion(source, group.patch)
            val fillColor = if (bright) WHITE_PATCH else sampleBubbleColor(source, group.patch)
            val item = layoutBlock(
                group.text, group.rect, pad, typeface, scale, fillColor, bold,
                groups.filter { it !== group }.map { it.rect },
                output.width, output.height,
            ) ?: continue
            placed += group to item
        }
        // Every patch first: a patch can then never cover a translation drawn before it.
        // The patch reaches past the text rect and its edge is feathered: a tight
        // rounded rect left the original white lettering showing at the corners
        // and a hard black slab against gradient art (Ahmed's MADNESS page).
        if (fillBackground) {
            for ((group, item) in placed) {
                val reach = item.pad * 1.5f
                val patchLeft = max(0f, group.patch.left - reach)
                val patchTop = max(0f, group.patch.top - reach)
                val patchRight = min(output.width.toFloat(), group.patch.right + reach)
                val patchBottom = min(output.height.toFloat(), group.patch.bottom + reach)
                val radius = min(patchRight - patchLeft, patchBottom - patchTop) * 0.18f
                val feather = max(4f, item.pad * 0.9f)
                background.color = item.fillColor
                background.alpha = if (item.fillColor == WHITE_PATCH) PATCH_ALPHA else 255
                background.maskFilter = BlurMaskFilter(feather, BlurMaskFilter.Blur.NORMAL)
                canvas.drawRoundRect(patchLeft, patchTop, patchRight, patchBottom, radius, radius, background)
                background.maskFilter = null
                val inset = feather * 0.5f
                canvas.drawRoundRect(
                    patchLeft + inset, patchTop + inset,
                    patchRight - inset, patchBottom - inset,
                    radius, radius, background,
                )
            }
        }
        var lastFill = 0
        var lastLeft = 0
        var lastTop = 0
        var lastRight = 0
        var lastBottom = 0
        var lastSize = 0f
        for ((_, item) in placed) {
            val boxHeight = item.bottom - item.top
            val offsetY = item.top + item.pad + max(0f, (boxHeight - 2 * item.pad - item.layout.height) / 2f)
            canvas.save()
            // No clip: the layout was verified line by line to fit this box,
            // and a clip only ever shaved diacritics -- or, when the size
            // search and the drawing disagreed, whole letters.
            canvas.translate(item.left + item.pad, offsetY)
            item.layout.draw(canvas)
            canvas.restore()
            lastLeft = item.left.toInt()
            lastTop = item.top.toInt()
            lastRight = item.right.toInt()
            lastBottom = item.bottom.toInt()
            lastSize = item.size
            lastFill = item.fillColor
        }
        return output to Report(
            pageWidth = output.width,
            pageHeight = output.height,
            drawn = placed.size,
            total = groups.size,
            lastLeft = lastLeft,
            lastTop = lastTop,
            lastRight = lastRight,
            lastBottom = lastBottom,
            lastTextSize = lastSize,
            lastFill = lastFill,
        )
    }

    /**
     * The paint a bubble's text is measured and drawn with. One place, so a size
     * probed here is the size drawn there.
     */
    private fun paintFor(fillColor: Int, typeface: Typeface, bold: Boolean): TextPaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            // White Arabic on a dark bubble, black on a light one.
            color = textColorFor(fillColor)
            // A font that carries Arabic: the platform sans-serif family, shaped by the platform.
            this.typeface = typeface
            isSubpixelText = true
            // r80: synthetic bold, on or off. The platform thickens whatever face is in
            // use, so a font without a bold face (his, and all the bundled ones) still
            // draws bold, and measurement and drawing share this paint. Off, this is
            // r71's paint exactly.
            isFakeBoldText = bold
        }

    /**
     * The size [text] would be drawn at inside [box] on a page of [pageWidth]x[pageHeight],
     * or null when it cannot be laid out there at or above [floor]. This is [layoutBlock]
     * without the drawing, so a page can be asked whether it can hold a bubble before
     * anything is painted on it.
     */
    fun fitSize(
        text: String,
        box: RectF,
        typeface: Typeface,
        scale: Float,
        bold: Boolean,
        fillColor: Int,
        pageWidth: Int,
        pageHeight: Int,
        floor: Float = MIN_TEXT_SIZE,
    ): Float? {
        if (text.isBlank() || box.width() < 8f || box.height() < 8f) return null
        val paint = paintFor(fillColor, typeface, bold)
        val limits = growthLimits(box, emptyList(), pageWidth, pageHeight)
        val comfortable = MIN_TEXT_SIZE * 1.45f * min(scale, 1f)
        var best: Placed? = null
        var largest = box
        for ((growW, growH) in GROWTH_STAGES) {
            val rect = grown(box, limits, growW, growH)
            largest = rect
            val fit = fitIn(text, rect, max(4f, min(rect.width(), rect.height()) * 0.06f),
                paint, scale, fillColor, floor) ?: continue
            val current = best
            if (current == null || fit.size > current.size * 1.08f) best = fit
            if ((best?.size ?: 0f) >= comfortable) return best?.size
        }
        val fallback = best ?: fitIn(
            text, largest, max(4f, min(largest.width(), largest.height()) * 0.06f),
            paint, scale, fillColor, floor,
        )
        return fallback?.size
    }

    /** The container colour under [rect]: what a fragment of a bubble is covered with. */
    fun containerColor(source: Bitmap, rect: RectF): Int = sampleBubbleColor(source, rect)

    /**
     * [source] with [rect] painted over in the container's own colour, feathered like a
     * patch, so a fragment of a bubble that was drawn whole on the other page leaves no
     * lettering behind and no hard edge on the page.
     */
    fun coverFragment(source: Bitmap, rect: RectF, pad: Float): Bitmap {
        val output = source.copy(Bitmap.Config.ARGB_8888, true) ?: source
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = sampleBubbleColor(source, rect)
            alpha = 255
        }
        val reach = max(4f, pad * 1.5f)
        val left = max(0f, rect.left - reach)
        val top = max(0f, rect.top - reach)
        val right = min(output.width.toFloat(), rect.right + reach)
        val bottom = min(output.height.toFloat(), rect.bottom + reach)
        paint.maskFilter = BlurMaskFilter(max(4f, pad * 0.9f), BlurMaskFilter.Blur.NORMAL)
        canvas.drawRect(left, top, right, bottom, paint)
        paint.maskFilter = null
        val inset = reach * 0.35f
        canvas.drawRect(
            left + inset, top + inset, right - inset, bottom - inset, paint,
        )
        return output
    }

    /**
     * Boxes that overlap or touch become one box with their texts joined, so two patches can never
     * be drawn over the same line. Chains are merged until nothing overlaps.
     */
    private fun merge(blocks: List<TranslateBlock>, pageWidth: Int, pageHeight: Int): List<Group> {
        val groups = ArrayList<Group>()
        for (block in blocks) {
            if (block.translated.isBlank()) continue
            val rect = RectF(
                block.left * pageWidth,
                block.top * pageHeight,
                block.right * pageWidth,
                block.bottom * pageHeight,
            )
            if (rect.width() < 12f || rect.height() < 12f) continue
            // r91: the bubble is what gets painted and sampled; the text box only lays
            // the text out. A block with no bubble paints its own box as it always did.
            val patch = if (block.hasBubble) {
                RectF(
                    block.bubbleLeft * pageWidth,
                    block.bubbleTop * pageHeight,
                    block.bubbleRight * pageWidth,
                    block.bubbleBottom * pageHeight,
                )
            } else {
                RectF(rect)
            }
            val touching = ArrayList<Group>()
            for (group in groups) {
                if (RectF.intersects(group.rect, rect)) touching += group
            }
            if (touching.isEmpty()) {
                groups += Group(rect, patch, mutableListOf(block))
            } else {
                val first = touching.first()
                first.rect.union(rect)
                first.patch.union(patch)
                first.blocks += block
                for (other in touching.drop(1)) {
                    first.rect.union(other.rect)
                    first.patch.union(other.patch)
                    first.blocks += other.blocks
                    groups.remove(other)
                }
            }
        }
        var changed = true
        while (changed) {
            changed = false
            outer@ for (i in groups.indices) {
                for (j in i + 1 until groups.size) {
                    if (RectF.intersects(groups[i].rect, groups[j].rect)) {
                        groups[i].rect.union(groups[j].rect)
                        groups[i].blocks += groups[j].blocks
                        groups.removeAt(j)
                        changed = true
                        break@outer
                    }
                }
            }
        }
        return groups
    }

    /**
     * Fits [text] at the largest readable size, and never clipped.
     *
     * [box] is the OCR glyph box, not the bubble: the bubble keeps wide
     * whitespace around it, so a block that only fits tiny, or not at all,
     * grows its box into that whitespace in stages -- centred, clamped to
     * the page, stopped before its neighbours -- and a grown box is kept
     * only when the text really gets bigger. Shrinking below
     * [MIN_TEXT_SIZE] is the last resort, and even that must truly fit;
     * otherwise the original lettering stays. The old second resort was to
     * keep the smallest size and clip it to the box, which is how a small
     * diamond bubble came out cut in half.
     */
    private fun layoutBlock(
        text: String,
        box: RectF,
        pad: Float,
        typeface: Typeface,
        scale: Float,
        fillColor: Int,
        bold: Boolean,
        neighbours: List<RectF>,
        pageWidth: Int,
        pageHeight: Int,
    ): Placed? {
        if (text.isBlank() || box.width() < 8f || box.height() < 8f) return null
        val paint = paintFor(fillColor, typeface, bold)
        val limits = growthLimits(box, neighbours, pageWidth, pageHeight)
        // Comfortable is comfortably above the minimum; a user who asked for
        // small text is not grown past their own setting to reach it.
        val comfortable = MIN_TEXT_SIZE * 1.45f * min(scale, 1f)
        var best: Placed? = null
        var largest = box
        for ((growW, growH) in GROWTH_STAGES) {
            val rect = grown(box, limits, growW, growH)
            largest = rect
            val fit = fitIn(text, rect, pad, paint, scale, fillColor, MIN_TEXT_SIZE) ?: continue
            val current = best
            if (current == null || fit.size > current.size * 1.08f) best = fit
            if ((best?.size ?: 0f) >= comfortable) return best
        }
        return best ?: fitIn(text, largest, pad, paint, scale, fillColor, HARD_MIN_TEXT_SIZE)
    }

    /**
     * The largest size at or above [floor] whose built layout is verified
     * inside [box]: height, and every line's physical left and right. A word
     * wider than the box vetoes a size, because breaking Arabic inside a
     * word is what turns it into dots.
     */
    private fun fitIn(
        text: String,
        box: RectF,
        pad: Float,
        basePaint: TextPaint,
        scale: Float,
        fillColor: Int,
        floor: Float,
    ): Placed? {
        val innerWidth = box.width() - 2 * pad
        val innerHeight = box.height() - 2 * pad
        if (innerWidth < 8f || innerHeight < 8f) return null
        val layoutWidth = innerWidth.toInt().coerceAtLeast(1)
        // The same sizes the old shrink loop tried, largest first; binary search over them
        // instead of walking down one layout at a time.
        val candidates = ArrayList<Float>()
        // Display lettering fills its box: the old absolute 44px cap left Arabic
        // tiny inside a huge title block. The cap now scales with the box; the
        // fit check below still shrinks until the layout truly fits.
        val sizeCap = max(MAX_TEXT_SIZE, box.width() * 0.22f)
        var candidate = min(innerHeight * 0.8f * scale, sizeCap).coerceAtLeast(floor)
        while (candidate > floor) {
            candidates += candidate
            candidate -= max(1f, candidate * 0.06f)
        }
        candidates += floor
        val words = text.split(' ', '\n', '\t').filter { it.isNotEmpty() }
        val layouts = arrayOfNulls<StaticLayout>(candidates.size)
        val probed = BooleanArray(candidates.size)
        val fits = BooleanArray(candidates.size)
        fun probe(index: Int): Boolean {
            if (probed[index]) return fits[index]
            probed[index] = true
            // Every layout owns its paint. StaticLayout keeps the REFERENCE it
            // was built with and draws at whatever size that paint holds later,
            // so probing sizes on one shared paint drew the chosen layout at
            // the last probed size -- usually the larger one that had just
            // failed -- and full-width Arabic lines overflowed both sides of
            // a roomy bubble and were cut at the tight OCR box.
            val paint = TextPaint(basePaint).apply { textSize = candidates[index] }
            if (words.any { paint.measureText(it) > innerWidth }) return false
            val layout = buildLayout(text, paint, layoutWidth)
            layouts[index] = layout
            fits[index] = layout.height <= innerHeight + 0.5f &&
                (0 until layout.lineCount).all { line ->
                    layout.getLineLeft(line) >= -1f &&
                        layout.getLineRight(line) <= layoutWidth + 1f
                }
            return fits[index]
        }
        var low = 0
        var high = candidates.lastIndex
        var answer = -1
        while (low <= high) {
            val mid = (low + high) / 2
            if (probe(mid)) {
                answer = mid
                high = mid - 1
            } else {
                low = mid + 1
            }
        }
        if (answer < 0) return null
        return place(layouts[answer]!!, box, pad, candidates[answer], fillColor)
    }

    /**
     * How far [box] may grow: the page, and never into a neighbour. A
     * neighbour only fences the side it sits on, at the middle of the space
     * between them -- the neighbour may be growing too -- and only when it
     * is really in the way, not merely somewhere on the page.
     */
    private fun growthLimits(
        box: RectF,
        neighbours: List<RectF>,
        pageWidth: Int,
        pageHeight: Int,
    ): RectF {
        var left = 0f
        var top = 0f
        var right = pageWidth.toFloat()
        var bottom = pageHeight.toFloat()
        for (other in neighbours) {
            val vertical = min(box.bottom, other.bottom) - max(box.top, other.top)
            val horizontal = min(box.right, other.right) - max(box.left, other.left)
            if (vertical > -box.height() * 0.45f) {
                if (other.right <= box.left) left = max(left, (other.right + box.left) / 2f)
                if (other.left >= box.right) right = min(right, (other.left + box.right) / 2f)
            }
            if (horizontal > -box.width() * 0.3f) {
                if (other.bottom <= box.top) top = max(top, (other.bottom + box.top) / 2f)
                if (other.top >= box.bottom) bottom = min(bottom, (other.top + box.bottom) / 2f)
            }
        }
        // The box itself is always inside its own limits, however close a
        // neighbour sits.
        return RectF(
            min(left, box.left), min(top, box.top),
            max(right, box.right), max(bottom, box.bottom),
        )
    }

    /** [box] grown by the given fractions, centred, shifted back inside [limits]. */
    private fun grown(box: RectF, limits: RectF, growW: Float, growH: Float): RectF {
        if (growW <= 0f && growH <= 0f) return RectF(box)
        val width = min(box.width() * (1f + growW), limits.width())
        val height = min(box.height() * (1f + growH), limits.height())
        val left = (box.centerX() - width / 2f)
            .coerceIn(limits.left, max(limits.left, limits.right - width))
        val top = (box.centerY() - height / 2f)
            .coerceIn(limits.top, max(limits.top, limits.bottom - height))
        return RectF(left, top, left + width, top + height)
    }

    private fun place(layout: StaticLayout, box: RectF, pad: Float, size: Float, fillColor: Int): Placed = Placed(
        layout = layout,
        left = box.left,
        top = box.top,
        right = box.right,
        bottom = box.bottom,
        pad = pad,
        size = size,
        fillColor = fillColor,
    )

    /**
     * The colour of the bubble a block sits in, read from the untouched page.
     * Interior pixels vote once and a ring just outside the text rect votes
     * three times: the ring is bubble, never lettering, so heavy white display
     * text inside a teal bubble can no longer outvote the bubble itself (the
     * r45 sampler read only the tight rect and painted that bubble white).
     * Buckets are coarse (3 bits per channel) so a gradient bubble settles on
     * one shade instead of splitting its vote. Anything unreadable falls back
     * to the old white patch.
     */
    private fun sampleBubbleColor(source: Bitmap, rect: RectF): Int = runCatching {
        val left = rect.left.toInt().coerceIn(0, source.width - 1)
        val top = rect.top.toInt().coerceIn(0, source.height - 1)
        val right = rect.right.toInt().coerceIn(left + 1, source.width)
        val bottom = rect.bottom.toInt().coerceIn(top + 1, source.height)
        val marginX = max(6, (right - left) * 12 / 100)
        val marginY = max(6, (bottom - top) * 12 / 100)
        val outerLeft = (left - marginX).coerceAtLeast(0)
        val outerTop = (top - marginY).coerceAtLeast(0)
        val outerRight = (right + marginX).coerceAtMost(source.width)
        val outerBottom = (bottom + marginY).coerceAtMost(source.height)
        val stepX = max(1, (outerRight - outerLeft) / 56)
        val stepY = max(1, (outerBottom - outerTop) / 56)
        // bucket -> [weighted count, red sum, green sum, blue sum]
        val buckets = HashMap<Int, LongArray>()
        var ringCount = 0L
        var ringRed = 0L
        var ringGreen = 0L
        var ringBlue = 0L
        var y = outerTop
        while (y < outerBottom) {
            var x = outerLeft
            while (x < outerRight) {
                val inside = x in left until right && y in top until bottom
                val weight = if (inside) 1L else 3L
                val pixel = source.getPixel(x, y)
                if (Color.alpha(pixel) >= 128) {
                    val red = Color.red(pixel)
                    val green = Color.green(pixel)
                    val blue = Color.blue(pixel)
                    val key = ((red shr 5) shl 6) or ((green shr 5) shl 3) or (blue shr 5)
                    if (!inside && red + green + blue < 600) {
                        ringCount++
                        ringRed += red
                        ringGreen += green
                        ringBlue += blue
                    }
                    val bucket = buckets.getOrPut(key) { LongArray(4) }
                    bucket[0] += weight
                    bucket[1] += red * weight
                    bucket[2] += green * weight
                    bucket[3] += blue * weight
                }
                x += stepX
            }
            y += stepY
        }
        val dominant = buckets.values.maxByOrNull { it[0] } ?: return@runCatching Color.WHITE
        val totalVotes = buckets.values.sumOf { it[0] }
        // No colour dominates: this is artwork or a gradient, not a solid bubble.
        // A dominant-bucket patch came out pure black on red art; the ring's own
        // average (bright lettering excluded) matches the surroundings instead.
        if (dominant[0] * 100 < totalVotes * 35 && ringCount > 0) {
            return@runCatching Color.rgb(
                (ringRed / ringCount).toInt(),
                (ringGreen / ringCount).toInt(),
                (ringBlue / ringCount).toInt(),
            )
        }
        val count = dominant[0].toInt()
        Color.rgb(
            (dominant[1] / count).toInt(),
            (dominant[2] / count).toInt(),
            (dominant[3] / count).toInt(),
        )
    }.getOrDefault(Color.WHITE)

    /**
     * r93: whether a region is a light panel - a white bubble or a caption box - by the same
     * test the build he liked used: a sample of the box, and at least 62% of it bright.
     */
    private fun isBrightRegion(source: Bitmap, rect: RectF): Boolean = runCatching {
        val left = rect.left.toInt().coerceIn(0, source.width - 1)
        val top = rect.top.toInt().coerceIn(0, source.height - 1)
        val right = rect.right.toInt().coerceIn(left + 1, source.width)
        val bottom = rect.bottom.toInt().coerceIn(top + 1, source.height)
        val stepX = max(1, (right - left) / 10)
        val stepY = max(1, (bottom - top) / 10)
        var total = 0
        var bright = 0
        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                val pixel = source.getPixel(x, y)
                val lum = (Color.red(pixel) * 299 + Color.green(pixel) * 587 + Color.blue(pixel) * 114) / 1000
                total++
                if (lum >= BRIGHT_LUMA) bright++
                x += stepX
            }
            y += stepY
        }
        total > 0 && bright.toFloat() / total >= BRIGHT_SHARE
    }.getOrDefault(false)

    /** Black or white text, whichever contrasts more with [fillColor]. */
    private fun textColorFor(fillColor: Int): Int {
        fun linear(channel: Int): Double {
            val srgb = channel / 255.0
            return if (srgb <= 0.03928) srgb / 12.92 else Math.pow((srgb + 0.055) / 1.055, 2.4)
        }
        val luminance = 0.2126 * linear(Color.red(fillColor)) +
            0.7152 * linear(Color.green(fillColor)) +
            0.0722 * linear(Color.blue(fillColor))
        // 0.179 is where black and white text contrast equally; above it black wins.
        return if (luminance > 0.179) Color.BLACK else Color.WHITE
    }

    private fun buildLayout(text: String, paint: TextPaint, width: Int): StaticLayout {
        val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setTextDirection(TextDirectionHeuristics.RTL)
            .setIncludePad(false)
            // Room for the diacritics above and below the letters.
            .setLineSpacing(0f, 1.12f)
        builder.setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
        builder.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
        return builder.build()
    }

    /** The size range: below the minimum Arabic turns into dots, above the maximum it looks shouted. */
    private const val MIN_TEXT_SIZE = 12f

    /** Below the minimum, in the largest box the neighbours allow, before giving up. */
    private const val HARD_MIN_TEXT_SIZE = 7f
    private const val MAX_TEXT_SIZE = 44f

    /** Box growth, width and height fractions: the bubble's whitespace, in stages. */
    private val GROWTH_STAGES = listOf(
        0f to 0f, 0.14f to 0.22f, 0.28f to 0.45f, 0.45f to 0.7f,
    )
}
