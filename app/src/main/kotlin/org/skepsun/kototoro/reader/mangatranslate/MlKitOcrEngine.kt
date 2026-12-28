package org.skepsun.kototoro.reader.mangatranslate

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * On-device text detection with ML Kit. The page image never leaves the phone; only the text that
 * comes out of here goes to the translation endpoint.
 *
 * One ML Kit text block is usually one bubble: its lines are joined into a single string, so a
 * narration box whose lines are spaced far apart is translated as one sentence and drawn in one
 * box. A bubble ML Kit itself split -- most often its first line handed back alone -- is rejoined
 * by [BubbleGrouping], which judges the gap in lines against the lettering's own spacing.
 */
class MlKitOcrEngine : OcrEngine {

    override val id: String = "mlkit"

    /**
     * One recogniser works on one page at a time, so tiles from the same page (and pages from the
     * same chapter) would queue behind a single client. Two clients behind one gate keep the CPU
     * busy without letting the queue run away with the phone.
     */
    private val gate = PriorityGate(OCR_CONCURRENCY)
    private val clients = ArrayDeque<TextRecognizer>()
    private val clientsLock = Any()

    private val koreanClients = ArrayDeque<TextRecognizer>()

    private fun obtain(language: String): TextRecognizer {
        val pool = if (language == "ko") koreanClients else clients
        return synchronized(clientsLock) { pool.removeFirstOrNull() }
            ?: if (language == "ko") {
                TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            } else {
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            }
    }

    private fun give(recognizer: TextRecognizer, language: String) {
        val pool = if (language == "ko") koreanClients else clients
        synchronized(clientsLock) {
            if (pool.size < OCR_CONCURRENCY) {
                pool.addLast(recognizer)
                return
            }
        }
        runCatching { recognizer.close() }
    }

    override suspend fun read(
        bitmap: Bitmap,
        language: String,
        priority: Boolean,
    ): List<TranslateBlock> {
        gate.acquire(priority)
        try {
            return readWith(obtain(language), bitmap, language)
        } finally {
            gate.release()
        }
    }

    private suspend fun readWith(recognizer: TextRecognizer, bitmap: Bitmap, language: String): List<TranslateBlock> =
        withContext(Dispatchers.IO) {
            try {
                readBlocksWithRetry(recognizer, bitmap, language)
            } finally {
                give(recognizer, language)
            }
        }

    private suspend fun readBlocks(
        recognizer: TextRecognizer,
        bitmap: Bitmap,
        language: String,
        refine: Boolean,
    ): List<TranslateBlock> = withContext(Dispatchers.IO) {
            val image = InputImage.fromBitmap(bitmap, 0)
            val result = Tasks.await(recognizer.process(image), 60, TimeUnit.SECONDS)
            val width = bitmap.width.toFloat()
            val height = bitmap.height.toFloat()
            if (width <= 0f || height <= 0f) return@withContext emptyList()

            var lineCount = 0
            val blockLines = ArrayList<List<RawLine>>()
            for (block in result.textBlocks) {
                val lines = ArrayList<RawLine>()
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    val text = line.text.trim()
                    if (!keepOcrLine(text, box.bottom - box.top, block.lines.size)) continue
                    lines.add(RawLine(text, Rect(box), line.confidence))
                    lineCount++
                }
                if (lines.isNotEmpty()) blockLines.add(lines)
            }
            // Only a line's text can change in here, never its box, so the
            // areas below have exactly the geometry the baseline read gave.
            if (refine) refineLines(recognizer, bitmap, language, blockLines.flatten())
            val areas = ArrayList<Area>()
            for (lines in blockLines) {
                areas.add(
                    Area(
                        text = lines.joinToString(" ") { it.text },
                        left = lines.minOf { it.box.left }.toFloat(),
                        top = lines.minOf { it.box.top }.toFloat(),
                        right = lines.maxOf { it.box.right }.toFloat(),
                        bottom = lines.maxOf { it.box.bottom }.toFloat(),
                        lineHeight = lines.maxOf { it.box.bottom - it.box.top }
                            .toFloat().coerceAtLeast(1f),
                        lineGap = lineGapOf(lines),
                    ),
                )
            }
            if (areas.isEmpty()) return@withContext emptyList()
            areas.sortWith(compareBy({ it.top }, { it.left }))

            // ML Kit often hands back a bubble's first line as its own
            // block; BubbleGrouping rejoins it on line geometry, with every
            // open group a candidate, not just the one before it.
            // r89: one tile on its own has no page-level bubble boxes, so this stays
            // the geometry rule: the named argument keeps the lambda off bubbleOf.
            val paragraphs = BubbleGrouping.group(
                items = areas,
                boxOf = { area ->
                    BubbleGrouping.Box(
                        area.left, area.top, area.right, area.bottom,
                        area.lineHeight, area.lineGap,
                    )
                },
            )

            val blocks = paragraphs.mapNotNull { paragraph ->
                val left = paragraph.minOf { it.left }
                val top = paragraph.minOf { it.top }
                val right = paragraph.maxOf { it.right }
                val bottom = paragraph.maxOf { it.bottom }
                if (right - left < 4f || bottom - top < 4f) return@mapNotNull null
                TranslateBlock(
                    original = paragraph.joinToString(" ") { it.text }.replace(Regex("\\s+"), " ").trim(),
                    translated = "",
                    left = (left / width).coerceIn(0f, 1f),
                    top = (top / height).coerceIn(0f, 1f),
                    right = (right / width).coerceIn(0f, 1f),
                    bottom = (bottom / height).coerceIn(0f, 1f),
                    // The lettering's own measurements travel with the block,
                    // so the page layer can judge a tile seam in lines too.
                    lineHeight = paragraph.minOf { it.lineHeight } / height,
                    lineGap = paragraph.maxOf { it.lineGap } / height,
                )
            }
            TranslateStore.record("ocr lines=$lineCount blocks=${blocks.size}")
            blocks
        }

    /**
     * White display lettering on dark art is where ML Kit mangles words
     * ("HUMAN HEARTS" -> "UIIMAN UCDTC"). When a read scores garbled, the tile
     * is read once more inverted — white-on-dark becomes black-on-light, the
     * case the recogniser is best at — and the better read wins. Clean tiles
     * never pay for the second pass.
     */
    private suspend fun readBlocksWithRetry(
        recognizer: TextRecognizer,
        bitmap: Bitmap,
        language: String,
    ): List<TranslateBlock> {
        // Baseline read, with doubtful lines re-read from preprocessed crops.
        val first = readBlocks(recognizer, bitmap, language, refine = true)
        // r69: an empty tile is retried too -- white lettering on dark art
        // can read as nothing the first time -- and a winning retry can
        // never carry fewer bubbles than the baseline (chooseRetryRead).
        if (first.isNotEmpty() && !TranslateTextCleanup.needsOcrRetry(first)) return first
        val inverted = invert(bitmap) ?: return first
        try {
            val second = readBlocks(recognizer, inverted, language, refine = false)
            return TranslateTextCleanup.chooseRetryRead(first, second, language, "inverted")
        } finally {
            inverted.recycle()
        }
    }

    /**
     * r69: whether an OCR line is kept. Two characters or more as before;
     * one character only when it is a Hangul syllable, when its block has
     * other lines (it is part of that bubble), or when its letter/digit
     * box is at least 14px tall. Punctuation-only is still dropped.
     */
    private fun keepOcrLine(text: String, boxHeight: Int, blockLines: Int): Boolean {
        if (text.none { it.isLetterOrDigit() }) return false
        if (text.length >= 2) return true
        return text[0] in '\uAC00'..'\uD7A3' || blockLines > 1 || boxHeight >= 14
    }

    /** One baseline line: its box is fixed, only [text] may be replaced. */
    private class RawLine(var text: String, val box: Rect, val confidence: Float)

    /** A preprocessed crop and where the original line sits inside it. */
    private class Crop(val bitmap: Bitmap, val expected: Rect)

    /**
     * Re-reads the doubtful lines of a tile from preprocessed crops, worst
     * first. The baseline read is the default for every line: a crop only
     * wins through [acceptCrop], so clean dialogue cannot be traded for a
     * prettier-looking mistake. Capped in count and in time, because a
     * chapter is dozens of tiles and OCR speed is Ahmed's second rule.
     */
    private suspend fun refineLines(
        recognizer: TextRecognizer,
        bitmap: Bitmap,
        language: String,
        lines: List<RawLine>,
    ) {
        val doubtful = lines.mapNotNull { line ->
            refinePriority(line, language)?.let { it to line }
        }.sortedBy { it.first }.take(MAX_CROP_RETRIES)
        if (doubtful.isEmpty()) return
        val deadline = System.currentTimeMillis() + REFINE_BUDGET_MS
        var attempted = 0
        var replaced = 0
        for ((_, line) in doubtful) {
            currentCoroutineContext().ensureActive()
            if (System.currentTimeMillis() > deadline) break
            val crop = preprocessCrop(bitmap, line.box) ?: continue
            attempted++
            try {
                val (candidate, confidence) = readCrop(recognizer, crop) ?: continue
                if (!acceptCrop(language, line.text, line.confidence, candidate, confidence)) {
                    continue
                }
                // A bigger image sometimes loses the final "!" the baseline
                // had; punctuation is meaning, keep the baseline's.
                val tail = line.text.takeLastWhile { it in ".!?…" }
                line.text = if (tail.isNotEmpty() &&
                    candidate.lastOrNull()?.let { it in ".!?…" } != true
                ) {
                    candidate + tail
                } else {
                    candidate
                }
                replaced++
            } finally {
                crop.bitmap.recycle()
            }
        }
        if (attempted > 0) {
            TranslateStore.record("ocr crop retries=$attempted replaced=$replaced")
        }
    }

    /**
     * How doubtful a baseline line is, lower = worse, or null when it is not
     * worth a second read. English garble is judged by the existing
     * dictionary scorer ("THEDEMON KNG" scores near zero, dialogue 1.0),
     * Korean by Hangul syllables; both also trip on low ML Kit confidence
     * and on small text that was not already read confidently, which is
     * where a wrong-but-real word (shut read as shout) hides. Confidence 0
     * means this Play services build does not report it: unknown, not low.
     */
    private fun refinePriority(line: RawLine, language: String): Double? {
        if (line.text.count { it.isLetter() } < 3) return null
        val confidence = line.confidence
        val lowConfidence = confidence > 0f && confidence < 0.86f
        val small = line.box.bottom - line.box.top <= 30 &&
            (confidence <= 0f || confidence < 0.93f)
        val score = if (language == "ko") {
            val ratio = hangulRatio(line.text)
            val jamo = line.text.any { it in '\u1100'..'\u11FF' || it in '\u3131'..'\u318F' }
            if (ratio >= 0.6 && !jamo && !lowConfidence && !small) return null
            ratio
        } else {
            val quality = TranslateTextCleanup.quality(line.text)
            if (quality >= 0.85 && !lowConfidence && !small) return null
            quality
        }
        return score + if (confidence > 0f) confidence * 0.25 else 0.2
    }

    private fun hangulRatio(text: String): Double {
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return 0.0
        return letters.count { it in '\uAC00'..'\uD7A3' }.toDouble() / letters.length
    }

    /**
     * Whether a crop read may replace the baseline line. Strict on purpose:
     * comparable length (no truncation, no neighbour bleeding in), and then
     * either a real quality jump into readable text, or no quality drop at
     * all with a clear ML Kit confidence gain. Different garble never wins.
     */
    private fun acceptCrop(
        language: String,
        baseline: String,
        baselineConfidence: Float,
        candidate: String,
        candidateConfidence: Float,
    ): Boolean {
        fun letters(text: String) = text.count { it.isLetterOrDigit() }
        if (letters(baseline) == 0 || candidate.equals(baseline, ignoreCase = true)) {
            return false
        }
        val ratio = letters(candidate).toDouble() / letters(baseline)
        if (ratio !in 0.6..1.6) return false
        val confidenceGain = if (baselineConfidence > 0f && candidateConfidence > 0f) {
            candidateConfidence - baselineConfidence
        } else {
            0f
        }
        if (language == "ko") {
            val before = hangulRatio(baseline)
            val after = hangulRatio(candidate)
            return after >= 0.6 &&
                (after >= before + 0.10 || (after >= before && confidenceGain >= 0.05f))
        }
        val before = TranslateTextCleanup.quality(baseline)
        val after = TranslateTextCleanup.quality(candidate)
        return (after >= 0.5 && after >= before + 0.08) ||
            (before >= 0.5 && after >= before && confidenceGain >= 0.05f)
    }

    /**
     * The line, padded, polarity-normalised, grayscale, contrast-stretched
     * and upscaled on a white border. Dark crops (white display lettering
     * on dark art) are inverted to black-on-light; light bubbles keep their
     * polarity. The stretch is percentile-based, centred and gain-capped,
     * never a hard binarise: thin strokes and apostrophes must survive.
     * Output size is capped, so a native-resolution display line is scaled
     * down to the cap instead of allocating an unbounded bitmap.
     */
    private fun preprocessCrop(bitmap: Bitmap, box: Rect): Crop? = runCatching<Crop?> {
        val lineHeight = (box.bottom - box.top).coerceAtLeast(1)
        val padX = max(10, (lineHeight * 0.7f).roundToInt())
        val padY = max(6, (lineHeight * 0.35f).roundToInt())
        val left = (box.left - padX).coerceAtLeast(0)
        val top = (box.top - padY).coerceAtLeast(0)
        val right = (box.right + padX).coerceAtMost(bitmap.width)
        val bottom = (box.bottom + padY).coerceAtMost(bitmap.height)
        val srcWidth = right - left
        val srcHeight = bottom - top
        if (srcWidth < 8 || srcHeight < 8) return@runCatching null

        // Luminance of a sample grid: enough for polarity and percentiles,
        // bounded whatever the page resolution is.
        val samples = ArrayList<Int>()
        val stepX = max(1, srcWidth / 64)
        val stepY = max(1, srcHeight / 32)
        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                val colour = bitmap.getPixel(x, y)
                samples.add(
                    (Color.red(colour) * 299 + Color.green(colour) * 587 +
                        Color.blue(colour) * 114) / 1000,
                )
                x += stepX
            }
            y += stepY
        }
        if (samples.isEmpty()) return@runCatching null
        samples.sort()
        fun percentile(p: Double): Float =
            samples[((samples.size - 1) * p).roundToInt().coerceIn(0, samples.size - 1)]
                .toFloat()
        val low = percentile(0.05)
        val high = percentile(0.95)
        // The crop is mostly background, so the median says which way round
        // the lettering is.
        val darkBackground = percentile(0.5) < 128f
        val range = (high - low).coerceAtLeast(1f)
        val gain = if (range < 36f) 1.15f else (255f / range).coerceIn(1f, 2.2f)
        val slope = if (darkBackground) -gain else gain
        val offset = 127.5f - slope * (low + high) / 2f

        val desired = (96f / lineHeight).coerceIn(1.5f, 3f)
        val scale = min(desired, min(1600f / srcWidth, 640f / srcHeight))
            .coerceAtLeast(0.25f)
        val border = 20
        val outWidth = (srcWidth * scale).roundToInt().coerceAtLeast(1) + border * 2
        val outHeight = (srcHeight * scale).roundToInt().coerceAtLeast(1) + border * 2
        val out = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply {
            isFilterBitmap = true
            isAntiAlias = true
            colorFilter = ColorMatrixColorFilter(
                ColorMatrix(
                    floatArrayOf(
                        slope * 0.299f, slope * 0.587f, slope * 0.114f, 0f, offset,
                        slope * 0.299f, slope * 0.587f, slope * 0.114f, 0f, offset,
                        slope * 0.299f, slope * 0.587f, slope * 0.114f, 0f, offset,
                        0f, 0f, 0f, 1f, 0f,
                    ),
                ),
            )
        }
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(
            bitmap,
            Rect(left, top, right, bottom),
            Rect(border, border, outWidth - border, outHeight - border),
            paint,
        )
        Crop(
            out,
            Rect(
                border + ((box.left - left) * scale).roundToInt(),
                border + ((box.top - top) * scale).roundToInt(),
                border + ((box.right - left) * scale).roundToInt(),
                border + ((box.bottom - top) * scale).roundToInt(),
            ),
        )
    }.getOrNull()

    /**
     * Reads one crop and keeps only the lines that sit in the original
     * line's band: the padding can catch the edge of the bubble line above
     * or below, and a neighbour must never be glued onto this line. A line
     * ML Kit split in two horizontally is joined back in reading order.
     */
    private fun readCrop(recognizer: TextRecognizer, crop: Crop): Pair<String, Float>? {
        val result = try {
            Tasks.await(
                recognizer.process(InputImage.fromBitmap(crop.bitmap, 0)),
                10,
                TimeUnit.SECONDS,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        val expected = crop.expected
        val expectedHeight = (expected.bottom - expected.top).coerceAtLeast(1)
        val lines = result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
            val box = line.boundingBox ?: return@mapNotNull null
            val text = line.text.trim()
            if (!keepOcrLine(text, box.bottom - box.top, 1)) {
                null
            } else {
                Triple(text, box, line.confidence)
            }
        }.filter { (_, box, _) ->
            val centreY = (box.top + box.bottom) / 2f
            centreY in (expected.top - expectedHeight * 0.4f)..
                (expected.bottom + expectedHeight * 0.4f) &&
                box.right > expected.left - expectedHeight &&
                box.left < expected.right + expectedHeight
        }.sortedBy { it.second.left }
        if (lines.isEmpty()) return null
        val confidences = lines.map { it.third }.filter { it > 0f }
        val confidence = if (confidences.isEmpty()) {
            0f
        } else {
            confidences.sum() / confidences.size
        }
        return lines.joinToString(" ") { it.first } to confidence
    }

    private fun invert(bitmap: Bitmap): Bitmap? = runCatching {
        val out = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply {
            colorFilter = ColorMatrixColorFilter(
                ColorMatrix(
                    floatArrayOf(
                        -1f, 0f, 0f, 0f, 255f,
                        0f, -1f, 0f, 0f, 255f,
                        0f, 0f, -1f, 0f, 255f,
                        0f, 0f, 0f, 1f, 0f,
                    ),
                ),
            )
        }
        Canvas(out).drawBitmap(bitmap, 0f, 0f, paint)
        out
    }.getOrNull()

    /**
     * A small gate with one rule: a page the user is looking at goes in front of the pages being
     * prefetched, so reading is never held up by work done in advance.
     */
    private class PriorityGate(permits: Int) {

        private val lock = Any()
        private var free = permits
        private val waiting = ArrayDeque<Pair<Boolean, CompletableDeferred<Unit>>>()

        suspend fun acquire(priority: Boolean) {
            val waiter = CompletableDeferred<Unit>()
            val immediate = synchronized(lock) {
                if (free > 0 && waiting.isEmpty()) {
                    free--
                    true
                } else {
                    if (priority) {
                        val index = waiting.indexOfFirst { !it.first }
                        if (index < 0) {
                            waiting.addLast(true to waiter)
                        } else {
                            waiting.add(index, true to waiter)
                        }
                    } else {
                        waiting.addLast(false to waiter)
                    }
                    false
                }
            }
            if (immediate) return
            try {
                waiter.await()
            } catch (e: CancellationException) {
                // Either still queued (take ourselves out) or already granted the permit
                // by a release that raced the cancellation (pass it on). Never keep it:
                // a leaked permit permanently shrinks OCR concurrency.
                val granted = synchronized(lock) { !waiting.removeAll { it.second === waiter } }
                if (granted) release()
                throw e
            }
        }

        /** Not suspending: it runs in a finally, including of a cancelled page. */
        fun release() {
            synchronized(lock) {
                while (true) {
                    val next = waiting.removeFirstOrNull()
                    if (next == null) {
                        free++
                        return
                    }
                    if (next.second.complete(Unit)) return
                }
            }
        }
    }

    private companion object {
        const val OCR_CONCURRENCY = 2

        /** Crop re-reads per tile, worst lines first: clean tiles pay none. */
        const val MAX_CROP_RETRIES = 12

        /** Wall clock a tile may spend on crop re-reads before keeping the baseline. */
        const val REFINE_BUDGET_MS = 6_000L
    }

    /** The block's own mean gap between line boxes; 0 for a single line. */
    private fun lineGapOf(lines: List<RawLine>): Float {
        if (lines.size <= 1) return 0f
        val ordered = lines.sortedBy { it.box.top }
        var total = 0f
        var count = 0
        for (i in 1 until ordered.size) {
            val gap = (ordered[i].box.top - ordered[i - 1].box.bottom).toFloat()
            if (gap > 0f) {
                total += gap
                count++
            }
        }
        return if (count == 0) 0f else total / count
    }

    private data class Area(
        val text: String,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val lineHeight: Float,
        val lineGap: Float,
    )
}
