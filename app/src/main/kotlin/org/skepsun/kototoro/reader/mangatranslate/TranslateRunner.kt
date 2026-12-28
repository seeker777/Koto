package org.skepsun.kototoro.reader.mangatranslate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.reader.domain.PageLoader
import org.skepsun.kototoro.reader.translate.domain.KotoTranslationBridge
import org.skepsun.kototoro.reader.translate.domain.ReaderPageTranslationProcessor
import org.skepsun.kototoro.reader.ui.pager.ReaderPage
import java.util.concurrent.ConcurrentHashMap
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

/**
 * Runs the page translations. It lives outside any view model and outside any composable, so a
 * page is translated whenever the reader shows it, whichever renderer draws it.
 *
 * Two engines: the keyless one always runs, and when the user brought a key the AI engine runs on
 * top of it. In hybrid mode the fast page is drawn first and the AI page replaces it silently.
 */
object TranslateRunner {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engine = PageTranslationEngine(MlKitOcrEngine())
    private val ai = AiTranslator()
    private val jobs = ConcurrentHashMap<Long, Job>()
    /** Reader pages: two at a time, the way the reader has always worked. */
    private val readerPages = Semaphore(READER_CONCURRENCY)

    /** A chapter run gets its own slots, so a queue can never make a reader page wait. */
    private val queuePages = Semaphore(QUEUE_CONCURRENCY)

    @Volatile
    private var cache: TranslateCache? = null

    /**
     * Which writer owns a page. A boundary repair and a page run can be in flight
     * for the same page at once, and the repair is worthless if the older run lands
     * on top of it. Every writer takes a stamp before it starts and only writes when
     * no newer stamp has been taken for that page since, so nothing ever waits.
     */
    private val pageStampSeq = java.util.concurrent.atomic.AtomicLong()
    private val pageStamps = ConcurrentHashMap<Long, Long>()

    /** Boundaries already checked this session, "upperId|lowerId". */
    private val boundaryChecked = ConcurrentHashMap.newKeySet<String>()

    private fun newPageStamp(): Long = pageStampSeq.incrementAndGet()

    private fun newerWriter(pageId: Long, stamp: Long): Boolean =
        (pageStamps[pageId] ?: 0L) > stamp

    @Volatile
    var autoPaused: Boolean = false

    /** Set after the AI endpoint answers 429 so the next pages do not hammer it. */
    @Volatile
    private var aiPausedUntil: Long = 0L

    /**
     * r88: the endpoint refused a call, so the next ones wait instead of failing one by
     * one. The reader is told once, so a wait on the quota does not read as a freeze.
     */
    private fun pauseAi(context: Context) {
        val now = System.currentTimeMillis()
        val alreadyPaused = now < aiPausedUntil
        aiPausedUntil = now + AI_PAUSE_MS
        if (alreadyPaused) return
        TranslateStore.record("ai paused on quota for ${AI_PAUSE_MS / 1000}s")
        TranslateNotice.show(context, "الترجمة الذكية مستنية كوتا المفتاح لحظة…")
    }

    /**
     * r88: a run that came back without publishing leaves the page Idle, not Loading.
     * A page left Loading is a page every later request drops for the rest of the session.
     */
    private fun settle(state: MutableStateFlow<TranslateState>) {
        if (state.value is TranslateState.Loading) state.value = TranslateState.Idle
    }

    /** Remembered from the reader pipeline, so a whole chapter can be translated without a view. */
    @Volatile
    private var loader: PageLoader? = null

    private val chapterStateFlow = MutableStateFlow<ChapterState?>(null)
    val chapterState: StateFlow<ChapterState?> = chapterStateFlow

    /** How many chapter queues are running. One foreground service covers a whole queue. */
    private val queueDepth = java.util.concurrent.atomic.AtomicInteger(0)
    private val queueActiveFlow = MutableStateFlow(false)
    val queueActive: StateFlow<Boolean> = queueActiveFlow

    /** A chapter waiting in a queue, with the pages already loaded for it. */
    data class ChapterBatch(
        val chapterId: Long,
        val pages: List<ContentPage>,
        val mangaTitle: String? = null,
        val chapterNo: String? = null,
        val chapterName: String? = null,
    )

    @Volatile
    private var chapterJob: Job? = null

    /** Fetches a page with no screen behind it: the queue's fallback when the reader's loader is gone. */
    @Volatile
    private var pageFetcher: TranslatePageFetcher? = null

    @Volatile
    private var pageSource: ContentSource? = null

    /** Set when a chapter could not load a single page, so the rest of the queue stops with it. */
    @Volatile
    private var queueAborted: Boolean = false

    data class ChapterState(
        val total: Int,
        val done: Int,
        val failed: Int,
        val running: Boolean,
        /** 1-based position of this chapter in the queue, and the queue size. Zero when alone. */
        val chapterIndex: Int = 0,
        val chapterCount: Int = 0,
        /** Pages finished before this chapter and pages in the whole queue, for the progress bar. */
        val queueBase: Int = 0,
        val queueTotal: Int = 0,
    )

    @Volatile
    private var appContext: Context? = null

    /**
     * r89: the bubble detector, built the first time a page is read and reused after.
     * It answers an empty list on any failure, which is the old geometry-only grouping.
     */
    @Volatile
    private var bubbleDetector: BubbleDetector? = null

    private fun detectorFor(context: Context): BubbleDetector =
        bubbleDetector ?: synchronized(this) {
            bubbleDetector ?: BubbleDetector(context.applicationContext).also { bubbleDetector = it }
        }

    /** r94: one page through the ported pipeline at a time. */
    private val portedLock = Mutex()

    private fun cache(context: Context): TranslateCache {
        appContext = context.applicationContext
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            return TranslateCache(context.applicationContext).also { cache = it }
        }
    }

    fun isEnabled(context: Context): Boolean = TranslateSettings.isEnabled(context)

    private fun aiConfig(context: Context): AiConfig? = TranslateSession.aiConfig(context)

    // ai5: r49 preserves leading names, transliterates SFX and cleans stray
    // fragments, so a cached AI page retranslates once on revisit. Fast/
    // pinned/CBZ keys stay (chapter packing keys on the fast tag); garbled
    // loose fast pages are caught in hydrate via isStale.
    private fun aiTag(config: AiConfig): String = TranslateSession.aiTag(config)

    /**
     * r82: in AI mode the free engine never runs. Not as a first pass before the
     * AI, not as a fallback when the AI fails, not for a chapter, not for a review.
     * A page with only a free translation is translated again by the AI, and a
     * page whose AI call fails stays untranslated.
     */
    private fun isAiMode(context: Context): Boolean =
        TranslateSettings.engine(context) == TranslateEngine.AI

    /**
     * The previous page of this chapter, if it is already translated, as context for the AI
     * call: scene continuity and, when the previous page went through the AI itself, the Arabic
     * spellings of names to reuse. A fast-only previous page contributes its English only, so
     * Google's name spellings are not propagated. No extra request: this reads the disk cache.
     */
    /**
     * r86: one name list per series, built from the pages the AI actually translated.
     * It runs while the series has no names, with a key configured, and at most
     * three times: a failed or empty call is counted after the answer, so it can
     * never lock the series the way the single flag used to.
     */
    private suspend fun maybeExtractNames(context: Context, texts: List<String>) {
        if (texts.isEmpty()) return
        val mangaId = TranslateSettings.currentMangaId(context)
        if (mangaId == 0L) return
        val language = TranslateSettings.sourceLanguage(context)
        // Kept before every early return: the screen's button extracts from this
        // even when the automatic path is done with the series.
        TranslateSession.rememberNameSample(context, mangaId, language, texts)
        if (TranslateSession.rememberedNames(context, mangaId, language).isNotEmpty()) return
        if (TranslateSession.extractionExhausted(context, mangaId, language)) return
        val config = aiConfig(context) ?: return
        val names = NameExtraction.extract(ai, config, texts)
        if (names.isEmpty()) {
            TranslateSession.markExtractionAttempt(context, mangaId, language)
            TranslateStore.record(
                "names extraction empty series=$mangaId attempt=" +
                    TranslateSession.extractionAttempts(context, mangaId, language),
            )
            return
        }
        for ((name, arabic) in names) {
            TranslateSession.rememberName(context, mangaId, language, name, arabic, locked = false)
        }
        TranslateStore.record("names extraction series=$mangaId names=${names.size}")
    }

    private fun previousContext(
        context: Context,
        page: ContentPage,
        config: AiConfig,
        overlay: Boolean,
    ): List<Pair<String, String>> {
        val pages = ReaderPageListHolder.pages
        val index = pages.indexOfFirst { it.id == page.id }
        if (index <= 0) return emptyList()
        val chapterId = pages[index].chapterId
        val previous = (index - 1 downTo 0).firstOrNull {
            !pages[it].isChapterBreak && pages[it].chapterId == chapterId
        } ?: return emptyList()
        val store = cache(context)
        val previousId = pages[previous].id
        val aiBlocks = store.read(store.key(previousId, overlay, aiTag(config)))?.first
            ?: store.read(store.key(previousId, !overlay, aiTag(config)))?.first
        if (aiBlocks != null) {
            return aiBlocks.sortedWith(compareBy({ it.top }, { it.left }))
                .takeLast(8)
                .map { it.original to it.translated }
        }
        val fastBlocks = store.read(store.key(previousId, overlay, FAST_TAG))?.first
            ?: store.read(store.key(previousId, !overlay, FAST_TAG))?.first
        return fastBlocks?.sortedWith(compareBy({ it.top }, { it.left }))
            ?.takeLast(8)
            ?.map { it.original to "" }
            ?: emptyList()
    }

    /**
     * The last bubbles of the previous page of this chapter, source text
     * only, from the disk cache: scene context for the free engine, with no
     * extra request. A page that is not translated yet contributes nothing.
     */
    private fun previousFastSources(context: Context, page: ContentPage, overlay: Boolean): List<String> {
        val pages = ReaderPageListHolder.pages
        val index = pages.indexOfFirst { it.id == page.id }
        if (index <= 0) return emptyList()
        val chapterId = pages[index].chapterId
        val previous = (index - 1 downTo 0).firstOrNull {
            !pages[it].isChapterBreak && pages[it].chapterId == chapterId
        } ?: return emptyList()
        val store = cache(context)
        val previousId = pages[previous].id
        val blocks = store.read(store.key(previousId, overlay, FAST_TAG))?.first
            ?: store.read(store.key(previousId, !overlay, FAST_TAG))?.first
            ?: return emptyList()
        return blocks.sortedWith(compareBy({ it.top }, { it.left }))
            .takeLast(4)
            .map { it.original }
    }

    /**
     * The chapter's one suspicious-only review, after the last page and
     * before packing, so the CBZ carries the fixed bubbles. Only pages a
     * fix actually changed are redrawn, from their own image and stored
     * blocks; a page whose image or blocks cannot be had keeps the
     * translation it already has. Nothing here may fail the chapter.
     */
    private suspend fun applyChapterReview(
        context: Context,
        loader: PageLoader,
        pages: List<ContentPage>,
        session: TranslateSession,
        overlay: Boolean,
    ) {
        val fixes = try {
            session.reviewCollected(
                TranslateSettings.sourceLanguage(context),
                TranslateSettings.TARGET_LANGUAGE,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            TranslateStore.record("r62 review skipped: ${e.message ?: e::class.java.simpleName}")
            return
        }
        for ((pageId, pageFixes) in fixes) {
            val page = pages.firstOrNull { it.id == pageId } ?: continue
            var bitmap: Bitmap? = null
            try {
                val store = cache(context)
                val key = store.key(pageId, overlay, FAST_TAG)
                val stored = store.read(key)?.first ?: continue
                val bySource = pageFixes.associate { it.first.source to it.second }
                val updated = stored.map { block ->
                    val fix = bySource[block.original.trim()]
                    if (fix == null) {
                        block
                    } else {
                        val guarded = TranslateTextCleanup.guardOutput(block.original, fix)
                        if (guarded.isBlank()) block else block.copy(translated = guarded)
                    }
                }.toMutableList()
                // A bubble the free engine left blank was never stored.
                for ((item, fix) in pageFixes) {
                    val block = item.block ?: continue
                    if (updated.any { it.original.trim() == item.source }) continue
                    val guarded = TranslateTextCleanup.guardOutput(item.source, fix)
                    if (guarded.isNotBlank()) updated.add(block.copy(translated = guarded))
                }
                if (updated == stored) continue
                bitmap = loadBitmap(context, loader, page) ?: continue
                publish(
                    context,
                    bitmap,
                    pageId,
                    updated.sortedWith(compareBy({ it.top }, { it.left })),
                    overlay,
                    key,
                    TranslateStore.mutable(pageId),
                    "r62 review",
                    pinned = true,
                    stamp = newPageStamp(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                TranslateStore.record(
                    "r62 review page=$pageId kept as it was: " +
                        (e.message ?: e::class.java.simpleName),
                )
            } finally {
                bitmap?.let { if (!it.isRecycled) it.recycle() }
            }
        }
    }


    /**
     * r69: a webtoon chapter is one long strip cut into slices, and the cut
     * can fall through a bubble -- through its first line, on Ahmed's
     * Korean box. Each page alone then reads half a sentence and leaves
     * the other half's lettering showing, however good the grouping is,
     * because the neighbour was never seen. This pass runs after the
     * chapter review and before packing: only boundaries a cut may have
     * hurt are read once more, as one small crop across the cut, with the
     * unchanged OCR, grouping, translation and renderer. A block from
     * that crop is kept only when it really crosses the cut, so a bubble
     * that merely sits near an edge keeps its page's own reading exactly.
     * The pair is drawn stitched and sliced back at the original heights,
     * so the bubble is the r65 bubble, whole; storage, offline reading
     * and page order never see a different page. Nothing here may fail
     * the chapter: any boundary that cannot be repaired keeps r65.
     */
    private suspend fun repairCutBoundaries(
        context: Context,
        loader: PageLoader,
        pages: List<ContentPage>,
        session: TranslateSession,
        overlay: Boolean,
        touched: Set<Long>,
        config: AiConfig? = null,
    ) {
        var upper: Bitmap? = null
        var upperIndex = -1
        var triggered = 0
        var repaired = 0
        try {
            for (i in 0 until pages.size - 1) {
                if (pages[i].id !in touched && pages[i + 1].id !in touched) continue
                var lower: Bitmap? = null
                try {
                    if (upperIndex != i) {
                        upper?.let { if (!it.isRecycled) it.recycle() }
                        upper = loadBitmap(context, loader, pages[i])
                        upperIndex = i
                    }
                    lower = loadBitmap(context, loader, pages[i + 1])
                    val first = upper
                    val second = lower
                    if (first != null && second != null &&
                        !first.isRecycled && !second.isRecycled
                    ) {
                        val outcome = repairOneBoundary(
                            context, pages[i], pages[i + 1], first, second,
                            session, overlay, i, config,
                        )
                        if (outcome >= 1) triggered++
                        if (outcome >= 2) repaired++
                    }
                } catch (e: CancellationException) {
                    lower?.let { if (!it.isRecycled) it.recycle() }
                    throw e
                } catch (e: Throwable) {
                    TranslateStore.timing(
                        "r69 boundary=$i kept as it was: " +
                            (e.message ?: e::class.java.simpleName),
                    )
                }
                // The lower page is the next pair's upper page, read once.
                if (lower != null) {
                    upper?.let { if (!it.isRecycled && it !== lower) it.recycle() }
                    upper = lower
                    upperIndex = i + 1
                }
            }
        } finally {
            upper?.let { if (!it.isRecycled) it.recycle() }
        }
        TranslateStore.record(
            "r69 boundaries triggered=$triggered repaired=$repaired of ${pages.size - 1}",
        )
    }

    /** 0 = not triggered, 1 = read across the cut, 2 = a bubble was made whole. */
    private suspend fun repairOneBoundary(
        context: Context,
        pageA: ContentPage,
        pageB: ContentPage,
        bitmapA: Bitmap,
        bitmapB: Bitmap,
        session: TranslateSession,
        overlay: Boolean,
        index: Int,
        config: AiConfig? = null,
    ): Int {
        // One strip cut in slices: same width, or the pages are not one strip.
        if (bitmapA.width != bitmapB.width) return 0
        val width = bitmapA.width
        val heightA = bitmapA.height
        val heightB = bitmapB.height
        if (width < 200 || heightA < 200 || heightB < 200) return 0
        if (width.toLong() * (heightA + heightB) > 12_000_000L) return 0
        val store = cache(context)
        // The form this page is read in: the AI page when the AI is on, the free
        // page otherwise. Repairing the other form would be invisible, because
        // hydrate shows this one and this one only.
        val tag = config?.let { aiTag(it) } ?: FAST_TAG
        val keyA = store.key(pageA.id, overlay, tag)
        val keyB = store.key(pageB.id, overlay, tag)
        // An archived page is Ahmed's finished chapter, never redrawn here.
        if (store.isArchivedKey(keyA) || store.isArchivedKey(keyB)) return 0
        // A page with neither blocks nor a no-text mark failed its own run:
        // writing a bridge-only page over it would hide the rest forever.
        val blocksA = store.read(keyA)?.first
            ?: if (store.hasNoText(pageA.id)) emptyList() else return 0
        val blocksB = store.read(keyB)?.first
            ?: if (store.hasNoText(pageB.id)) emptyList() else return 0
        if (!blocksNearCut(blocksA, blocksB, width, heightA, heightB) &&
            !inkAcrossCut(bitmapA, bitmapB)
        ) {
            return 0
        }
        // This repair's ownership of both pages, taken before the read across the
        // cut: a page run that starts after this point wins and is not overwritten.
        val stamp = newPageStamp()

        // One crop across the cut, small enough that the page engine reads
        // it as a single tile: its tiles are planned at 1080 wide and at
        // most 1600 tall, and a tile seam must never replace the page cut.
        val maxCrop = if (width <= 1080) 1550 else 1550 * width / 1080
        val side = minOf((width * 0.80f).toInt(), maxCrop / 2)
        val up = minOf(side, heightA)
        val down = minOf(side, heightB)
        if (up < 80 || down < 80) return 1
        val crop = Bitmap.createBitmap(width, up + down, Bitmap.Config.ARGB_8888)
        val read = try {
            val canvas = Canvas(crop)
            canvas.drawBitmap(bitmapA, 0f, -(heightA - up).toFloat(), null)
            canvas.drawBitmap(bitmapB, 0f, up.toFloat(), null)
            engine.bubbleDetector = detectorFor(context)
            engine.read(crop, TranslateSettings.sourceLanguage(context))
        } finally {
            if (!crop.isRecycled) crop.recycle()
        }
        // From here every box is pixels of the stitched pair, cut at heightA.
        val cropTop = (heightA - up).toFloat()
        val cropHeight = (up + down).toFloat()
        val originals = blocksA.map { toPairPixels(it, width, heightA, 0f) } +
            blocksB.map { toPairPixels(it, width, heightB, heightA.toFloat()) }
        val crossing = read.map { block ->
            block.copy(
                left = block.left * width,
                top = cropTop + block.top * cropHeight,
                right = block.right * width,
                bottom = cropTop + block.bottom * cropHeight,
                lineHeight = block.lineHeight * cropHeight,
                lineGap = block.lineGap * cropHeight,
            )
        }.filter { block ->
            // Really across the cut, whole inside the crop, and a bubble
            // rather than a strip of artwork. A block touching the crop's
            // own edge may be truncated by it, so it is never trusted.
            block.top < heightA - 4f && block.bottom > heightA + 4f &&
                block.top > cropTop + 12f &&
                block.bottom < cropTop + cropHeight - 12f &&
                block.width >= 12f && block.height >= 12f &&
                block.height <= width * 1.40f &&
                block.original.count { it.isLetter() } >= 2 &&
                // No page block it would replace may reach far past it:
                // that reading knows lines this crop did not, and losing
                // them would be worse than the split.
                originals.none { other ->
                    overlapShareOfSmaller(block, other) > 0.20f &&
                        (other.top < block.top - width * 0.10f ||
                            other.bottom > block.bottom + width * 0.10f)
                }
        }
        if (crossing.isEmpty()) {
            TranslateStore.timing("r69 boundary=$index triggered, nothing crosses")
            return 1
        }
        // Only the new bubbles are translated, through the page's own free
        // path. No page id: this is not a page, and the chapter session
        // must not lose a real page's context or doubts to it.
        val whole = translateCrossing(context, config, crossing, session)
            .filter { it.translated.isNotBlank() }
        if (whole.isEmpty()) {
            TranslateStore.timing("r69 boundary=$index crossing untranslated, kept")
            return 1
        }
        fun replaced(block: TranslateBlock, height: Int, offset: Float): Boolean {
            val pixels = toPairPixels(block, width, height, offset)
            return whole.any { overlapShareOfSmaller(it, pixels) > 0.20f }
        }
        val keptA = blocksA.filter { !replaced(it, heightA, 0f) }
        val keptB = blocksB.filter { !replaced(it, heightB, heightA.toFloat()) }

        // r81: one page hosts the whole bubble and the other keeps none of it, so
        // nothing is ever drawn across the seam. When no page can hold it whole,
        // today's stitched split below still runs: the line is never dropped.
        if (whole.size != 1) {
            TranslateStore.timing("r81 boundary=$index ${whole.size} bubbles cross, split kept")
        } else {
            val host = chooseHost(context, whole.first(), width, heightA, heightB, bitmapA, bitmapB)
            if (host != null) {
                if (newerWriter(pageA.id, stamp) || newerWriter(pageB.id, stamp)) {
                    TranslateStore.timing("r81 boundary=$index whole skipped, a newer run owns it")
                    return 1
                }
                drawWholeOnOnePage(
                    context, pageA, pageB, bitmapA, bitmapB, width, heightA, heightB,
                    keptA, keptB, whole.first(), host, keyA, keyB, overlay, index,
                )
                pageStamps[pageA.id] = stamp
                pageStamps[pageB.id] = stamp
                return 2
            }
        }
        if (newerWriter(pageA.id, stamp) || newerWriter(pageB.id, stamp)) {
            TranslateStore.timing("r81 boundary=$index split skipped, a newer run owns it")
            return 1
        }
        // The whole bubble is stored on both pages, each in its own
        // coordinates, so it can reach past the edge (below 0 or past 1):
        // either page redrawn alone still knows the bubble entire.
        val newA = (keptA + whole.map { fromPairPixels(it, width, heightA, 0f) })
            .sortedWith(compareBy({ it.top }, { it.left }))
        val newB = (keptB + whole.map {
            fromPairPixels(it, width, heightB, heightA.toFloat())
        }).sortedWith(compareBy({ it.top }, { it.left }))

        val total = heightA + heightB
        val stitched = Bitmap.createBitmap(width, total, Bitmap.Config.ARGB_8888)
        var rendered: Bitmap? = null
        try {
            val canvas = Canvas(stitched)
            canvas.drawBitmap(bitmapA, 0f, 0f, null)
            canvas.drawBitmap(bitmapB, 0f, heightA.toFloat(), null)
            val pairBlocks = keptA.map {
                it.copy(top = it.top * heightA / total, bottom = it.bottom * heightA / total)
            } + keptB.map {
                it.copy(
                    top = (heightA + it.top * heightB) / total,
                    bottom = (heightA + it.bottom * heightB) / total,
                )
            } + whole.map {
                it.copy(
                    left = it.left / width,
                    top = it.top / total,
                    right = it.right / width,
                    bottom = it.bottom / total,
                    lineHeight = it.lineHeight / total,
                    lineGap = it.lineGap / total,
                )
            }
            val style = TranslateSettings.renderStyle(context)
            // The unmodified r65 renderer, on the pair as one page.
            val drawn = TranslateRenderer.render(
                stitched,
                pairBlocks,
                overlay,
                TranslateSettings.typeface(context),
                TranslateSettings.sizeScale(context),
                TranslateSettings.isBold(context),
            ).first
            rendered = drawn
            val imageA = Bitmap.createBitmap(drawn, 0, 0, width, heightA)
            val imageB = Bitmap.createBitmap(drawn, 0, heightA, width, heightB)
            try {
                val uriA = store.write(keyA, newA, imageA, pinned = true, renderStyle = style)
                val uriB = store.write(keyB, newB, imageB, pinned = true, renderStyle = style)
                pageStamps[pageA.id] = stamp
                pageStamps[pageB.id] = stamp
                TranslateStore.set(pageA.id, TranslateState.Done(newA, uriA))
                TranslateStore.set(pageB.id, TranslateState.Done(newB, uriB))
            } finally {
                if (!imageA.isRecycled) imageA.recycle()
                if (!imageB.isRecycled) imageB.recycle()
            }
        } finally {
            rendered?.let { if (!it.isRecycled && it !== stitched) it.recycle() }
            if (!stitched.isRecycled) stitched.recycle()
        }
        TranslateStore.timing(
            "r69 boundary=$index repaired bubbles=${whole.size} " +
                "replaced=${blocksA.size - keptA.size}+${blocksB.size - keptB.size}",
        )
        return 2
    }

    /**
     * The crossing bubble, translated once by the engine the page is read in: the
     * AI when the AI page is the one shown, the free path otherwise. A failed AI
     * call returns nothing, which keeps today's split rather than writing free
     * text into a page that is meant to be the AI one.
     */
    private suspend fun translateCrossing(
        context: Context,
        config: AiConfig?,
        crossing: List<TranslateBlock>,
        session: TranslateSession,
    ): List<TranslateBlock> {
        if (config == null) {
            return engine.translateBlocks(
                crossing,
                TranslateSettings.sourceLanguage(context),
                TranslateSettings.TARGET_LANGUAGE,
                session,
                0L,
            )
        }
        return try {
            val answers = ai.translate(
                config,
                crossing.map { it.original },
                title = ReaderPageListHolder.mangaTitle,
            )
            crossing.mapIndexed { index, block ->
                block.copy(
                    translated = TranslateTextCleanup.guardOutput(
                        block.original,
                        answers.getOrNull(index).orEmpty(),
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e.message?.contains("429") == true) pauseAi(context)
            TranslateStore.timing(
                "r81 crossing ai failed, split kept: " +
                    (e.message ?: e::class.java.simpleName),
            )
            emptyList()
        }
    }

    /** The page that can host a whole crossing bubble, and what it will cost there. */
    private class HostChoice(val host: Int, val size: Float, val free: Float)

    /**
     * Which page takes the whole bubble. The block is moved inside a page the way
     * a normal page's block sits inside its page, then that page is asked whether
     * the text lays out there at the slider size or down to the renderer's own
     * floor, and whether covering the box would destroy artwork. Null keeps today's
     * split, which is never worse than what he has now.
     */
    private fun chooseHost(
        context: Context,
        bubble: TranslateBlock,
        width: Int,
        heightA: Int,
        heightB: Int,
        bitmapA: Bitmap,
        bitmapB: Bitmap,
    ): HostChoice? {
        val typeface = TranslateSettings.typeface(context)
        val scale = TranslateSettings.sizeScale(context)
        val bold = TranslateSettings.isBold(context)
        var best: HostChoice? = null
        for (side in 0..1) {
            val height = if (side == 0) heightA else heightB
            val offset = if (side == 0) 0f else heightA.toFloat()
            val bitmap = if (side == 0) bitmapA else bitmapB
            val moved = fittedBlock(bubble, width, height, offset)
            val rect = RectF(
                moved.left * width,
                moved.top * height,
                moved.right * width,
                moved.bottom * height,
            )
            if (rect.width() < 12f || rect.height() < 12f) continue
            val fill = TranslateRenderer.containerColor(bitmap, rect)
            val free = freeShare(bitmap, rect, fill)
            val size = TranslateRenderer.fitSize(
                bubble.translated, rect, typeface, scale, bold, fill, width, height,
            )
            TranslateStore.timing(
                "r81 host page=$side free=${(free * 100).roundToInt()}% " +
                    "size=${size?.roundToInt()} " +
                    "rect=${rect.left.roundToInt()},${rect.top.roundToInt()}," +
                    "${rect.right.roundToInt()},${rect.bottom.roundToInt()}",
            )
            if (size == null || free < HOST_FREE_SHARE) continue
            val current = best
            val better = current == null ||
                free > current.free + 0.05f ||
                (kotlin.math.abs(free - current.free) <= 0.05f && size > current.size)
            if (better) best = HostChoice(side, size, free)
        }
        return best
    }

    /** [block] moved into [height]'s page so its box sits wholly inside that page. */
    private fun fittedBlock(
        block: TranslateBlock,
        width: Int,
        height: Int,
        offset: Float,
    ): TranslateBlock {
        val moved = fromPairPixels(block, width, height, offset)
        val shift = when {
            moved.top < 0f -> -moved.top
            moved.bottom > 1f -> 1f - moved.bottom
            else -> 0f
        }
        return if (shift == 0f) {
            moved
        } else {
            moved.copy(top = moved.top + shift, bottom = moved.bottom + shift)
        }
    }

    /**
     * Share of [rect] that is the container's own colour or lettering on it. A page
     * whose box is mostly artwork is not a host: covering it would paint the drawing
     * out, which is worse than a bubble split at the seam.
     */
    private fun freeShare(bitmap: Bitmap, rect: RectF, container: Int): Float {
        val left = rect.left.toInt().coerceIn(0, bitmap.width - 1)
        val top = rect.top.toInt().coerceIn(0, bitmap.height - 1)
        val right = rect.right.toInt().coerceIn(left + 1, bitmap.width)
        val bottom = rect.bottom.toInt().coerceIn(top + 1, bitmap.height)
        val red = Color.red(container)
        val green = Color.green(container)
        val blue = Color.blue(container)
        val light = (red + green + blue) / 3 > 128
        val step = maxOf(2, (right - left) / 80)
        var free = 0
        var total = 0
        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                val pixel = bitmap.getPixel(x, y)
                val near = kotlin.math.abs(Color.red(pixel) - red) <= 40 &&
                    kotlin.math.abs(Color.green(pixel) - green) <= 40 &&
                    kotlin.math.abs(Color.blue(pixel) - blue) <= 40
                if (near || inkPixel(pixel, light)) free++
                total++
                x += step
            }
            y += step
        }
        return if (total == 0) 0f else free.toFloat() / total
    }

    /**
     * The whole bubble on one page, and the other page's fragment covered in the
     * container's colour with nothing drawn on it. No block is ever drawn across
     * the seam, so the page gap between two pages stops mattering.
     */
    private fun drawWholeOnOnePage(
        context: Context,
        pageA: ContentPage,
        pageB: ContentPage,
        bitmapA: Bitmap,
        bitmapB: Bitmap,
        width: Int,
        heightA: Int,
        heightB: Int,
        keptA: List<TranslateBlock>,
        keptB: List<TranslateBlock>,
        bubble: TranslateBlock,
        host: HostChoice,
        keyA: String,
        keyB: String,
        overlay: Boolean,
        index: Int,
    ) {
        val store = cache(context)
        val style = TranslateSettings.renderStyle(context)
        val typeface = TranslateSettings.typeface(context)
        val scale = TranslateSettings.sizeScale(context)
        val bold = TranslateSettings.isBold(context)
        val hostIsA = host.host == 0
        val hostBitmap = if (hostIsA) bitmapA else bitmapB
        val otherBitmap = if (hostIsA) bitmapB else bitmapA
        val hostHeight = if (hostIsA) heightA else heightB
        val hostOffset = if (hostIsA) 0f else heightA.toFloat()
        val otherHeight = if (hostIsA) heightB else heightA
        val otherOffset = if (hostIsA) heightA.toFloat() else 0f
        val hostPage = if (hostIsA) pageA else pageB
        val otherPage = if (hostIsA) pageB else pageA
        val hostKey = if (hostIsA) keyA else keyB
        val otherKey = if (hostIsA) keyB else keyA
        val hostBlocks = (
            (if (hostIsA) keptA else keptB) + fittedBlock(bubble, width, hostHeight, hostOffset)
            ).sortedWith(compareBy({ it.top }, { it.left }))
        val otherBlocks = if (hostIsA) keptB else keptA
        // The fragment's own box on the page that no longer draws it.
        val fragment = fromPairPixels(bubble, width, otherHeight, otherOffset).let { block ->
            block.copy(
                top = block.top.coerceIn(0f, 1f),
                bottom = block.bottom.coerceIn(0f, 1f),
            )
        }
        val fragmentRect = RectF(
            fragment.left * width,
            fragment.top * otherHeight,
            fragment.right * width,
            fragment.bottom * otherHeight,
        )
        val pad = maxOf(4f, minOf(fragmentRect.width(), fragmentRect.height()) * 0.06f)
        val covered = TranslateRenderer.coverFragment(otherBitmap, fragmentRect, pad)
        var drawnHost: Bitmap? = null
        var drawnOther: Bitmap? = null
        try {
            drawnHost = TranslateRenderer.render(
                hostBitmap, hostBlocks, overlay, typeface, scale, bold,
            ).first
            drawnOther = TranslateRenderer.render(
                covered, otherBlocks, overlay, typeface, scale, bold,
            ).first
            val uriHost = store.write(hostKey, hostBlocks, drawnHost, pinned = true, renderStyle = style)
            val uriOther = store.write(otherKey, otherBlocks, drawnOther, pinned = true, renderStyle = style)
            TranslateStore.set(hostPage.id, TranslateState.Done(hostBlocks, uriHost))
            TranslateStore.set(otherPage.id, TranslateState.Done(otherBlocks, uriOther))
            TranslateStore.timing(
                "r81 boundary=$index whole page=${hostPage.id} " +
                    "size=${host.size.roundToInt()} free=${(host.free * 100).roundToInt()}% " +
                    "covered=${otherPage.id}",
            )
        } finally {
            drawnHost?.let { if (!it.isRecycled && it !== hostBitmap) it.recycle() }
            drawnOther?.let { if (!it.isRecycled && it !== covered) it.recycle() }
            if (covered !== otherBitmap && !covered.isRecycled) covered.recycle()
        }
    }

    private fun toPairPixels(
        block: TranslateBlock,
        width: Int,
        height: Int,
        offset: Float,
    ): TranslateBlock = block.copy(
        left = block.left * width,
        top = offset + block.top * height,
        right = block.right * width,
        bottom = offset + block.bottom * height,
        lineHeight = block.lineHeight * height,
        lineGap = block.lineGap * height,
    )

    private fun fromPairPixels(
        block: TranslateBlock,
        width: Int,
        height: Int,
        offset: Float,
    ): TranslateBlock = block.copy(
        left = block.left / width,
        top = (block.top - offset) / height,
        right = block.right / width,
        bottom = (block.bottom - offset) / height,
        lineHeight = block.lineHeight / height,
        lineGap = block.lineGap / height,
    )

    private fun overlapShareOfSmaller(a: TranslateBlock, b: TranslateBlock): Float {
        val w = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val h = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (w <= 0f || h <= 0f) return 0f
        val smaller = minOf(a.width * a.height, b.width * b.height)
        return if (smaller > 0f) w * h / smaller else 0f
    }

    /**
     * Whether the pages' own blocks say a bubble may be cut here: text
     * hard against either edge, or text on both sides close enough across
     * the cut, and lined up, to be one bubble's lines. A block already
     * made whole at the other edge never triggers its neighbour.
     */
    private fun blocksNearCut(
        blocksA: List<TranslateBlock>,
        blocksB: List<TranslateBlock>,
        width: Int,
        heightA: Int,
        heightB: Int,
    ): Boolean {
        val above = blocksA.filter { it.bottom <= 1.001f }
        val below = blocksB.filter { it.top >= -0.001f }
        if (above.any { (1f - it.bottom) * heightA <= width * 0.07f }) return true
        if (below.any { it.top * heightB <= width * 0.07f }) return true
        for (a in above) {
            for (b in below) {
                val gap = (1f - a.bottom) * heightA + b.top * heightB
                val overlap = minOf(a.right, b.right) - maxOf(a.left, b.left)
                if (gap >= -8f && gap <= width * 0.20f && overlap > 0f) return true
            }
        }
        return false
    }

    /**
     * Lettering cut through, seen in the edge rows themselves: a flat
     * light or flat dark run continuing across the cut -- a bubble's
     * inside, or the gutter a box sits on -- with real ink against it in
     * the last rows of one page and the first rows of the next. Artwork
     * crosses a cut too, but it is not flat on both sides with ink hard
     * against both edges. On Ahmed's chapter this fires on 28 of 302
     * cuts, his Korean box among them, and the crop read then decides:
     * only a block that really crosses changes anything.
     */
    private fun inkAcrossCut(bitmapA: Bitmap, bitmapB: Bitmap): Boolean {
        val width = bitmapA.width
        val rows = 10
        val stripA = IntArray(width * rows)
        val stripB = IntArray(width * rows)
        bitmapA.getPixels(stripA, 0, width, 0, bitmapA.height - rows, width, rows)
        bitmapB.getPixels(stripB, 0, width, 0, 0, width, rows)
        val inkFloor = maxOf(16, 32 * width / 690)
        for (light in booleanArrayOf(true, false)) {
            val flatA = IntArray(width)
            val flatB = IntArray(width)
            val inkA = IntArray(width)
            val inkB = IntArray(width)
            for (row in 0 until rows) {
                for (x in 0 until width) {
                    val a = stripA[row * width + x]
                    val b = stripB[row * width + x]
                    if (flatPixel(a, light)) flatA[x]++
                    if (flatPixel(b, light)) flatB[x]++
                    if (row >= rows - 4 && inkPixel(a, light)) inkA[x]++
                    if (row < 4 && inkPixel(b, light)) inkB[x]++
                }
            }
            // Runs of columns flat on both sides, small gaps -- lettering,
            // a border -- bridged, exactly as measured on the chapter.
            val gap = maxOf(16, (width * 0.07f).toInt())
            var start = -1
            var last = -1
            fun runHolds(from: Int, to: Int): Boolean {
                if (from < 0 || to - from + 1 < width * 0.13f) return false
                var flat = 0
                var first = 0
                var second = 0
                for (x in from..to) {
                    flat += flatA[x] + flatB[x]
                    if (x >= from + 6 && x < to - 5) {
                        first += inkA[x]
                        second += inkB[x]
                    }
                }
                return flat.toFloat() / (20f * (to - from + 1)) >= 0.62f &&
                    first >= inkFloor && second >= inkFloor
            }
            for (x in 0 until width) {
                if (flatA[x] >= 5 && flatB[x] >= 5) {
                    if (start < 0) {
                        start = x
                    } else if (x - last > gap) {
                        if (runHolds(start, last)) return true
                        start = x
                    }
                    last = x
                }
            }
            if (runHolds(start, last)) return true
        }
        return false
    }

    private fun flatPixel(pixel: Int, light: Boolean): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return if (light) minOf(r, g, b) >= 232 else maxOf(r, g, b) <= 38
    }

    private fun inkPixel(pixel: Int, light: Boolean): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return if (light) maxOf(r, g, b) <= 150 else minOf(r, g, b) >= 170
    }

    /**
     * The translated page if it is already on the disk, without any network. When the
     * page id form differs from the one the translation was stored under (a downloaded
     * chapter opened offline carries local page ids), [chapterId] + [index] find the
     * same page's translation in its chapter archive.
     */
    fun hydrate(
        context: Context,
        pageId: Long,
        chapterId: Long = 0L,
        index: Int = -1,
    ): TranslateState {
        val current = TranslateStore.mutable(pageId).value
        if (current is TranslateState.Done) {
            if (current.imageUri.isReadable()) return current
            // The file behind a remembered translation went missing: forget it and fall back to
            // the original page. A translation must never stop a chapter from opening.
            TranslateStore.mutable(pageId).value = TranslateState.Idle
            TranslateStore.record("stale translation page=$pageId dropped")
        }
        if (!TranslateSettings.isEnabled(context)) return current
        val overlay = TranslateSettings.isOverlayBackground(context)
        val store = cache(context)
        val config = aiConfig(context)
        // The AI page wins over the fast one when both are stored for this page.
        if (config != null) {
            val aiKey = store.key(pageId, overlay, aiTag(config))
            // Exactly like the fast page below: an AI page from an older
            // translation layer retranslates. Checking only garble here is
            // how a pre-fix AI page was shown forever, however often the
            // chapter was deleted and translated again.
            store.read(aiKey)?.takeUnless {
                !store.isArchivedKey(aiKey) &&
                    (TranslateTextCleanup.isStale(it.first) || !store.isTranslationCurrent(aiKey))
            }?.let { hit ->
                val done = TranslateState.Done(hit.first, hit.second)
                TranslateStore.set(pageId, done)
                TranslateStore.record("cache hit page=$pageId ai")
                return done
            }
        }
        // r82: in AI mode a stored free page is not shown in place of the AI page,
        // and a packed free chapter is not served either. The page runs the AI.
        if (isAiMode(context)) {
            TranslateStore.record("cache miss page=$pageId ai only")
            return current
        }
        val fastKey = store.key(pageId, overlay, FAST_TAG)
        // A loose page stored with garbled fragments retranslates instead of
        // hydrating; an archived chapter page is the user's and stays as drawn.
        val hit = store.read(fastKey)?.takeUnless {
            !store.isArchivedKey(fastKey) &&
                (TranslateTextCleanup.isStale(it.first) || !store.isTranslationCurrent(fastKey))
        }
        if (hit != null) {
            val done = TranslateState.Done(hit.first, hit.second)
            TranslateStore.set(pageId, done)
            TranslateStore.record("cache hit page=$pageId fast")
            return done
        }
        if (chapterId != 0L && index >= 0) {
            val key = store.keyAt(chapterId, index)
            val archived = key?.let { store.read(it) }
            if (archived != null) {
                val done = TranslateState.Done(archived.first, archived.second)
                TranslateStore.set(pageId, done)
                TranslateStore.record(
                    "cache hit chapter=$chapterId index=$index page=$pageId by-order",
                )
                return done
            }
            TranslateStore.record(
                "cache miss chapter=$chapterId index=$index page=$pageId key=${key != null}",
            )
        }
        return current
    }

    /** Reuses saved translations on reopen after a font or size change, including offline. */
    suspend fun refreshSavedDrawing(context: Context, pageId: Long, original: Uri) = withContext(Dispatchers.IO) {
        if (autoPaused || !TranslateSettings.isEnabled(context)) return@withContext
        val overlay = TranslateSettings.isOverlayBackground(context)
        val store = cache(context)
        val aiKey = aiConfig(context)?.let { store.key(pageId, overlay, aiTag(it)) }
        val fastKey = store.key(pageId, overlay, FAST_TAG)
        val key = aiKey?.takeIf { store.isTranslationCurrent(it) && store.read(it) != null }
            ?: fastKey
        if (store.isArchivedKey(key) || store.isRenderCurrent(key)) return@withContext
        val hit = store.read(key) ?: return@withContext
        if (hit.first.isEmpty()) return@withContext
        if (hit.first.any { it.top < 0f || it.bottom > 1f }) return@withContext
        val source = decode(context, original) ?: return@withContext
        try {
            val style = TranslateSettings.renderStyle(context)
            val (image, _) = TranslateRenderer.render(
                source, hit.first, overlay, TranslateSettings.typeface(context), TranslateSettings.sizeScale(context),
                TranslateSettings.isBold(context),
            )
            try {
                if (TranslateSettings.renderStyle(context) == style) {
                    val uri = store.write(key, hit.first, image, pinned = store.isPinned(key), renderStyle = style)
                    TranslateStore.set(pageId, TranslateState.Done(hit.first, uri))
                }
            } finally {
                if (image !== source) image.recycle()
            }
        } finally {
            source.recycle()
        }
    }

    /** The uri the reader should draw for this page, translated when we have it and it is readable. */
    fun translatedUri(
        context: Context,
        pageId: Long,
        chapterId: Long = 0L,
        index: Int = -1,
    ): Uri? {
        if (autoPaused || !TranslateSettings.isEnabled(context)) return null
        val done = hydrate(context, pageId, chapterId, index) as? TranslateState.Done
            ?: return null
        if (done.imageUri.isReadable()) return done.imageUri
        TranslateStore.mutable(pageId).value = TranslateState.Idle
        TranslateStore.record("stale translation page=$pageId dropped")
        return null
    }

    /** Whether a translated file is still there, for the reader pipeline to check. */
    fun isUriReadable(uri: Uri): Boolean = uri.isReadable()

    private fun Uri.isReadable(): Boolean = runCatching {
        if (scheme != "file") return@runCatching true
        val path = path ?: return@runCatching false
        File(path).isFile
    }.getOrDefault(true)

    /**
     * Restores a chapter's mark from pages that are already stored, without translating anything.
     * Used once after an update, so a chapter translated before the fix shows as translated again.
     */
    fun rebuildChapter(context: Context, chapterId: Long, pageIds: List<Long>) {
        if (pageIds.isEmpty()) return
        val store = cache(context)
        val found = pageIds.count { store.findKey(it) != null }
        if (found == 0) return
        store.writeManifest(chapterId, pageIds)
        store.writeOrder(chapterId, pageIds)
        if (found == pageIds.size) {
            for (pageId in pageIds) {
                store.findKey(pageId)?.let(store::promote)
            }
            store.markChapterDone(chapterId, pageIds.size)
            ChapterTranslationStatus.set(
                chapterId,
                ChapterTranslationStatus.Status(
                    ChapterTranslationStatus.State.DONE,
                    pageIds.size,
                    pageIds.size,
                ),
            )
        } else {
            ChapterTranslationStatus.set(
                chapterId,
                ChapterTranslationStatus.Status(
                    ChapterTranslationStatus.State.PARTIAL,
                    found,
                    pageIds.size,
                ),
            )
        }
        TranslateStore.record("rebuild chapter=$chapterId $found/${pageIds.size}")
    }

    /**
     * Every AI key tag a stored page can still be read under: the current
     * tag for both providers and for the chosen and default models, whether
     * or not an AI engine is selected right now. Older tag versions hash to
     * keys nothing reads any more.
     */
    private fun storedAiTags(context: Context): List<String> {
        val models = setOf(
            TranslateSettings.aiModel(context),
            TranslateSettings.DEFAULT_GEMINI_MODEL,
            TranslateSettings.DEFAULT_OPENAI_MODEL,
        )
        return AiProvider.values().flatMap { provider ->
            models.map { model -> "ai8:${provider.name.lowercase()}:$model" }
        }
    }

    /** Forgets one chapter's translation, so it can be translated again from scratch. */
    fun clearChapter(context: Context, chapterId: Long) {
        val store = cache(context)
        val pages = store.chapterPageIds(chapterId)
        val removed = store.clearChapter(chapterId, storedAiTags(context))
        // The files are gone, so the remembered states go too: a Done kept
        // in memory made the re-run skip the page, and a Done under a local
        // offline page id can point at an extract that no longer exists.
        for (pageId in pages) TranslateStore.set(pageId, TranslateState.Idle)
        for ((pageId, state) in TranslateStore.all()) {
            if (state is TranslateState.Done && !state.imageUri.isReadable()) {
                TranslateStore.set(pageId, TranslateState.Idle)
            }
        }
        ChapterTranslationStatus.clear(chapterId)
        TranslateStore.record("chapter cleared chapter=$chapterId pages=$removed")
        TranslateNotice.show(context, "Chapter translation cleared")
    }

    fun submit(context: Context, loader: PageLoader, page: ContentPage, force: Boolean = false) {
        this.loader = loader
        if (!TranslateSettings.isEnabled(context)) return
        if (autoPaused && !force) return
        if (!force && !isOnline(context)) {
            // Offline there is nothing to translate with: show what is on disk and
            // leave the state alone, instead of a doomed run ending in failure over
            // a page whose translation may already be stored.
            hydrate(context, page.id)
            return
        }
        val state = TranslateStore.mutable(page.id)
        val current = state.value
        if (!force && current is TranslateState.Loading) return
        if (!force && (current is TranslateState.Done || current is TranslateState.Skipped)) {
            // Already stored, from this session or an earlier one: its cut
            // boundaries may never have been checked page by page.
            scheduleBoundaryRepair(context, loader, page)
            return
        }
        if (jobs[page.id]?.isActive == true) return
        state.value = TranslateState.Loading
        TranslateStore.record("request page=${page.id} engine=${TranslateSettings.engine(context)}")
        val job = scope.launch {
            try {
                withTimeout(PAGE_TIMEOUT_MS) {
                    runPage(context, loader, page, force, state, pinned = false)
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                state.value = TranslateState.Idle
                TranslateStore.record("page timeout page=${page.id}")
            } finally {
                settle(state)
                // The page has landed: its cut boundaries are checked beside it,
                // off this call, the way a chapter run checks them.
                if (state.value is TranslateState.Done || state.value is TranslateState.Skipped) {
                    scheduleBoundaryRepair(context, loader, page)
                }
            }
        }
        jobs[page.id] = job
    }

    /**
     * The two cut boundaries beside [page], repaired after it lands and never in
     * front of the reader: the pair above it and the pair below it, once each per
     * session. Cheap when nothing crosses, and a boundary whose neighbour is not
     * stored yet is left for that neighbour's own finish to pick up. Nothing here
     * is awaited by [submit].
     */
    private fun scheduleBoundaryRepair(context: Context, loader: PageLoader, page: ContentPage) {
        if (!TranslateSettings.isEnabled(context)) return
        val pages = ReaderPageListHolder.pages
        if (pages.isEmpty()) return
        val index = pages.indexOfFirst { it.id == page.id }
        if (index < 0) return
        val upper = pages.getOrNull(index - 1)
        val lower = pages.getOrNull(index + 1)
        if (upper == null && lower == null) return
        scope.launch {
            upper?.let { repairPair(context, loader, it.toContentPage(), page, index - 1) }
            lower?.let { repairPair(context, loader, page, it.toContentPage(), index) }
        }
    }

    private suspend fun repairPair(
        context: Context,
        loader: PageLoader,
        pageA: ContentPage,
        pageB: ContentPage,
        index: Int,
    ) {
        val pair = "${pageA.id}|${pageB.id}"
        if (!boundaryChecked.add(pair)) return
        var first: Bitmap? = null
        var second: Bitmap? = null
        try {
            first = loadBitmap(context, loader, pageA) ?: return
            second = loadBitmap(context, loader, pageB) ?: return
            val overlay = TranslateSettings.isOverlayBackground(context)
            val config = aiConfig(context)
            val session = TranslateSession(
                context,
                mangaId = TranslateSettings.currentMangaId(context),
                sourceLanguage = TranslateSettings.sourceLanguage(context),
                title = ReaderPageListHolder.mangaTitle,
                immediateReview = config == null,
            )
            val outcome = repairOneBoundary(
                context, pageA, pageB, first, second, session, overlay, index, config,
            )
            // Nothing crossed, or the neighbour's form is not stored yet: the
            // neighbour's own finish schedules this pair again.
            if (outcome == 0) boundaryChecked.remove(pair)
        } catch (e: CancellationException) {
            boundaryChecked.remove(pair)
            throw e
        } catch (e: Throwable) {
            TranslateStore.timing(
                "r81 boundary=$index kept as it was: " +
                    (e.message ?: e::class.java.simpleName),
            )
        } finally {
            first?.let { if (!it.isRecycled) it.recycle() }
            second?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private suspend fun runPage(
        context: Context,
        loader: PageLoader,
        page: ContentPage,
        force: Boolean,
        state: MutableStateFlow<TranslateState>,
        pinned: Boolean,
        fastOnly: Boolean = false,
        reuseBlocks: List<TranslateBlock>? = null,
        preloaded: Bitmap? = null,
        queued: Boolean = false,
        chapterSession: TranslateSession? = null,
    ) {
        // This run's ownership of the page, taken before anything is read, so a
        // boundary repair that starts later is the one that wins.
        val stamp = newPageStamp()
        val store = cache(context)
        val overlay = TranslateSettings.isOverlayBackground(context)
        val config = if (fastOnly || reuseBlocks != null) null else aiConfig(context)
        // A chapter run brings its own session (one memory, one review).
        // A reader page makes a small one for this title: the free check
        // runs only when no AI page is coming to replace the fast one.
        val session = chapterSession ?: TranslateSession(
            context,
            mangaId = TranslateSettings.currentMangaId(context),
            sourceLanguage = TranslateSettings.sourceLanguage(context),
            title = ReaderPageListHolder.mangaTitle,
            fixedPrevious = previousFastSources(context, page, overlay),
            immediateReview = config == null,
        )
        val mode = if (fastOnly) TranslateEngine.FAST else TranslateSettings.engine(context)
        var bitmap: Bitmap? = null
        val startedAt = System.currentTimeMillis()
        val gate = if (queued) queuePages else readerPages
        var waitMs = 0L
        var fetchMs = 0L
        var ocrMs = 0L
        var translateMs = 0L
        var renderMs = 0L
        try {
            val waitStarted = System.currentTimeMillis()
            gate.withPermit {
                waitMs = System.currentTimeMillis() - waitStarted
                // A fast-only chapter run must produce the fast page it
                // packs: hydrating here could hand it an AI page instead
                // and the chapter would count a page it never stored. Its
                // current fast pages were already checked by the caller.
                if (!force && !fastOnly) {
                    val hit = hydrate(context, page.id) as? TranslateState.Done
                    if (hit != null) {
                        state.value = hit
                        preloaded?.let { if (!it.isRecycled) it.recycle() }
                        return@withPermit
                    }
                }
                // r93: a reader page is read, translated and drawn by the ported r35 pipeline.
                // The chapter pack keeps its own path until it is ported the same way.
                if (reuseBlocks == null) {
                    val ported = runPortedPage(
                        context = context,
                        loader = loader,
                        page = page,
                        state = state,
                        pinned = pinned,
                        mode = mode,
                        config = config,
                        session = session,
                        stamp = stamp,
                        preloaded = preloaded,
                    )
                    if (ported) return@withPermit
                }
                val fetchStarted = System.currentTimeMillis()
                val loaded = preloaded?.takeIf { !it.isRecycled } ?: loadBitmap(context, loader, page)
                fetchMs = System.currentTimeMillis() - fetchStarted
                val page_ = loaded ?: throw IllegalStateException("page image is not available")
                bitmap = page_
                val rawBlocks = reuseBlocks ?: run {
                    val ocrStarted = System.currentTimeMillis()
                    engine.bubbleDetector = detectorFor(context)
                    val read = engine.read(page_, TranslateSettings.sourceLanguage(context), priority = !queued)
                    ocrMs += System.currentTimeMillis() - ocrStarted
                    read
                }
                val blocks = TranslateTextCleanup.dropDuplicateBlocks(engine.dedupe(rawBlocks))
                if (blocks.size != rawBlocks.size) {
                    TranslateStore.record("deduped ${rawBlocks.size}->${blocks.size} page=${page.id}")
                }
                if (blocks.isEmpty()) {
                    // r69: truly empty only. A page whose whole text is one
                    // Hangul syllable or a stat number is a page with text,
                    // not a no-text page settled blank for ever. Draw the
                    // original, do not contact either translator, and
                    // remember it so this page is settled rather than pending.
                    state.value = TranslateState.Skipped
                    store.markNoText(page.id)
                    TranslateStore.record("no text recognised, settled page=${page.id}")
                    return@withPermit
                }

                var fastByOriginal: Map<String, String> = emptyMap()
                if (mode != TranslateEngine.AI) {
                    val fastBlocks = reuseBlocks ?: run {
                        val translateStarted = System.currentTimeMillis()
                        val translatedBlocks = engine.translateBlocks(
                            blocks,
                            TranslateSettings.sourceLanguage(context),
                            TranslateSettings.TARGET_LANGUAGE,
                            session,
                            page.id,
                        )
                        translateMs += System.currentTimeMillis() - translateStarted
                        translatedBlocks
                    }
                    if (fastBlocks.isEmpty()) throw IllegalStateException("no text found on this page")
                    fastByOriginal = fastBlocks.associate { it.original to it.translated }
                    val renderStarted = System.currentTimeMillis()
                    publish(context, page_, page.id, fastBlocks, overlay, store.key(page.id, overlay, FAST_TAG), state, "fast", pinned, stamp)
                    renderMs += System.currentTimeMillis() - renderStarted
                }

                if (config != null) {
                    if (mode == TranslateEngine.AI) {
                        // nothing was drawn yet: the AI answer is the only page
                    }
                    if (System.currentTimeMillis() < aiPausedUntil) {
                        TranslateStore.record("ai skipped page=${page.id} rate limited")
                        if (mode == TranslateEngine.AI) throw IllegalStateException("ai rate limited")
                        settle(state)
                        return@withPermit
                    }
                    val translated = try {
                        val translateStarted = System.currentTimeMillis()
                        ai.translate(
                            config,
                            blocks.map { it.original },
                            previousContext(context, page, config, overlay),
                            ReaderPageListHolder.mangaTitle,
                            glossary = session.glossaryFor(blocks.map { it.original }),
                            positions = blocks.map { MangaReadingOrder.positionHint(it) },
                        ).also {
                            translateMs += System.currentTimeMillis() - translateStarted
                        }
                    } catch (e: Throwable) {
                        TranslateStore.record("ai failed page=${page.id}: ${e.message}")
                        if (e.message?.contains("429") == true) pauseAi(context)
                        if (mode == TranslateEngine.AI) throw e
                        return@withPermit
                    }
                    val aiBlocks = blocks.mapIndexedNotNull { index, block ->
                        val text = translated.getOrNull(index)?.trim().orEmpty()
                        // A bubble the AI left blank keeps its fast translation instead of
                        // reverting to English when the AI page replaces the fast one.
                        // The AI answer gets the same output guardrail as the free
                        // path: garbled Latin fragments and transliterated common
                        // words must not reach the page from either engine.
                        val merged = TranslateTextCleanup.guardOutput(
                            block.original,
                            text.ifBlank { fastByOriginal[block.original].orEmpty() },
                        )
                        if (merged.isBlank()) null else block.copy(translated = merged)
                    }
                    if (aiBlocks.isEmpty()) {
                        // r88: nothing to draw is a page left for later, never a page
                        // locked in Loading where no request can reach it again.
                        TranslateStore.record("ai answered nothing page=${page.id}")
                        settle(state)
                        return@withPermit
                    }
                    val aiRenderStarted = System.currentTimeMillis()
                    publish(
                        context,
                        page_,
                        page.id,
                        aiBlocks,
                        overlay,
                        store.key(page.id, overlay, aiTag(config)),
                        state,
                        "ai ${config.model}",
                        pinned,
                        stamp,
                    )
                    renderMs += System.currentTimeMillis() - aiRenderStarted
                    TranslateStore.record("ai page=${page.id} model=${config.model} bubbles=${aiBlocks.size}")
                    // r84: the first page of a series with no name list asks for one,
                    // once, off this page's slot so it never holds the reader.
                    val nameTexts = aiBlocks.map { it.original }
                    scope.launch { maybeExtractNames(context, nameTexts) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            state.value = TranslateState.Failed(e.message ?: "translation failed")
            TranslateStore.record("failed page=${page.id}: ${e.message ?: e::class.java.simpleName}")
        } finally {
            bitmap?.let { if (!it.isRecycled) it.recycle() }
            jobs.remove(page.id)
            // Where the page's time went, so a slow queue can be read back instead of guessed at.
            TranslateStore.timing(
                "page=${page.id} wait=${waitMs} fetch=${fetchMs} ocr=${ocrMs} tr=${translateMs} " +
                    "render=${renderMs} total=${System.currentTimeMillis() - startedAt}",
            )
        }
    }

    private fun publish(
        context: Context,
        source: Bitmap,
        pageId: Long,
        blocks: List<TranslateBlock>,
        overlay: Boolean,
        key: String,
        state: MutableStateFlow<TranslateState>,
        tag: String,
        pinned: Boolean,
        stamp: Long,
    ) {
        if (newerWriter(pageId, stamp)) {
            TranslateStore.record("r81 skip page=$pageId $tag, a newer writer owns it")
            return
        }
        val store = cache(context)
        val style = TranslateSettings.renderStyle(context)
        val (rendered, report) = TranslateRenderer.render(
            source,
            blocks,
            overlay,
            TranslateSettings.typeface(context),
            TranslateSettings.sizeScale(context),
            TranslateSettings.isBold(context),
        )
        TranslateStore.record(
            "render page=$pageId $tag ${report.pageWidth}x${report.pageHeight} " +
                "drawn=${report.drawn}/${report.total} size=${report.lastTextSize.roundToInt()} " +
                "rect=${report.lastLeft},${report.lastTop},${report.lastRight},${report.lastBottom} " +
                "fill=#%06X".format(report.lastFill and 0xFFFFFF),
        )
        val uri = store.write(key, blocks, rendered, pinned, style)
        if (rendered !== source) rendered.recycle()
        pageStamps[pageId] = stamp
        state.value = TranslateState.Done(blocks, uri)
        TranslateStore.record("done page=$pageId blocks=${blocks.size} $tag")
        if (!pinned) {
            // A chapter read translated end to end is worth keeping, and it should show as
            // translated on its row just like a chapter translated in one go.
            promoteFinishedChapter(context, pageId)
        }
    }

    /** A page finished while reading: the chapter may now be complete, so record and keep it. */
    private fun promoteFinishedChapter(context: Context, pageId: Long) {
        val pages = ReaderPageListHolder.pages
        if (pages.isEmpty()) return
        val chapterId = pages.firstOrNull { it.id == pageId }?.chapterId ?: return
        val chapterPages = pages.filter { it.chapterId == chapterId && !it.isChapterBreak }
        if (chapterPages.isEmpty()) return
        cache(context).writeManifest(chapterId, chapterPages.map { it.id })
        cache(context).writeOrder(chapterId, chapterPages.map { it.id })
        ChapterTranslationStatus.reconcile(context, listOf(chapterId))
    }

    /**
     * The reader publishes its page list here. It records which pages belong to the chapter, so a
     * chapter that was read translated can be recognised from the chapter list alone, and it checks
     * the chapter the reader just opened.
     */
    fun onReaderPages(pages: List<ReaderPage>) {
        val context = appContext ?: return
        if (pages.isEmpty()) return
        val signature = pages.size * 31 + (pages.first().chapterId.hashCode()) + pages.last().id.hashCode()
        if (signature == lastPagesSignature) return
        lastPagesSignature = signature
        val store = cache(context)
        val byChapter = pages.filter { !it.isChapterBreak }.groupBy { it.chapterId }
        for ((chapterId, chapterPages) in byChapter) {
            store.writeManifest(chapterId, chapterPages.map { it.id })
            store.writeOrder(chapterId, chapterPages.map { it.id })
        }
        ChapterTranslationStatus.reconcile(context, byChapter.keys)
    }

    @Volatile
    private var lastPagesSignature: Int = 0

    /**
     * One page of a chapter run. A page that fails is retried once, then given up on: it keeps the
     * original and the chapter moves on. Nothing here is allowed to throw, so one bad bubble can
     * never stop a queue.
     */
    private enum class PageOutcome { DONE, SKIPPED, FAILED }

    private suspend fun translateOnePage(
        context: Context,
        loader: PageLoader,
        page: ContentPage,
        pinned: Boolean,
        preloaded: Bitmap? = null,
        chapterSession: TranslateSession? = null,
    ): PageOutcome {
        val store = cache(context)
        val overlay = TranslateSettings.isOverlayBackground(context)
        if (store.hasNoText(page.id)) {
            // Read once, no usable text: settled, so it is not downloaded and read again.
            preloaded?.let { if (!it.isRecycled) it.recycle() }
            return PageOutcome.DONE
        }
        // r82: in AI mode the page's own form is the AI one. A free page is never
        // reused, never promoted and never counted as a finished page here.
        val aiMode = isAiMode(context)
        val pageAi = if (aiMode) aiConfig(context) else null
        val tag = pageAi?.let { aiTag(it) } ?: FAST_TAG
        val cachedKey = store.key(page.id, overlay, tag)
        if (store.hasCurrentPage(cachedKey)) {
            if (pinned) store.promote(cachedKey)
            hydrate(context, page.id)
            preloaded?.let { if (!it.isRecycled) it.recycle() }
            return PageOutcome.DONE
        }
        // A page translated by an older renderer keeps its translation: only the drawing is redone.
        // Blocks from an older translation layer are not reused: the page
        // retranslates with the current one instead of only being redrawn.
        val fastKey = store.key(page.id, overlay, FAST_TAG)
        val reuse = if (aiMode) {
            null
        } else {
            store.read(fastKey)?.first?.takeIf { store.isTranslationCurrent(fastKey) }
        }
        repeat(2) { attempt ->
            val state = TranslateStore.mutable(page.id)
            val remembered = state.value
            if (remembered is TranslateState.Done) {
                // Only a Done whose file is still there AND whose stored
                // fast page is current is done. A remembered Done from
                // before a deletion, or an AI page with no fast page to
                // pack, is work, not a result.
                if (remembered.imageUri.isReadable() && store.hasCurrentPage(cachedKey)) {
                    preloaded?.let { if (!it.isRecycled) it.recycle() }
                    return PageOutcome.DONE
                }
                state.value = TranslateState.Idle
                TranslateStore.record("stale done page=${page.id} retranslating")
            }
            if (state.value is TranslateState.Skipped) {
                // A no-text mark would have settled this page above, so a
                // Skipped with nothing behind it is a leftover state.
                state.value = TranslateState.Idle
                TranslateStore.record("stale skipped page=${page.id} retranslating")
            }
            state.value = TranslateState.Loading
            var error: Throwable? = null
            try {
                withTimeout(PAGE_TIMEOUT_MS) {
                    runPage(
                        context,
                        loader,
                        page,
                        if (aiMode) false else reuse != null,
                        state,
                        pinned,
                        fastOnly = !aiMode,
                        reuseBlocks = reuse,
                        preloaded = if (attempt == 0) preloaded else null,
                        queued = true,
                        chapterSession = chapterSession,
                    )
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                error = e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                error = e
            }
            if (state.value is TranslateState.Done) return PageOutcome.DONE
            if (state.value is TranslateState.Skipped) return PageOutcome.SKIPPED
            settle(state)
            error?.let {
                TranslateStore.record(
                    "page retry page=${page.id} attempt=${attempt + 1}: ${it.message ?: it::class.java.simpleName}",
                )
            }
        }
        // Given up: the reader draws the original page for it.
        TranslateStore.mutable(page.id).value = TranslateState.Idle
        TranslateStore.record("page given up page=${page.id}")
        return PageOutcome.FAILED
    }

    /** Translates the pages after the current one, so they are ready before he reaches them. */
    fun prefetch(context: Context, loader: PageLoader, pages: List<ReaderPage>, current: ContentPage) {
        if (!TranslateSettings.isEnabled(context)) return
        val config = aiConfig(context)
        // The AI engine costs money and rate limit, so it never runs more than two pages ahead.
        val count = if (config != null) minOf(TranslateSettings.prefetchCount(context), 2) else TranslateSettings.prefetchCount(context)
        if (count <= 0) return
        val index = pages.indexOfFirst { it.id == current.id }
        if (index < 0) return
        var added = 0
        var i = index + 1
        while (i < pages.size && added < count) {
            val next = pages[i]
            if (!next.isChapterBreak) {
                submit(context, loader, next.toContentPage())
                added++
            }
            i++
        }
    }

    /**
     * Translates every page of a chapter with the fast engine and pins the result, so a downloaded
     * chapter reads translated offline. Suspend: chapters queue one after another.
     */
    suspend fun translateChapterPages(
        context: Context,
        loader: PageLoader,
        chapterId: Long,
        pages: List<ContentPage>,
        notify: Boolean = true,
        mangaId: Long = TranslateSettings.currentMangaId(context),
        chapterIndex: Int = 0,
        chapterCount: Int = 0,
        queueBase: Int = 0,
        queueTotal: Int = 0,
        mangaTitle: String? = null,
        chapterNo: String? = null,
        chapterName: String? = null,
    ) {
        if (pages.isEmpty()) return
        if (!TranslateSettings.isEnabledGlobally(context) || TranslateSettings.isMangaExcluded(context, mangaId)) return
        this.loader = loader
        val chapterStore = cache(context)
        val overlayFlag = TranslateSettings.isOverlayBackground(context)
        // r82: in AI mode the pages this chapter runs are translated by the AI, and
        // the boundary repair that follows them too. Which pages are missing is still
        // read from the stored pages, so a chapter that is already translated runs
        // nothing at all rather than re-running the whole chapter.
        val aiMode = isAiMode(context)
        val chapterAi = if (aiMode) aiConfig(context) else null
        val missing = pages.filter { page ->
            val key = chapterStore.key(page.id, overlayFlag, FAST_TAG)
            if (chapterStore.hasNoText(page.id)) return@filter false
            !chapterStore.hasCurrentPage(key)
        }
        if (missing.isEmpty()) {
            // Nothing left to do: keep what is there and say so, instead of a tap that does nothing.
            pages.forEach { chapterStore.promote(chapterStore.key(it.id, overlayFlag, FAST_TAG)) }
            chapterStore.writeManifest(chapterId, pages.map { it.id })
            chapterStore.writeOrder(chapterId, pages.map { it.id })
            chapterStore.markChapterDone(chapterId, pages.size)
            if (!mangaTitle.isNullOrBlank()) {
                runCatching { chapterStore.packChapter(mangaTitle, chapterId, chapterNo, chapterName, pages.map { it.id }) }
            }
            TranslateSettings.removePendingChapter(context, chapterId)
            ChapterTranslationStatus.set(
                chapterId,
                ChapterTranslationStatus.Status(
                    ChapterTranslationStatus.State.DONE,
                    pages.size,
                    pages.size,
                ),
            )
            TranslateStore.record("chapter already translated chapter=$chapterId")
            if (notify) TranslateNotice.show(context, "Chapter already translated")
            return
        }
        val startedAt = System.currentTimeMillis()
        TranslateSettings.addPendingChapter(context, chapterId)
        // The page list is written before the first page, so a chapter that finished with pages it
        // could not translate still knows its own shape after a restart.
        cache(context).writeManifest(chapterId, pages.map { it.id })
        cache(context).writeOrder(chapterId, pages.map { it.id })
        // A queue already owns the service; a single chapter has to start it itself.
        if (!isQueueActive()) TranslateService.start(context)
        TranslateStore.record("chapter start chapter=$chapterId pages=${pages.size}")
        val chapterSession = TranslateSession(
            context,
            mangaId = mangaId,
            sourceLanguage = TranslateSettings.sourceLanguage(context),
            title = mangaTitle,
            chapterId = chapterId,
            pageOrder = pages.map { it.id },
            deferReview = true,
            allowAiReview = true,
        )
        // Pages already stored still speak: seed the scene context from the
        // two pages before each missing one, or a chapter resumed after a
        // prefetch or a partial run starts every page with no previous page.
        val missingIds = missing.map { it.id }.toSet()
        pages.forEachIndexed { index, page ->
            if (page.id in missingIds) {
                for (back in 1..2) {
                    val earlier = pages.getOrNull(index - back) ?: break
                    if (earlier.id in missingIds) continue
                    val stored = chapterStore
                        .read(chapterStore.key(earlier.id, overlayFlag, FAST_TAG))
                        ?.first ?: continue
                    chapterSession.notePage(
                        earlier.id,
                        stored.sortedWith(compareBy({ it.top }, { it.left }))
                            .map { it.original },
                    )
                }
            }
        }
        ChapterTranslationStatus.set(
            chapterId,
            ChapterTranslationStatus.Status(ChapterTranslationStatus.State.RUNNING, 0, pages.size),
        )
        chapterStateFlow.value = ChapterState(
            pages.size, 0, 0, true, chapterIndex, chapterCount, queueBase, queueTotal,
        )
        TranslateProgressNotifier.progress(
            context, 0, pages.size, chapterIndex, chapterCount, queueBase, queueTotal,
        )
        // Pages that were already translated count as done before the work starts.
        var done = pages.size - missing.size
        var failed = 0
        var skipped = 0
        chapterStateFlow.value = ChapterState(
            pages.size, done, 0, true, chapterIndex, chapterCount, queueBase, queueTotal,
        )
        TranslateProgressNotifier.progress(
            context, done, pages.size, chapterIndex, chapterCount, queueBase, queueTotal,
        )
        val updates = Mutex()
        try {
            coroutineScope {
                // One page is fetched while the workers translate the ones before it, so the
                // download no longer sits on the critical path of every page.
                val images = Channel<Pair<ContentPage, Deferred<Bitmap?>>>(capacity = 1)
                launch {
                    try {
                        for (page in missing) {
                            images.send(page to async(Dispatchers.IO) { loadBitmap(context, loader, page) })
                        }
                    } finally {
                        images.close()
                    }
                }
                repeat(minOf(PAGE_WORKERS, missing.size)) {
                    launch {
                        for ((page, image) in images) {
                            val preloaded = runCatching { image.await() }.getOrNull()
                            val outcome = runCatching {
                                translateOnePage(context, loader, page, pinned = true, preloaded = preloaded, chapterSession = chapterSession)
                            }.getOrDefault(PageOutcome.FAILED)
                            updates.withLock {
                                when (outcome) {
                                    PageOutcome.DONE -> done++
                                    PageOutcome.SKIPPED -> skipped++
                                    PageOutcome.FAILED -> failed++
                                }
                                ChapterTranslationStatus.set(
                                    chapterId,
                                    ChapterTranslationStatus.Status(
                                        ChapterTranslationStatus.State.RUNNING,
                                        done,
                                        pages.size,
                                    ),
                                )
                                chapterStateFlow.value = ChapterState(
                                    pages.size,
                                    done,
                                    failed,
                                    true,
                                    chapterIndex,
                                    chapterCount,
                                    queueBase,
                                    queueTotal,
                                )
                                TranslateProgressNotifier.progress(
                                    context,
                                    done,
                                    pages.size,
                                    chapterIndex,
                                    chapterCount,
                                    queueBase,
                                    queueTotal,
                                )
                            }
                        }
                    }
                }
            }
            // r82: the review reads and writes the free form, so an AI chapter skips it.
            if (!aiMode) applyChapterReview(context, loader, pages, chapterSession, overlayFlag)
            // Bubbles the slice cut in two, made whole before packing.
            // Fail-safe inside: a boundary that cannot be repaired keeps
            // its pages, and nothing here may fail the chapter.
            repairCutBoundaries(
                context, loader, pages, chapterSession, overlayFlag,
                missing.map { it.id }.toSet(), chapterAi,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            TranslateStore.record(
                "chapter error chapter=$chapterId: ${e.message ?: e::class.java.simpleName}",
            )
        } finally {
            // A tap must look like it did something even when the pages were already stored.
            val elapsed = System.currentTimeMillis() - startedAt
            if (elapsed < MIN_VISIBLE_MS) {
                runCatching { delay(MIN_VISIBLE_MS - elapsed) }
            }
            // A skipped page had no usable text and is settled: it counts towards a
            // finished chapter exactly like a translated one. Counting only done pages
            // kept every chapter with a blank or credits page loose forever.
            val settled = done + skipped
            val complete = failed == 0 && settled == pages.size
            ChapterTranslationStatus.set(
                chapterId,
                ChapterTranslationStatus.Status(
                    if (complete) ChapterTranslationStatus.State.DONE else ChapterTranslationStatus.State.PARTIAL,
                    settled,
                    pages.size,
                ),
            )
            if (complete) {
                cache(context).markChapterDone(chapterId, pages.size)
            }
            // Pack what the run produced, finished or not: the CBZ is the chapter, and a
            // later run that lands the missing pages repacks the same archive in place.
            if (done > 0 && !mangaTitle.isNullOrBlank()) {
                val packed = runCatching {
                    cache(context).packChapter(mangaTitle, chapterId, chapterNo, chapterName, pages.map { it.id })
                }.getOrDefault(false)
                TranslateStore.record(
                    "packed chapter=$chapterId loose files removed=$packed " +
                        "done=$done skipped=$skipped failed=$failed",
                )
            }
            // Finished, even with pages that failed: only a run that never reached this point is
            // still pending, so a partial chapter is never picked up again on its own.
            TranslateSettings.removePendingChapter(context, chapterId)
            chapterStateFlow.value = ChapterState(
                pages.size, done, failed, false, chapterIndex, chapterCount, queueBase, queueTotal,
            )
            // A chapter that could not load one single page is not a translation. Say it, and stop
            // the queue instead of walking through the rest of it and reporting nothing.
            val unusable = done == 0 && skipped == 0 && failed > 0
            if (unusable) {
                queueAborted = true
                TranslateStore.record("chapter unusable chapter=$chapterId failed=$failed")
                TranslateProgressNotifier.cancel(context)
                TranslateNotice.show(context, "مقدرتش أترجم الفصل — مقدرتش أحمّل الصفحات")
            } else if (done > 0) {
                TranslateProgressNotifier.finished(context, done, pages.size)
            } else {
                TranslateProgressNotifier.cancel(context)
            }
            TranslateStore.record("chapter done chapter=$chapterId $done/${pages.size} failed=$failed")
            if (notify) {
                val missingPages = pages.size - done
                TranslateNotice.show(
                    context,
                    when {
                        missingPages <= 0 -> "Chapter translated"
                        done == 0 -> "Chapter could not be translated"
                        else -> "Chapter translated, $missingPages page(s) missing"
                    },
                )
            }
            if ((done == pages.size || failed > 0) && !isQueueActive()) {
                TranslateService.stop(context)
            }
        }
    }

    /**
     * Translates a batch of chapters under one foreground service and one wake lock, on this
     * object's own scope, so leaving the screen that started it does not cancel the queue and the
     * app is never left without a foreground service between two chapters.
     */
    fun translateChapters(
        context: Context,
        pageLoader: PageLoader,
        mangaId: Long,
        batch: List<ChapterBatch>,
        source: ContentSource? = null,
        fetcher: TranslatePageFetcher? = null,
    ) {
        if (batch.isEmpty()) return
        val app = context.applicationContext
        this.loader = pageLoader
        this.pageSource = source
        if (fetcher != null) this.pageFetcher = fetcher
        // Only the chapters that will actually run are numbered, so the count never jumps over the
        // ones that were already translated.
        val runnable = batch.filter {
            it.pages.isNotEmpty() && !ChapterTranslationStatus.isDone(it.chapterId)
        }
        if (runnable.isEmpty()) return
        val queueTotal = runnable.sumOf { it.pages.size }
        scope.launch {
            queueAborted = false
            beginQueue(app)
            var queueBase = 0
            try {
                for ((index, chapter) in runnable.withIndex()) {
                    if (queueAborted) {
                        TranslateStore.record("queue stopped after chapter=${chapter.chapterId}")
                        break
                    }
                    try {
                        translateChapterPages(
                            app,
                            pageLoader,
                            chapter.chapterId,
                            chapter.pages,
                            notify = runnable.size == 1,
                            mangaId = mangaId,
                            chapterIndex = index + 1,
                            chapterCount = runnable.size,
                            queueBase = queueBase,
                            queueTotal = queueTotal,
                            mangaTitle = chapter.mangaTitle,
                            chapterNo = chapter.chapterNo,
                            chapterName = chapter.chapterName,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        TranslateStore.record(
                            "queue chapter=${chapter.chapterId} failed: ${e.message ?: e::class.java.simpleName}",
                        )
                    }
                    queueBase += chapter.pages.size
                }
            } finally {
                endQueue(app)
            }
        }
    }

    /** Whether a queue is running, so the service does not stop between two chapters of it. */
    fun isQueueActive(): Boolean = queueDepth.get() > 0

    private fun beginQueue(context: Context) {
        if (queueDepth.incrementAndGet() == 1) {
            queueActiveFlow.value = true
            TranslateService.start(context)
            TranslateStore.record("queue start")
        }
    }

    private fun endQueue(context: Context) {
        if (queueDepth.decrementAndGet() <= 0) {
            queueDepth.set(0)
            queueActiveFlow.value = false
            TranslateStore.record("queue end")
            TranslateService.stop(context)
        }
    }

    /** The settings-screen door: translate the chapter the reader currently has open. */
    fun translateChapter(context: Context, pages: List<ReaderPage>) {
        val pageLoader = loader ?: run {
            TranslateStore.record("chapter: no loader yet")
            return
        }
        val targets = pages.filter { !it.isChapterBreak }
        if (targets.isEmpty()) return
        val chapterId = targets.first().chapterId
        val content = targets.map { it.toContentPage() }
        scope.launch {
            translateChapterPages(context, pageLoader, chapterId, content)
        }
    }

    fun cancelChapter() {
        chapterJob?.cancel()
        chapterJob = null
        chapterStateFlow.value = chapterStateFlow.value?.copy(running = false)
        TranslateStore.record("chapter cancelled")
    }

    /** Whether the phone has a network, so a page is not held back waiting for a translation. */
    fun isOnline(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return true
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    fun pinnedBytes(context: Context): Long = cache(context).pinnedBytes()

    fun cancelAll() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
    }

    fun clear(context: Context) {
        cancelAll()
        TranslateStore.reset()
        scope.launch(Dispatchers.IO) { cache(context).clear() }
    }

    fun cacheSize(context: Context): Long = cache(context).sizeBytes()

    /**
     * r93: one page through the ported pipeline.
     *
     * The bitmap the reader already loaded is written to a file and handed to the processor,
     * which detects the bubbles, reads each box, asks our engine for the Arabic through
     * [KotoTranslationBridge] and draws the page itself. Hybrid runs the page twice - the free
     * engine first so something shows, then the AI on top - and the processor's own OCR cache
     * keeps the second pass from reading the page again.
     */
    private suspend fun runPortedPage(
        context: Context,
        loader: PageLoader,
        page: ContentPage,
        state: MutableStateFlow<TranslateState>,
        pinned: Boolean,
        mode: TranslateEngine,
        config: AiConfig?,
        session: TranslateSession,
        stamp: Long,
        preloaded: Bitmap?,
    ): Boolean {
        val processor = KotoPagePipeline.processor(context) ?: return false
        val appSettings = KotoPagePipeline.settings(context) ?: return false
        val sourceLang = TranslateSettings.sourceLanguage(context)
        val targetLang = TranslateSettings.TARGET_LANGUAGE
        appSettings.readerTranslationSourceLanguage = sourceLang
        appSettings.readerTranslationTargetLanguage = targetLang
        // r94: no bitmap is decoded here. The page is handed to the processor as the file the
        // loader already fetched, so a tall strip is not decoded once for us and again for it -
        // three full-size copies of one page is what most likely killed the process.
        preloaded?.let { if (!it.isRecycled) it.recycle() }
        val sourceUri = runCatching { loader.loadPage(page, force = false) }.getOrNull()
        if (sourceUri == null) {
            TranslateStore.record("ported page=${page.id} could not load the page image")
            return false
        }
        KotoPipelineTrace.stage(page.id, "start", "mode=$mode uri=${sourceUri.scheme}")
        var drawn = false
        // r94: one pass per page, the way the old build did it - read, group, translate and draw
        // once. The free pass used to be drawn first as a preview and then replaced by the AI
        // pass, which cost a detector run and a free-engine call per page and left a window
        // where the page could be read twice.
        val useAi = config != null && mode != TranslateEngine.FAST
        try {
            if (!useAi) {
                KotoTranslationBridge.translate = { texts, src, tgt ->
                    val blocks = texts.map { TranslateBlock(it, "", 0f, 0f, 1f, 1f) }
                    val answers = engine.translateBlocks(blocks, src, tgt, session, page.id)
                    // r94: the free engine answers with its own cleaned text, which is not always
                    // the string the processor asked about, so the map is keyed by the text we
                    // were given. Keying it by the engine's copy left every bubble unmatched and
                    // the page was reported as "drew nothing".
                    val byCleaned = answers.associateBy {
                        TranslateTextCleanup.cleanSource(it.original).trim()
                    }
                    val mapped = texts.mapNotNull { text ->
                        val answer = byCleaned[TranslateTextCleanup.cleanSource(text).trim()]
                            ?.translated?.trim().orEmpty()
                        if (answer.isBlank()) null else text to answer
                    }.toMap()
                    TranslateStore.record(
                        "ported free answers=${mapped.size}/${texts.size} engine=${answers.size}",
                    )
                    mapped
                }
                drawn = drawPortedPage(
                    context, processor, page, sourceUri, state, pinned, stamp,
                    cache(context).key(page.id, TranslateSettings.isOverlayBackground(context), FAST_TAG),
                    "fast",
                ) || drawn
            }
            if (useAi && config != null) {
                val previous = previousContext(
                    context, page, config, TranslateSettings.isOverlayBackground(context),
                )
                KotoTranslationBridge.translate = { texts, src, tgt ->
                    val answers = ai.translate(
                        config,
                        texts,
                        previous,
                        ReaderPageListHolder.mangaTitle,
                        glossary = session.glossaryFor(texts),
                    )
                    // r94: a line of several words answered with one Arabic word is the name
                    // glossary eating the line ("GARY, YOU DECREPIT" came back as a name). Those
                    // lines go to the free engine instead of being drawn as a stray word.
                    val thin = texts.indices.filter { index ->
                        val source = texts[index]
                        val answer = answers.getOrNull(index)?.trim().orEmpty()
                        val sourceWords = Regex("[A-Za-z']+").findAll(source).count()
                        val answerWords = answer.split(' ', '\n').count { word ->
                            word.any { it in '\u0600'..'\u06FF' }
                        }
                        sourceWords >= 3 && answerWords <= 1
                    }
                    val rescued = if (thin.isEmpty()) {
                        emptyMap()
                    } else {
                        engine.translateBlocks(
                            thin.map { TranslateBlock(texts[it], "", 0f, 0f, 1f, 1f) },
                            src,
                            tgt,
                            session,
                            page.id,
                        ).associate { it.original to it.translated }
                    }
                    texts.mapIndexedNotNull { index, text ->
                        val guarded = TranslateTextCleanup.guardOutput(
                            text,
                            answers.getOrNull(index)?.trim().orEmpty(),
                        )
                        val merged = if (index in thin) {
                            rescued[text]?.takeIf { it.isNotBlank() } ?: guarded
                        } else {
                            guarded
                        }
                        if (merged.isBlank()) null else text to merged
                    }.toMap()
                }
                drawn = drawPortedPage(
                    context, processor, page, sourceUri, state, pinned, stamp,
                    cache(context).key(page.id, TranslateSettings.isOverlayBackground(context), aiTag(config)),
                    "ai ${config.model}",
                ) || drawn
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            TranslateStore.record("ported page=${page.id} failed: ${e.message}")
        } finally {
            KotoTranslationBridge.translate = null
            KotoPipelineTrace.stage(page.id, "end", "drawn=$drawn")
        }
        return drawn
    }

    /** Draws the page through the ported pipeline and stores it under our own cache key. */
    private suspend fun drawPortedPage(
        context: Context,
        processor: ReaderPageTranslationProcessor,
        page: ContentPage,
        sourceUri: Uri,
        state: MutableStateFlow<TranslateState>,
        pinned: Boolean,
        stamp: Long,
        key: String,
        tag: String,
    ): Boolean {
        if (newerWriter(page.id, stamp)) return false
        TranslateStore.record("ported page=${page.id} $tag start")
        val renderedUri = portedLock.withLock {
            processor.process(page, sourceUri, forceEnabled = true)
        }
        TranslateStore.record("ported page=${page.id} $tag drawn=${renderedUri != sourceUri}")
        if (renderedUri == sourceUri) {
            TranslateStore.record("ported page=${page.id} $tag drew nothing")
            return false
        }
        val rendered = withContext(Dispatchers.IO) {
            BitmapFactory.decodeFile(renderedUri.path)
        } ?: return false
        val translations = KotoTranslationBridge.lastTranslations
        val blocks = translations.map { (original, translated) ->
            TranslateBlock(original, translated, 0f, 0f, 1f, 1f)
        }
        val store = cache(context)
        val uri = store.write(key, blocks, rendered, pinned, TranslateSettings.renderStyle(context))
        rendered.recycle()
        pageStamps[page.id] = stamp
        state.value = TranslateState.Done(blocks, uri)
        TranslateStore.record("ported page=${page.id} bubbles=${blocks.size} $tag")
        if (!pinned) promoteFinishedChapter(context, page.id)
        return true
    }

    private suspend fun loadBitmap(context: Context, loader: PageLoader, page: ContentPage): Bitmap? =
        withContext(Dispatchers.IO) {
            val uri = runCatching { loader.loadPage(page, force = false) }.getOrNull()
            if (uri != null) {
                decode(context, uri)?.let { return@withContext it }
                val converted = runCatching { loader.convertBimap(uri) }.getOrNull()
                if (converted != null && converted != uri) {
                    decode(context, converted)?.let { return@withContext it }
                }
            }
            // The reader's loader dies with the details screen: its scope is cancelled and every
            // page fails. The queue keeps its own way to the page, so it does not stop there.
            val fetcher = pageFetcher ?: return@withContext null
            fetcher.load(pageSource ?: page.source, page)
        }

    private fun decode(context: Context, uri: Uri): Bitmap? = runCatching {
        if (uri.scheme == "file") {
            BitmapFactory.decodeFile(uri.path)
        } else {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            }
        }
    }.getOrNull()

    /** Pages translated at the same time in a chapter run. */
    private const val PAGE_WORKERS = 3

    /** Pages translated at the same time while reading: unchanged from before the queue existed. */
    private const val READER_CONCURRENCY = 2

    /** Slots a chapter run may use: its own, separate from the reader's. */
    private const val QUEUE_CONCURRENCY = 3

    private const val FAST_TAG = "fast"

    /** How much of a destination box must be container or lettering for a page to host a bubble. */
    private const val HOST_FREE_SHARE = 0.90f
    private const val AI_PAUSE_MS = 60_000L

    /**
     * A page that has not finished by then is a page that will not finish: give up and move
     * on. r88: it has to cover the queue wait as well as the call, so it is longer than one
     * call's own ceiling (90s) with room for the slot before it.
     */
    private const val PAGE_TIMEOUT_MS = 180_000L

    /** How long the ring stays on the row at least, so a fast run still reads as a run. */
    private const val MIN_VISIBLE_MS = 500L
}
