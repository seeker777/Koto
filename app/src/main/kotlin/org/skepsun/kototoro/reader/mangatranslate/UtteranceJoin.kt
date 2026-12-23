package org.skepsun.kototoro.reader.mangatranslate

import java.text.Normalizer

/**
 * Two bubbles that carry one utterance are translated as one sentence.
 *
 * r64 sends one bubble per request so bubbles cannot bleed into each other,
 * which also means a sentence the artist split across two adjacent bubbles is
 * translated twice, each half as a sentence of its own. This joins exactly the
 * pairs that read as one utterance, sends them as one text, and splits the
 * answer back across the same bubbles.
 *
 * The join is deliberately narrow. Both boxes must be short (one or two lines,
 * never a narration box), they must share a line of sight, nothing may sit
 * between them, and the earlier bubble (the right one, in reading order) must
 * not end a sentence. Two unrelated bubbles almost always end their sentence,
 * so they stay apart.
 */
object UtteranceJoin {

    /** A run of bubbles that is one utterance: [members] index the page's blocks. */
    class Run(val members: List<Int>, val text: String)

    private const val MAX_LINES = 2.6f
    private const val MIN_BAND_OVERLAP = 0.6f
    private const val MAX_JOINED_CHARS = 320

    /** A sentence that has ended. A tilde does not end one: it invites the next bubble. */
    private val TERMINAL = charArrayOf('.', '!', '?', '\u061F', '\u2026', '\u3002', '\uFF01', '\uFF1F')

    /** Where an answer may be cut when it is split back across the bubbles. */
    private val CUTS = charArrayOf('.', '!', '?', '\u061F', '\u2026', '\u060C', '\u3002', '\uFF01', '\uFF1F', '\uFE50')

    fun runs(blocks: List<TranslateBlock>): List<Run> {
        if (blocks.size < 2) return emptyList()
        // Reading order right to left, then top to bottom.
        val order = blocks.indices.sortedWith(
            compareByDescending<Int> { blocks[it].right }.thenBy { blocks[it].top },
        )
        val used = BooleanArray(blocks.size)
        val found = ArrayList<Run>()
        for (slot in order.indices) {
            val start = order[slot]
            if (used[start]) continue
            val chain = ArrayList<Int>()
            chain.add(start)
            var current = start
            while (true) {
                val next = order.drop(slot + 1).firstOrNull { candidate ->
                    !used[candidate] &&
                        oneUtterance(blocks, blocks[current], blocks[candidate], chain) &&
                        !endsSentence(blocks[current].original)
                } ?: break
                chain.add(next)
                used[next] = true
                current = next
            }
            if (chain.size < 2) {
                used[start] = false
                continue
            }
            val text = chain.joinToString(" ") { blocks[it].original.trim() }.trim()
            if (text.length > MAX_JOINED_CHARS) {
                for (member in chain) used[member] = false
                continue
            }
            for (member in chain) used[member] = true
            found.add(Run(chain, text))
        }
        return found
    }

    /** True when [left] sits after [right] on the same line of sight, as one utterance would. */
    private fun oneUtterance(
        blocks: List<TranslateBlock>,
        right: TranslateBlock,
        left: TranslateBlock,
        chain: List<Int>,
    ): Boolean {
        if (right.height <= 0f || left.height <= 0f) return false
        if (lines(right) > MAX_LINES || lines(left) > MAX_LINES) return false
        if (left.right > right.left + 1e-4f) return false
        val overlap = minOf(right.bottom, left.bottom) - maxOf(right.top, left.top)
        if (overlap <= 0f) return false
        if (overlap / minOf(right.height, left.height) < MIN_BAND_OVERLAP) return false
        // Nothing may sit between the two: a third bubble in the gap means these
        // two are not neighbours.
        val between = blocks.indices.any { index ->
            if (index in chain || blocks[index] === left || blocks[index] === right) return@any false
            val other = blocks[index]
            val inGap = other.right > left.right + 1e-4f && other.left < right.left - 1e-4f
            val shared = minOf(right.bottom, other.bottom) - maxOf(right.top, other.top)
            inGap && shared > 0f
        }
        return !between
    }

    private fun lines(block: TranslateBlock): Float =
        if (block.lineHeight > 0f) block.height / block.lineHeight else 1f

    private fun endsSentence(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        return trimmed.last() in TERMINAL
    }

    /**
     * Splits one answer back across the bubbles it came from, in reading order,
     * by the share of the source each bubble carried, and only ever at a
     * sentence or clause boundary near that share.
     */
    fun split(answer: String, sources: List<String>): List<String> {
        if (sources.size < 2) return listOf(answer)
        var rest = answer.trim()
        val parts = ArrayList<String>(sources.size)
        var remaining = sources.sumOf { it.trim().length }.coerceAtLeast(1)
        for ((index, source) in sources.withIndex()) {
            val share = source.trim().length.coerceAtLeast(1)
            if (index == sources.lastIndex || rest.isEmpty()) {
                parts.add(rest.trim())
                rest = ""
                continue
            }
            val target = (rest.length.toLong() * share / remaining.coerceAtLeast(1)).toInt()
            val cut = cutNear(rest, target)
            parts.add(rest.substring(0, cut).trim())
            rest = rest.substring(cut).trim()
            remaining -= share
        }
        while (parts.size < sources.size) parts.add("")
        return parts
    }

    private fun cutNear(text: String, target: Int): Int {
        if (text.length < 2) return text.length
        val wanted = target.coerceIn(1, text.length - 1)
        val window = maxOf(4, text.length / 4)
        var best = -1
        var bestDistance = Int.MAX_VALUE
        for (index in 0 until text.length) {
            val ch = text[index]
            val isCut = ch in CUTS || ch == ' '
            if (!isCut) continue
            val distance = kotlin.math.abs(index + 1 - wanted)
            if (distance < bestDistance && distance <= window) {
                best = index + 1
                bestDistance = distance
            }
        }
        if (best <= 0) return wanted
        return best.coerceIn(1, text.length - 1)
    }

    /** An answer that is still not Arabic: Hangul or CJK left in a translation. */
    fun isForeignAnswer(source: String, answer: String): Boolean {
        if (answer.isBlank()) return false
        if (answer.trim() == source.trim()) return true
        return answer.any { ch ->
            ch in '\uAC00'..'\uD7A3' ||   // Hangul syllables
                ch in '\u1100'..'\u11FF' || // Hangul jamo
                ch in '\u3130'..'\u318F' || // Hangul compatibility jamo
                ch in '\u4E00'..'\u9FFF'    // CJK ideographs
        }
    }

    /** Arabic presentation forms back to the letters that carry the same word. */
    fun normalizeArabic(text: String): String {
        if (text.isEmpty()) return text
        val hasForms = text.any { it in '\uFB50'..'\uFDFF' || it in '\uFE70'..'\uFEFF' }
        if (!hasForms) return text
        return runCatching { Normalizer.normalize(text, Normalizer.Form.NFKC) }.getOrDefault(text)
    }
}
