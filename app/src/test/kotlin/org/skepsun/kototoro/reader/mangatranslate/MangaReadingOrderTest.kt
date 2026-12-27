package org.skepsun.kototoro.reader.mangatranslate

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * r83: the engine is handed the bubbles in the order the page is read, not the
 * order the page is scanned. Manga and webtoons read right to left, top to
 * bottom inside a column, so a two-column page must not hand the right column
 * last, and a side bubble at the right edge must not be read after the middle.
 */
class MangaReadingOrderTest {

    private fun block(
        text: String,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ) = TranslateBlock(
        original = text,
        translated = "",
        left = left,
        top = top,
        right = right,
        bottom = bottom,
    )

    private fun order(vararg blocks: TranslateBlock): List<String> =
        MangaReadingOrder.order(blocks.toList()).map { it.original }

    @Test
    fun `a two column page is read right column first`() {
        val rightTop = block("right top", 0.52f, 0.10f, 0.95f, 0.20f)
        val rightBottom = block("right bottom", 0.52f, 0.24f, 0.95f, 0.34f)
        val leftTop = block("left top", 0.05f, 0.10f, 0.48f, 0.20f)
        val leftBottom = block("left bottom", 0.05f, 0.24f, 0.48f, 0.34f)
        assertEquals(
            listOf("right top", "right bottom", "left top", "left bottom"),
            order(leftTop, rightTop, leftBottom, rightBottom),
        )
    }

    @Test
    fun `a side bubble at the right edge is read first`() {
        val body = block("body", 0.10f, 0.30f, 0.70f, 0.60f)
        val side = block("side", 0.78f, 0.08f, 0.98f, 0.16f)
        assertEquals(listOf("side", "body"), order(body, side))
    }

    @Test
    fun `a bubble over art is read by where it sits, not by where it was scanned`() {
        val art = block("art bubble", 0.40f, 0.55f, 0.62f, 0.66f)
        val left = block("left bubble", 0.05f, 0.20f, 0.30f, 0.30f)
        val right = block("right bubble", 0.72f, 0.20f, 0.95f, 0.30f)
        assertEquals(listOf("right bubble", "art bubble", "left bubble"), order(left, art, right))
    }

    @Test
    fun `a single column webtoon keeps top to bottom`() {
        val first = block("first", 0.10f, 0.05f, 0.90f, 0.15f)
        val second = block("second", 0.12f, 0.20f, 0.88f, 0.30f)
        val third = block("third", 0.10f, 0.35f, 0.90f, 0.45f)
        assertEquals(listOf("first", "second", "third"), order(third, first, second))
    }

    @Test
    fun `a full width narration box splits the page into bands`() {
        val topLeft = block("top left", 0.05f, 0.05f, 0.45f, 0.12f)
        val topRight = block("top right", 0.55f, 0.05f, 0.95f, 0.12f)
        val narration = block("narration", 0.05f, 0.30f, 0.95f, 0.38f)
        val bottom = block("bottom", 0.10f, 0.55f, 0.90f, 0.65f)
        assertEquals(
            listOf("top right", "top left", "narration", "bottom"),
            order(topLeft, narration, bottom, topRight),
        )
    }

    @Test
    fun `the position hint names the third of the page the bubble sits in`() {
        assertEquals("top-right", MangaReadingOrder.positionHint(block("a", 0.70f, 0.05f, 0.95f, 0.15f)))
        assertEquals("bottom-left", MangaReadingOrder.positionHint(block("b", 0.05f, 0.80f, 0.30f, 0.92f)))
        assertEquals("centre", MangaReadingOrder.positionHint(block("c", 0.40f, 0.40f, 0.60f, 0.60f)))
        assertEquals("top", MangaReadingOrder.positionHint(block("d", 0.40f, 0.02f, 0.60f, 0.10f)))
        assertEquals("right", MangaReadingOrder.positionHint(block("e", 0.80f, 0.40f, 0.98f, 0.60f)))
    }
}
