package org.skepsun.kototoro.reader.translate.domain

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.max

/**
 * r93: the bubble keeps its own colour.
 *
 * The pipeline this page path came from paints every bubble the same fixed white. He said
 * twice that our bubble colours are better, so the paint samples the untouched page instead:
 * the dominant colour under the bubble rect, with the ring around it as the answer when the
 * art has no dominant colour at all.
 */
internal object KotoBubbleFill {

    fun sample(source: Bitmap, rect: Rect): Int = runCatching {
        val left = rect.left.coerceIn(0, source.width - 1)
        val top = rect.top.coerceIn(0, source.height - 1)
        val right = rect.right.coerceIn(left + 1, source.width)
        val bottom = rect.bottom.coerceIn(top + 1, source.height)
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
}
