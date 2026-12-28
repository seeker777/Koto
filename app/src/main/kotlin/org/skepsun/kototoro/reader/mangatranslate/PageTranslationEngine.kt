package org.skepsun.kototoro.reader.mangatranslate

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Turns one page into translated bubbles: split tall webtoon strips into legible tiles, read each
 * tile with the configured [OcrEngine], then translate the bubbles through the keyless endpoint.
 */
class PageTranslationEngine(private val ocr: OcrEngine) {

    /**
     * r89: set by the runner once it has a context. Null (never set, or the model could
     * not load) keeps the geometry-only grouping this engine has always used.
     */
    @Volatile
    var bubbleDetector: BubbleDetector? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()

    private val translateSemaphore = Semaphore(TRANSLATE_CONCURRENCY)

    /** Tiles of one page read side by side: two at a time keeps the memory of a long strip sane. */
    private val tilePermits = Semaphore(TILE_CONCURRENCY)

    /** Reads the page and returns its bubbles with the original text only. */
    suspend fun read(bitmap: Bitmap, source: String, priority: Boolean = false): List<TranslateBlock> =
        withContext(Dispatchers.IO) {
            // r93: the detector decides how the page is read. When it found the text, the
            // text is read inside its boxes and the box IS the block; nothing is grouped.
            // The boxes are not trusted to be complete, though: a bubble the detector missed
            // would never be read at all, so the whole page is read in tiles as well and only
            // the text outside every detected box is added from that pass. With no detections
            // the tile pass alone runs, exactly as it always did.
            val detectedRegions = bubbleDetector?.let { detector ->
                runCatching { detector.regions(bitmap) }.getOrDefault(emptyList())
            } ?: emptyList()
            val textRegions = detectedRegions.filterNot { it.isBubble }.map { it.box }
                .takeIf { it.size <= MAX_BOXES_PER_PAGE } ?: emptyList()
            val boxBlocks = if (textRegions.isNotEmpty()) {
                readBoxes(bitmap, textRegions, source, priority)
            } else {
                emptyList()
            }
            val tiles = planTiles(bitmap.width, bitmap.height)
            // A tall strip is several tiles. Reading them one after another put the whole page's
            // OCR on one thread; two at a time halves that without piling up bitmaps.
            val lastError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            val anySucceeded = java.util.concurrent.atomic.AtomicBoolean(false)
            val results = coroutineScope {
                tiles.map { tile ->
                    async {
                        tilePermits.withPermit {
                            val fullPage = tile.y0 == 0 && tile.y1 == bitmap.height
                            val region = try {
                                if (fullPage) {
                                    bitmap
                                } else {
                                    Bitmap.createBitmap(bitmap, 0, tile.y0, bitmap.width, tile.y1 - tile.y0)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                lastError.compareAndSet(null, e)
                                return@withPermit emptyList()
                            }
                            var scaled: Bitmap? = null
                            try {
                                // Tiles are planned for a 1080-wide page; hand OCR that page,
                                // not the native-width one. Boxes come back normalised, so
                                // the mapping to the page does not change.
                                val input = if (region.width <= TARGET_WIDTH) {
                                    region
                                } else {
                                    Bitmap.createScaledBitmap(
                                        region,
                                        TARGET_WIDTH,
                                        (region.height.toFloat() * TARGET_WIDTH / region.width)
                                            .roundToInt().coerceAtLeast(1),
                                        true,
                                    ).also { scaled = it }
                                }
                                var blocks = ocr.read(input, source, priority)
                                // r46 downscales wide tiles for OCR speed; if that read
                                // came back garbled (stylised display lettering), pay
                                // for one native-resolution read of this tile only.
                                if (scaled != null &&
                                    TranslateTextCleanup.needsOcrRetry(blocks)
                                ) {
                                    val native = ocr.read(region, source, priority)
                                    // r69: same coverage rule as the inverted
                                    // retry; a prettier read with fewer
                                    // bubbles never replaces the tile.
                                    blocks = TranslateTextCleanup.chooseRetryRead(
                                        blocks, native, source, "native",
                                    )
                                }
                                anySucceeded.set(true)
                                mapToPage(blocks, tile, bitmap.height)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                lastError.compareAndSet(null, e)
                                emptyList()
                            } finally {
                                scaled?.takeIf { it !== region }?.recycle()
                                if (region !== bitmap) region.recycle()
                            }
                        }
                    }
                }.awaitAll()
            }
            if (!anySucceeded.get() && boxBlocks.isEmpty()) {
                throw lastError.get() ?: IllegalStateException("could not read this page")
            }
            val collected = results.flatten()
            // Repair OCR garble and drop watermark-only blocks before anything
            // downstream (either engine, the renderer, the cache) sees them.
            val readable = collected.mapNotNull { block ->
                val cleaned = TranslateTextCleanup.cleanSource(block.original)
                if (cleaned.isBlank()) null else block.copy(original = cleaned)
            }
            // r93: the tile pass only fills the gaps. A tile block whose centre sits inside a
            // detected box is text the per-box pass already read, so it is dropped here.
            val missed = if (textRegions.isEmpty()) {
                readable
            } else {
                readable.filter { block ->
                    val cx = (block.left + block.right) / 2f
                    val cy = (block.top + block.bottom) / 2f
                    textRegions.none { cx >= it.left && cx <= it.right && cy >= it.top && cy <= it.bottom }
                }
            }
            val grouped = groupBubbles(missed, detectedRegions)
            if (boxBlocks.isNotEmpty()) {
                TranslateStore.record(
                    "ocr per box regions=${textRegions.size} blocks=${boxBlocks.size} " +
                        "tile missed=${grouped.size}",
                )
                return@withContext boxBlocks + grouped
            }
            if (grouped.size != missed.size) {
                TranslateStore.record("merged ${missed.size}->${grouped.size} bubbles")
            }
            grouped
        }

    /**
     * r93: one detected text box, one block. The box is cropped and handed to the OCR on its
     * own, so two labels that sit close together are two boxes and can never become one block,
     * and a label split across two OCR lines is one block by construction. The block keeps the
     * box it came from, which is also what the renderer paints.
     */
    private suspend fun readBoxes(
        page: Bitmap,
        boxes: List<BubbleGrouping.Box>,
        source: String,
        priority: Boolean,
    ): List<TranslateBlock> = coroutineScope {
        val pageWidth = page.width.toFloat()
        val pageHeight = page.height.toFloat()
        boxes.map { box ->
            async {
                tilePermits.withPermit {
                    val left = (box.left * pageWidth).toInt().coerceIn(0, page.width - 1)
                    val top = (box.top * pageHeight).toInt().coerceIn(0, page.height - 1)
                    val right = (box.right * pageWidth).toInt().coerceIn(left + 1, page.width)
                    val bottom = (box.bottom * pageHeight).toInt().coerceIn(top + 1, page.height)
                    val width = right - left
                    val height = bottom - top
                    if (width < MIN_BOX_SIDE || height < MIN_BOX_SIDE) return@withPermit emptyList()
                    val crop = try {
                        Bitmap.createBitmap(page, left, top, width, height)
                    } catch (e: Exception) {
                        return@withPermit emptyList()
                    }
                    try {
                        val read = ocr.read(crop, source, priority)
                        // The same cleanup the whole-page path gives every block: garble
                        // repaired and watermark-only text dropped before anything sees it.
                        val text = TranslateTextCleanup.cleanSource(
                            read.joinToString(" ") { it.original }.replace(Regex("\\s+"), " ").trim(),
                        )
                        if (text.isBlank()) return@withPermit emptyList()
                        // r93: the box is the bubble, the text is laid out in the box the OCR
                        // actually read, mapped back out of the crop. Fitting the text to the
                        // whole bubble left the Arabic small inside a bubble-sized patch.
                        val spanX = box.right - box.left
                        val spanY = box.bottom - box.top
                        val textLeft = (box.left + read.minOf { it.left } * spanX).coerceIn(box.left, box.right)
                        val textTop = (box.top + read.minOf { it.top } * spanY).coerceIn(box.top, box.bottom)
                        val textRight = (box.left + read.maxOf { it.right } * spanX).coerceIn(box.left, box.right)
                        val textBottom = (box.top + read.maxOf { it.bottom } * spanY).coerceIn(box.top, box.bottom)
                        // Line measurements came back normalised to the crop; the page needs them.
                        val lineHeight = read.map { it.lineHeight * height / pageHeight }
                            .filter { it > 0f }.minOrNull() ?: 0f
                        listOf(
                            TranslateBlock(
                                original = text,
                                translated = "",
                                left = if (textRight > textLeft) textLeft else box.left,
                                top = if (textBottom > textTop) textTop else box.top,
                                right = if (textRight > textLeft) textRight else box.right,
                                bottom = if (textBottom > textTop) textBottom else box.bottom,
                                lineHeight = lineHeight,
                                lineGap = 0f,
                                bubbleLeft = box.left,
                                bubbleTop = box.top,
                                bubbleRight = box.right,
                                bubbleBottom = box.bottom,
                            ),
                        )
                    } finally {
                        if (!crop.isRecycled) crop.recycle()
                    }
                }
            }
        }.awaitAll().flatten()
    }

    /**
     * Joins the halves of a bubble a tile seam cut in two, and anything the
     * tile layer could not see whole. The same [BubbleGrouping] rule as the
     * OCR layer, on the line measurements the blocks now carry: the old rule
     * here demanded a gap under 0.18 of the smaller BLOCK -- under a fifth
     * of a line for a one-line fragment -- and vetoed a finished sentence
     * followed by a capital, which in all-caps lettering is every bubble
     * holding two sentences, so in practice it never joined anything.
     */
    fun groupBubbles(
        blocks: List<TranslateBlock>,
        regions: List<BubbleDetector.Region> = emptyList(),
    ): List<TranslateBlock> {
        if (blocks.size <= 1) return blocks
        val ordered = MangaReadingOrder.order(blocks)
        // r92: a region is a bubble's outline or a run of lettering. A text region that
        // sits inside a bubble is part of that bubble, so a balloon stays one area while a
        // rectangular caption label is an area of its own. Bubble areas come first, so an
        // index below [bubbleCount] is a bubble and its rect is what the renderer paints.
        val bubbles = regions.filter { it.isBubble }.map { it.box }
        val captions = regions.filterNot { it.isBubble }.filter { region ->
            val cx = (region.box.left + region.box.right) / 2f
            val cy = (region.box.top + region.box.bottom) / 2f
            bubbles.none { cx >= it.left && cx <= it.right && cy >= it.top && cy <= it.bottom }
        }.map { it.box }
        val areas = bubbles + captions
        val bubbleCount = bubbles.size
        val bubbleOf: ((TranslateBlock) -> Int)? = if (areas.isEmpty()) null else { block ->
            BubbleGrouping.nearest(
                BubbleGrouping.Box(block.left, block.top, block.right, block.bottom, block.lineHeight, block.lineGap),
                areas,
            )
        }
        val groups = BubbleGrouping.group(
            ordered,
            { block ->
                BubbleGrouping.Box(
                    block.left, block.top, block.right, block.bottom,
                    block.lineHeight, block.lineGap,
                )
            },
            bubbleOf,
        )
        return groups.map { group ->
            // r91: the bubble travels with the block, one block or several, so the renderer
            // paints the bubble itself and samples the bubble's own colour.
            // Only a bubble's rect is painted; a caption keeps its own text box.
            val host = bubbleOf?.invoke(group[0])
                ?.takeIf { it < bubbleCount }
                ?.let { areas.getOrNull(it) }
            if (group.size == 1) {
                group[0].withBubble(host)
            } else {
                TranslateBlock(
                    original = group.joinToString(" ") { it.original }.replace(Regex("\\s+"), " ").trim(),
                    translated = "",
                    left = group.minOf { it.left },
                    top = group.minOf { it.top },
                    right = group.maxOf { it.right },
                    bottom = group.maxOf { it.bottom },
                    lineHeight = group.map { it.lineHeight }.filter { it > 0f }.minOrNull() ?: 0f,
                    lineGap = group.maxOf { it.lineGap },
                ).withBubble(host)
            }
        }
    }

    /** The same block with the detected bubble it sits in, when there is one. */
    private fun TranslateBlock.withBubble(bubble: BubbleGrouping.Box?): TranslateBlock {
        if (bubble == null) return this
        return copy(
            bubbleLeft = bubble.left,
            bubbleTop = bubble.top,
            bubbleRight = bubble.right,
            bubbleBottom = bubble.bottom,
        )
    }

    /**
     * Fills the bubbles through the keyless translator. Every bubble is
     * its own `q` in the page's one request, never a line of a joined
     * block and never behind the previous page: the engine translates a
     * block as a document, so a death in one bubble walked into the
     * "DISAPPEARED?" beside it, and the context that was supposed to pay
     * for that bought nothing Ahmed could see. A review pass then retries
     * only the bubbles whose answer is garbled, blank, duplicated,
     * overlong, grown a verb it never had, or missing its negation.
     * Scene context still exists -- the configured-AI review and the
     * reader AI page read it -- Google is simply not shown it any more.
     */
    suspend fun translateBlocks(
        blocks: List<TranslateBlock>,
        source: String,
        target: String,
        session: TranslateSession? = null,
        pageId: Long = 0L,
    ): List<TranslateBlock> {
        // The seam tail dedupe() cannot call a duplicate (a one-line tail
        // is nowhere near 55% of the bubble) goes here, on its words.
        val unique = TranslateTextCleanup.dropDuplicateBlocks(
            dedupe(blocks).map { block ->
                block.copy(original = TranslateTextCleanup.cleanSource(block.original))
            }.filter { it.original.isNotBlank() },
        )
        if (unique.isEmpty()) return emptyList()
        val texts = unique.map { it.original.trim() }.distinct()
        // r70: bubbles that carry one utterance travel as one text, and the
        // answer is split back across them below.
        val utteranceRuns = UtteranceJoin.runs(unique)
        val joinedTexts = utteranceRuns.map { it.text }.filter { it.isNotBlank() }
        val allTexts = (texts + joinedTexts).distinct()
        session?.notePage(pageId, texts)
        // Names travel as placeholders and come back as transliterations:
        // Franken must not become صريح, Immorte must not be dropped. A name
        // this title established on earlier pages needs no fresh signal.
        val knownNames = session?.knownNames().orEmpty()
        val repeatedNames = TranslateTextCleanup.repeatedNameCandidates(allTexts)
        val protectedNames = allTexts.associateWith {
            TranslateTextCleanup.protectNamesDetailed(it, repeatedNames, knownNames)
        }
        fun sendText(text: String): String = protectedNames.getValue(text).first
        fun restore(text: String, answer: String): String =
            TranslateTextCleanup.restoreNames(answer, protectedNames.getValue(text).second)
        val translations = HashMap<String, String>()
        val pagePrevious = session?.previousBubbles(pageId).orEmpty()

        // The page in one request, one q per bubble (the client chunks
        // only a page longer than a request may carry, and a bubble no
        // endpoint can prove falls to its ladder there, not here).
        val answers = translateAll(allTexts.map { sendText(it) }, source, target)
        for (text in allTexts) {
            answers[sendText(text)]?.let { translations[text] = restore(text, it) }
        }
        for (run in utteranceRuns) {
            val answer = translations[run.text].orEmpty()
            if (answer.isBlank()) continue
            val parts = UtteranceJoin.split(answer, run.members.map { unique[it].original })
            for ((slot, member) in run.members.withIndex()) {
                val part = parts.getOrNull(slot).orEmpty()
                if (part.isNotBlank()) {
                    translations[unique[member].original.trim()] = part
                }
            }
        }
        // Review: retry only bad bubbles, isolated and unprotected (the
        // placeholder itself may be what the engine choked on), and keep
        // the better answer. A protected name missing from the answer
        // counts as bad even when the Arabic otherwise reads cleanly.
        val bad = texts.filter { text ->
            isBadAnswer(text, translations[text], texts, translations) ||
                protectedNames.getValue(text).second.any { (_, arabic) ->
                    arabic !in translations[text].orEmpty()
                }
        }
        if (bad.isNotEmpty()) {
            // Fresh and in sentence case: the first ask was already this
            // bubble alone, so the same string again would be the session
            // cache handing back the answer under doubt. All the page's
            // bad bubbles still travel in one request, one q each.
            val variants = bad.associateWith { TranslateQuality.retryVariant(it) }
            val retry = translateAll(
                variants.values.distinct(), source, target, fresh = true,
            )
            fun badness(text: String, answer: String): Int =
                (if (answer.isBlank()) 4 else 0) +
                    (if (TranslateTextCleanup.hasGarbledLatin(answer)) 2 else 0) +
                    (if (TranslateTextCleanup.hasSemanticError(text, answer)) 2 else 0) +
                    (if (TranslateTextCleanup.hasDuplicateClause(answer)) 2 else 0) +
                    (if (TranslateQuality.hasShortBubbleElongation(text, answer)) 2 else 0) +
                    (if (TranslateQuality.hasLostPrefixNegation(text, answer)) 2 else 0) +
                    protectedNames.getValue(text).second.count { (_, arabic) ->
                        arabic !in answer
                    }
            for (text in bad) {
                val candidate = retry[variants.getValue(text)]
                    ?.takeIf { it.isNotBlank() } ?: continue
                val current = translations[text].orEmpty()
                // A short bubble that grew a verb: a shorter, sane retry
                // that kept its names wins even where the counts tie,
                // because the extra verb is the whole error.
                val shorterSane = TranslateQuality.hasShortBubbleElongation(text, current) &&
                    !TranslateQuality.hasShortBubbleElongation(text, candidate) &&
                    candidate.length < current.length &&
                    candidate.any { it in '؀'..'ۿ' } &&
                    !TranslateTextCleanup.hasGarbledLatin(candidate) &&
                    protectedNames.getValue(text).second.all { (_, arabic) ->
                        arabic in candidate
                    }
                if (shorterSane || badness(text, candidate) < badness(text, current)) {
                    translations[text] = candidate
                }
            }
        }
        if (session != null) {
            // Learn only names that actually reached the page in Arabic.
            val learned = LinkedHashMap<String, String>()
            for (text in texts) {
                val answer = translations[text].orEmpty()
                for ((name, arabic) in protectedNames.getValue(text).third) {
                    if (arabic in answer) learned[name] = arabic
                }
            }
            session.learn(pageId, learned)
            // What the retry above could not settle. A chapter collects
            // these for its one review at the end; a reader page with no AI
            // page coming gets the free check here. Clean bubbles, which
            // are nearly all of them, cost nothing either way.
            val doubtful = texts.mapIndexedNotNull { index, text ->
                val current = translations[text].orEmpty()
                val protectedArabic = protectedNames.getValue(text).second.map { it.second }
                var score = TranslateQuality.score(text, current, protectedArabic)
                if (isBadAnswer(text, current, texts, translations)) {
                    score = maxOf(score, 5)
                }
                if (score < TranslateQuality.THRESHOLD) {
                    null
                } else {
                    val previous = texts.getOrNull(index - 1) ?: pagePrevious.lastOrNull()
                    SuspiciousBubble(
                        pageId = pageId,
                        source = text,
                        current = current,
                        score = score,
                        protectedArabic = protectedArabic,
                        previous = previous,
                        neighbours = listOfNotNull(previous, texts.getOrNull(index + 1)),
                        block = unique.firstOrNull { it.original.trim() == text },
                    )
                }
            }.sortedWith(
                compareByDescending<SuspiciousBubble> { it.current.isBlank() }
                    .thenByDescending { it.score },
            ).take(MAX_DOUBTFUL_PER_PAGE)
            if (doubtful.isNotEmpty()) {
                if (session.deferReview) {
                    session.collect(doubtful)
                } else if (session.immediateReview) {
                    for ((text, candidate) in session.reviewNow(doubtful, source, target)) {
                        translations[text] = candidate
                    }
                }
            }
        }
        val done = unique.mapNotNull { block ->
            // r69: blank goes through the guard too -- a lone interjection
            // is answered locally there instead of vanishing here.
            val raw = translations[block.original.trim()].orEmpty()
            val guarded = TranslateTextCleanup.guardOutput(block.original, raw)
            val translated = UtteranceJoin.normalizeArabic(guarded)
            if (translated.isBlank() || UtteranceJoin.isForeignAnswer(block.original, translated)) {
                null
            } else {
                block.copy(translated = translated)
            }
        }
        if (done.size < unique.size) {
            TranslateStore.record(
                "r69 blanks left=${unique.size - done.size} of ${unique.size} page=$pageId",
            )
        }
        return done
    }

    /** Review rule: blank, garbled, duplicated-neighbour or overlong answers retry. */
    private fun isBadAnswer(
        text: String,
        answer: String?,
        texts: List<String>,
        translations: Map<String, String>,
    ): Boolean {
        if (answer.isNullOrBlank()) return true
        if (UtteranceJoin.isForeignAnswer(text, answer)) return true
        if (TranslateTextCleanup.hasGarbledLatin(answer)) return true
        if (TranslateTextCleanup.hasSemanticError(text, answer)) return true
        if (TranslateTextCleanup.hasDuplicateClause(answer)) return true
        // One or two content words that came back with a verb they never
        // carried, and an in-/un- word that came back positive. Both
        // were fluent Arabic, so no length rule ever saw them.
        if (TranslateQuality.hasShortBubbleElongation(text, answer)) return true
        if (TranslateQuality.hasLostPrefixNegation(text, answer)) return true
        // Arabic runs longer than English, but not three times longer.
        // r69: Korean packs far more into a character, so correct Arabic
        // over 3x a Hangul bubble is normal, not bad; Hangul gets 5x.
        val hangul = text.any { it in '\uAC00'..'\uD7A3' }
        if (text.length >= 20 && answer.length > text.length * (if (hangul) 5 else 3)) {
            return true
        }
        // The same Arabic for two different bubbles is a merge accident,
        // unless the sources are near-identical short replies.
        if (text.length >= 12) {
            val duplicated = texts.any { other ->
                other != text && other.length >= 12 && translations[other] == answer
            }
            if (duplicated) return true
        }
        return false
    }

    suspend fun translate(bitmap: Bitmap, source: String, target: String): List<TranslateBlock> =
        translateBlocks(read(bitmap, source), source, target)

    private suspend fun translateAll(
        texts: List<String>,
        source: String,
        target: String,
        fresh: Boolean = false,
    ): Map<String, String> = translateSemaphore.withPermit {
        // One request for the page's bubbles, one q each, not one per bubble.
        GoogleTranslateClient.translateBatch(client, texts, source, target, fresh)
    }

    private fun planTiles(width: Int, height: Int): List<Tile> {
        val scale = minOf(1f, TARGET_WIDTH.toFloat() / width)
        val scaledHeight = height * scale
        if (scaledHeight <= MAX_TILE_HEIGHT) return listOf(Tile(0, height))
        val count = ceil(scaledHeight / MAX_TILE_HEIGHT).toInt().coerceIn(1, MAX_TILES)
        val step = height / count
        val overlap = (step * TILE_OVERLAP).toInt()
        return (0 until count).map { i ->
            val y0 = (i * step - overlap).coerceAtLeast(0)
            val y1 = if (i == count - 1) height else ((i + 1) * step + overlap).coerceAtMost(height)
            Tile(y0, y1)
        }
    }

    private fun mapToPage(blocks: List<TranslateBlock>, tile: Tile, pageHeight: Int): List<TranslateBlock> {
        if (tile.y0 == 0 && tile.y1 == pageHeight) return blocks
        val span = (tile.y1 - tile.y0).toFloat()
        val height = pageHeight.toFloat()
        return blocks.map { block ->
            block.copy(
                top = (tile.y0 + block.top * span) / height,
                bottom = (tile.y0 + block.bottom * span) / height,
                // Line measurements were normalised to the tile, not the page.
                lineHeight = block.lineHeight * span / height,
                lineGap = block.lineGap * span / height,
            )
        }
    }

    /**
     * Two tiles that overlap can report the same bubble twice. Keep the larger box once, so no
     * engine, and no renderer behind it, ever sees the same bubble as two boxes. Runs on the
     * recognised text, before anything is translated.
     */
    fun dedupe(blocks: List<TranslateBlock>): List<TranslateBlock> {
        if (blocks.size <= 1) return blocks
        val kept = ArrayList<TranslateBlock>(blocks.size)
        for (block in blocks.sortedByDescending { it.width * it.height }) {
            val duplicate = kept.any { other ->
                sameText(other.original, block.original) && overlaps(other, block)
            }
            if (!duplicate) kept.add(block)
        }
        // Reading order, not size order: the AI prompt (and everything downstream) sees the
        // bubbles in the sequence they are spoken, right to left on a two-column page.
        return MangaReadingOrder.order(kept)
    }

    private fun sameText(a: String, b: String): Boolean {
        val x = comparable(a)
        val y = comparable(b)
        if (x.isEmpty() || y.isEmpty()) return false
        val shorter = minOf(x.length, y.length)
        val longer = maxOf(x.length, y.length)
        // Containment only counts for a genuinely truncated re-read of the same bubble.
        // Without the floor, a short distinct bubble ("No") overlapping a big box that merely
        // contains those letters is eaten as a duplicate.
        return x == y || (shorter >= 8 && shorter * 100 >= longer * 55 &&
            (x.contains(y) || y.contains(x)))
    }

    /**
     * Letters and digits only. Punctuation and diacritics differ between two reads of the same
     * bubble ("Disappear.." and "Disappear?"), and must not hide the duplicate.
     */
    private fun comparable(text: String): String = buildString(text.length) {
        for (ch in text.lowercase()) {
            if (ch.isLetterOrDigit()) append(ch)
        }
    }

    private fun overlaps(a: TranslateBlock, b: TranslateBlock): Boolean {
        val left = maxOf(a.left, b.left)
        val top = maxOf(a.top, b.top)
        val right = minOf(a.right, b.right)
        val bottom = minOf(a.bottom, b.bottom)
        if (left >= right || top >= bottom) return false
        val intersection = (right - left) * (bottom - top)
        val smaller = minOf(a.width * a.height, b.width * b.height)
        return smaller > 0f && intersection / smaller > 0.35f
    }

    private data class Tile(val y0: Int, val y1: Int)

    private companion object {
        const val TARGET_WIDTH = 1080
        const val MAX_TILE_HEIGHT = 1600f
        const val TILE_OVERLAP = 0.04f
        const val MAX_TILES = 20
        const val TRANSLATE_CONCURRENCY = 6

        /** Doubtful bubbles one page may hand to review, worst first. */
        const val MAX_DOUBTFUL_PER_PAGE = 12

        /** Tiles of one page read at the same time. */
        const val TILE_CONCURRENCY = 2

        /** r93: boxes one page may OCR separately, and the smallest box worth reading. */
        const val MAX_BOXES_PER_PAGE = 40
        const val MIN_BOX_SIDE = 24
    }
}
