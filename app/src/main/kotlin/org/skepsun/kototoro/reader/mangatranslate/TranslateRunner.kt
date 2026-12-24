package org.skepsun.kototoro.reader.mangatranslate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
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
import org.skepsun.kototoro.reader.ui.pager.ReaderPage
import java.util.concurrent.ConcurrentHashMap
import java.io.File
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

    @Volatile
    var autoPaused: Boolean = false

    /** Set after the AI endpoint answers 429 so the next pages do not hammer it. */
    @Volatile
    private var aiPausedUntil: Long = 0L

    /** Chapter downloads and boundary repairs call the AI one at a time: rate limits are real. */
    private val aiGate = Mutex()

    /** Reader page boundaries already checked this session, "upperId|lowerId". */
    private val boundaryAttempts = ConcurrentHashMap.newKeySet<String>()

    /** AI boundary repairs deferred by a rate limit, retried a bounded number of times. */
    private val boundaryRetries = ConcurrentHashMap<String, Int>()

    /** Pages the AI background walk must continue past when they land. */
    private val aiChainPages = ConcurrentHashMap.newKeySet<Long>()

    /** One stored form (fast or AI) of a page pair at a cut boundary. */
    private data class BoundaryForm(
        val tag: String,
        val keyA: String,
        val keyB: String,
        val blocksA: List<TranslateBlock>,
        val blocksB: List<TranslateBlock>,
    )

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

    private fun cache(context: Context): TranslateCache {
        appContext = context.applicationContext
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            return TranslateCache(context.applicationContext).also { cache = it }
        }
    }

    fun isEnabled(context: Context): Boolean = TranslateSettings.isEnabled(context)

    private fun aiConfig(context: Context): AiConfig? {
        if (TranslateSettings.engine(context) == TranslateEngine.FAST) return null
        val key = TranslateSettings.aiKey(context)
        if (key.isBlank()) return null
        return AiConfig(
            provider = TranslateSettings.aiProvider(context),
            model = TranslateSettings.aiModel(context),
            endpoint = TranslateSettings.aiEndpoint(context),
            apiKey = key,
        )
    }

    // ai5: r49 preserves leading names, transliterates SFX and cleans stray
    // fragments, so a cached AI page retranslates once on revisit. Fast/
    // pinned/CBZ keys stay (chapter packing keys on the fast tag); garbled
    // loose fast pages are caught in hydrate via isStale.
    private fun aiTag(config: AiConfig): String = "ai8:${config.provider.name.lowercase()}:${config.model}"

    /**
     * The previous page of this chapter, if it is already translated, as context for the AI
     * call: scene continuity and, when the previous page went through the AI itself, the Arabic
     * spellings of names to reuse. A fast-only previous page contributes its English only, so
     * Google's name spellings are not propagated. No extra request: this reads the disk cache.
     */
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
        return storedContext(context, pages[previous].id, config, overlay)
    }

    /** Stored previous-page context by page id, for chapter runs the reader list does not hold. */
    private fun storedContext(
        context: Context,
        previousId: Long,
        config: AiConfig,
        overlay: Boolean,
    ): List<Pair<String, String>> {
        if (previousId == 0L) return emptyList()
        val store = cache(context)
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

    /** The AI tag the current provider/model settings name, whether or not AI is selected. */
    private fun settingsAiTag(context: Context): String = aiTag(
        AiConfig(
            provider = TranslateSettings.aiProvider(context),
            model = TranslateSettings.aiModel(context),
            endpoint = TranslateSettings.aiEndpoint(context),
            apiKey = "",
        ),
    )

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
        aiConfig: AiConfig? = null,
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
                val bySource = pageFixes.associate { it.first.source to it.second }
                // The fix lands on every stored form of the page -- the fast
                // page that packs into the CBZ and the AI page hydrate
                // prefers -- or the unreviewed form would resurface.
                val tags = listOfNotNull(FAST_TAG, aiConfig?.let { aiTag(it) })
                var loaded: Bitmap? = null
                for (tag in tags) {
                    val key = store.key(pageId, overlay, tag)
                    if (store.isArchivedKey(key)) continue
                    val stored = store.read(key)?.first ?: continue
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
                    if (loaded == null) loaded = loadBitmap(context, loader, page)
                    val image = loaded ?: break
                    publish(
                        context,
                        image,
                        pageId,
                        updated.sortedWith(compareBy({ it.top }, { it.left })),
                        overlay,
                        key,
                        TranslateStore.mutable(pageId),
                        "r62 review",
                        pinned = tag == FAST_TAG || store.isPinned(key),
                    )
                }
                bitmap = loaded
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
        aiConfig: AiConfig? = null,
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
                            session, overlay, i, aiConfig, pinned = true,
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

    /**
     * x2: the same cut repair while reading page by page. A finished page
     * checks its two boundaries; a boundary is only read across when the
     * neighbour is already translated and the stored blocks say a bubble
     * may be cut there, so a normal page pays nothing -- no neighbour
     * image is even loaded. Each boundary is checked once a session; a
     * neighbour that is not ready yet is retried when it finishes.
     */
    private fun scheduleBoundaryRepair(context: Context, loader: PageLoader, page: ContentPage) {
        if (!TranslateSettings.isEnabled(context)) return
        val pages = ReaderPageListHolder.pages
        val index = pages.indexOfFirst { it.id == page.id }
        if (index < 0) return
        val chapterId = pages[index].chapterId
        val previous = (index - 1 downTo 0).firstOrNull {
            !pages[it].isChapterBreak && pages[it].chapterId == chapterId
        }
        val next = (index + 1 until pages.size).firstOrNull {
            !pages[it].isChapterBreak && pages[it].chapterId == chapterId
        }
        val pairs = listOfNotNull(
            previous?.let { it to index },
            next?.let { index to it },
        )
        for ((upper, lower) in pairs) {
            val pageA = pages[upper].toContentPage()
            val pageB = pages[lower].toContentPage()
            val attempt = "${pageA.id}|${pageB.id}"
            if (!boundaryAttempts.add(attempt)) continue
            scope.launch {
                try {
                    repairReaderBoundary(context, loader, pageA, pageB, upper, attempt)
                } catch (e: CancellationException) {
                    boundaryAttempts.remove(attempt)
                    throw e
                } catch (e: Throwable) {
                    // Kept as it was: the pages already read correctly apart
                    // from the cut, and a retry loop would cost more.
                    TranslateStore.timing(
                        "x2 boundary pages=${pageA.id}/${pageB.id} kept as it was: " +
                            (e.message ?: e::class.java.simpleName),
                    )
                }
            }
        }
    }

    private suspend fun repairReaderBoundary(
        context: Context,
        loader: PageLoader,
        pageA: ContentPage,
        pageB: ContentPage,
        index: Int,
        attempt: String,
    ) {
        if (!isOnline(context)) {
            // The crossing bubble still needs a translator; retry online.
            boundaryAttempts.remove(attempt)
            return
        }
        val store = cache(context)
        val overlay = TranslateSettings.isOverlayBackground(context)
        val config = aiConfig(context)
        // A neighbour still translating (its AI page not landed yet) is
        // retried from its own finish, never repaired half-way.
        if (jobs[pageA.id]?.isActive == true || jobs[pageB.id]?.isActive == true) {
            boundaryAttempts.remove(attempt)
            return
        }
        fun stored(page: ContentPage, tag: String): List<TranslateBlock>? =
            store.read(store.key(page.id, overlay, tag))?.first
                ?: if (tag == FAST_TAG && store.hasNoText(page.id)) emptyList() else null
        // x3: a page read in the pure AI engine stores only its AI form --
        // runPage draws no fast page first -- so requiring the fast pair
        // here is exactly why x2 never repaired an AI page by page read,
        // while hybrid (fast + AI) and an AI chapter download (fast drawn,
        // AI mirrored into it) both repaired. A complete pair in either
        // stored form is enough; with no AI engine selected the fast pair
        // is still required, exactly as before.
        val blocksA = stored(pageA, FAST_TAG)
        val blocksB = stored(pageB, FAST_TAG)
        if (store.isArchivedKey(store.key(pageA.id, overlay, FAST_TAG)) ||
            store.isArchivedKey(store.key(pageB.id, overlay, FAST_TAG))
        ) {
            return
        }
        // Cheap gate first, on stored blocks alone: widths are unknown
        // until an image loads, so edge proximity is judged in page
        // fractions here and exactly inside repairOneBoundary. A bubble
        // hard against the cut, or lines on both sides of it, passes;
        // anything else never loads the neighbour.
        val aiTag = config?.let { aiTag(it) } ?: settingsAiTag(context)
        val forms = listOfNotNull(
            if (blocksA != null && blocksB != null) blocksA to blocksB else null,
            if (config != null) {
                stored(pageA, aiTag)?.let { a -> stored(pageB, aiTag)?.let { b -> a to b } }
            } else {
                null
            },
        )
        if (forms.isEmpty()) {
            // The neighbour's form has not landed yet; its own finish
            // schedules this boundary again.
            boundaryAttempts.remove(attempt)
            return
        }
        val suspicious = forms.any { (a, b) ->
            a.any { it.bottom <= 1.001f && 1f - it.bottom <= 0.04f } ||
                b.any { it.top >= -0.001f && it.top <= 0.04f } ||
                a.any { upper ->
                    b.any { lower ->
                        val gap = (1f - upper.bottom) + lower.top
                        gap >= -0.01f && gap <= 0.10f &&
                            minOf(upper.right, lower.right) > maxOf(upper.left, lower.left)
                    }
                }
        }
        if (!suspicious) return
        var bitmapA: Bitmap? = null
        var bitmapB: Bitmap? = null
        try {
            bitmapA = loadBitmap(context, loader, pageA)
            bitmapB = loadBitmap(context, loader, pageB)
            val first = bitmapA
            val second = bitmapB
            if (first == null || second == null || first.isRecycled || second.isRecycled) {
                boundaryAttempts.remove(attempt)
                return
            }
            val session = TranslateSession(
                context,
                mangaId = TranslateSettings.currentMangaId(context),
                sourceLanguage = TranslateSettings.sourceLanguage(context),
                title = ReaderPageListHolder.mangaTitle,
                immediateReview = config == null,
            )
            val outcome = repairOneBoundary(
                context, pageA, pageB, first, second, session, overlay, index,
                config, pinned = false,
                aiOnly = TranslateSettings.engine(context) == TranslateEngine.AI,
            )
            if (outcome != 3) boundaryRetries.remove(attempt)
            if (outcome == 3) {
                // The AI crossing could not run (rate limit): the pages
                // keep the AI reading they have -- no free translation is
                // written into the AI form -- and the boundary is retried
                // after the pause, a bounded number of times.
                val retries = (boundaryRetries[attempt] ?: 0) + 1
                boundaryRetries[attempt] = retries
                boundaryAttempts.remove(attempt)
                if (retries <= 2) {
                    scope.launch {
                        val wait = aiPausedUntil - System.currentTimeMillis()
                        if (wait > 0) delay(wait + 500L) else delay(30_000L)
                        scheduleBoundaryRepair(context, loader, pageA)
                    }
                }
            }
        } finally {
            bitmapA?.let { if (!it.isRecycled) it.recycle() }
            bitmapB?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    /**
     * 0 = not triggered, 1 = read across the cut, 2 = a bubble was made
     * whole, 3 = the AI crossing could not run and may be retried later
     * (pure AI reader pages only; chapter and hybrid runs never return it).
     */
    private suspend fun repairOneBoundary(
        context: Context,
        pageA: ContentPage,
        pageB: ContentPage,
        bitmapA: Bitmap,
        bitmapB: Bitmap,
        session: TranslateSession,
        overlay: Boolean,
        index: Int,
        aiConfig: AiConfig? = null,
        pinned: Boolean = true,
        aiOnly: Boolean = false,
    ): Int {
        // One strip cut in slices: same width, or the pages are not one strip.
        if (bitmapA.width != bitmapB.width) return 0
        val width = bitmapA.width
        val heightA = bitmapA.height
        val heightB = bitmapB.height
        if (width < 200 || heightA < 200 || heightB < 200) return 0
        if (width.toLong() * (heightA + heightB) > 12_000_000L) return 0
        val store = cache(context)
        val fastKeyA = store.key(pageA.id, overlay, FAST_TAG)
        val fastKeyB = store.key(pageB.id, overlay, FAST_TAG)
        // An archived page is Ahmed's finished chapter, never redrawn here.
        if (store.isArchivedKey(fastKeyA) || store.isArchivedKey(fastKeyB)) return 0
        // A page with neither blocks nor a no-text mark failed its own run:
        // writing a bridge-only page over it would hide the rest forever.
        // A pure AI reader page has no fast form at all, though: that is
        // a finished page, not a failed one, and its AI form below is the
        // pair to repair. Only when neither form is complete is there
        // nothing safe to redraw.
        val fastA = store.read(fastKeyA)?.first
            ?: if (store.hasNoText(pageA.id)) emptyList() else null
        val fastB = store.read(fastKeyB)?.first
            ?: if (store.hasNoText(pageB.id)) emptyList() else null
        // Every stored form of the pair is repaired, not only the fast
        // one: hydrate prefers the AI page, so a fast-only repair would
        // stay invisible exactly where Ahmed reads. The AI form joins
        // only when both pages have it; a half-AI pair keeps its fast
        // repair and the AI page it already had.
        val aiTag = aiConfig?.let { aiTag(it) } ?: settingsAiTag(context)
        val aiKeyA = store.key(pageA.id, overlay, aiTag)
        val aiKeyB = store.key(pageB.id, overlay, aiTag)
        val aiA = if (store.isArchivedKey(aiKeyA)) null else store.read(aiKeyA)?.first
        val aiB = if (store.isArchivedKey(aiKeyB)) null else store.read(aiKeyB)?.first
        val aiForm = if (aiA != null && aiB != null) {
            BoundaryForm(aiTag, aiKeyA, aiKeyB, aiA, aiB)
        } else {
            null
        }
        val fastForm = if (fastA != null && fastB != null) {
            BoundaryForm(FAST_TAG, fastKeyA, fastKeyB, fastA, fastB)
        } else {
            null
        }
        if (fastForm == null && aiForm == null) return 0
        // Written in display order: the form hydrate would show is drawn
        // last, so the reader state ends on that form's repaired page.
        val forms = if (aiConfig != null) {
            listOfNotNull(fastForm, aiForm)
        } else {
            listOfNotNull(aiForm, fastForm)
        }
        val nearCut = forms.any { blocksNearCut(it.blocksA, it.blocksB, width, heightA, heightB) }
        val inkCrosses = if (nearCut) false else inkAcrossCut(bitmapA, bitmapB)
        TranslateStore.timing(
            "r69 boundary=$index pages=${pageA.id}/${pageB.id} " +
                "blocks=${fastA?.size}/${fastB?.size} ai=${aiA?.size}/${aiB?.size} " +
                "near=$nearCut ink=$inkCrosses",
        )
        if (!nearCut && !inkCrosses) {
            return 0
        }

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
            engine.read(crop, TranslateSettings.sourceLanguage(context))
        } finally {
            if (!crop.isRecycled) crop.recycle()
        }
        // From here every box is pixels of the stitched pair, cut at heightA.
        val cropTop = (heightA - up).toFloat()
        val cropHeight = (up + down).toFloat()
        val originals = forms.flatMap { form ->
            form.blocksA.map { toPairPixels(it, width, heightA, 0f) } +
                form.blocksB.map { toPairPixels(it, width, heightB, heightA.toFloat()) }
        }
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
        // Only the new bubbles are translated. When the AI engine is the
        // selected one and its form of the pair is being repaired, the
        // crossing bubble goes through the AI too -- one small call, only
        // on a triggered boundary, serialised and pause-aware -- and any
        // AI failure falls back to the page's own free path. No page id:
        // this is not a page, and the chapter session must not lose a
        // real page's context or doubts to it.
        var whole: List<TranslateBlock> = emptyList()
        if (aiConfig != null && aiForm != null) {
            whole = try {
                if (System.currentTimeMillis() < aiPausedUntil) {
                    throw IllegalStateException("ai rate limited")
                }
                val texts = aiGate.withLock {
                    ai.translate(
                        aiConfig,
                        crossing.map { it.original },
                        storedContext(context, pageA.id, aiConfig, overlay),
                        ReaderPageListHolder.mangaTitle,
                        glossary = session.glossaryFor(crossing.map { it.original }),
                    )
                }
                crossing.mapIndexedNotNull { i, block ->
                    val guarded = TranslateTextCleanup.guardOutput(
                        block.original,
                        texts.getOrNull(i)?.trim().orEmpty(),
                    )
                    if (guarded.isBlank()) null else block.copy(translated = guarded)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e.message?.contains("429") == true) {
                    aiPausedUntil = System.currentTimeMillis() + AI_PAUSE_MS
                }
                if (aiOnly) {
                    // Pure AI: a free translation written into the AI form
                    // would be a fast page claiming to be the AI one.
                    // Keep both pages as they are and retry later.
                    TranslateStore.timing(
                        "x3 boundary=$index ai crossing failed, kept for retry: " +
                            (e.message ?: e::class.java.simpleName),
                    )
                    return 3
                }
                TranslateStore.timing(
                    "x2 boundary=$index ai crossing failed, free path: " +
                        (e.message ?: e::class.java.simpleName),
                )
                emptyList()
            }
        }
        if (whole.isEmpty()) {
            if (aiOnly) return 3
            whole = engine.translateBlocks(
                crossing,
                TranslateSettings.sourceLanguage(context),
                TranslateSettings.TARGET_LANGUAGE,
                session,
                0L,
            ).filter { it.translated.isNotBlank() }
        }
        if (whole.isEmpty()) {
            TranslateStore.timing("r69 boundary=$index crossing untranslated, kept")
            return 1
        }
        fun replaced(block: TranslateBlock, height: Int, offset: Float): Boolean {
            val pixels = toPairPixels(block, width, height, offset)
            return whole.any { overlapShareOfSmaller(it, pixels) > 0.20f }
        }
        val total = heightA + heightB
        val style = TranslateSettings.renderStyle(context)
        var replacedCount = 0
        for (form in forms) {
            val keptA = form.blocksA.filter { !replaced(it, heightA, 0f) }
            val keptB = form.blocksB.filter { !replaced(it, heightB, heightA.toFloat()) }
            replacedCount += form.blocksA.size - keptA.size + form.blocksB.size - keptB.size
            // The whole bubble is stored on both pages, each in its own
            // coordinates, so it can reach past the edge (below 0 or past 1):
            // either page redrawn alone still knows the bubble entire.
            val newA = (keptA + whole.map { fromPairPixels(it, width, heightA, 0f) })
                .sortedWith(compareBy({ it.top }, { it.left }))
            val newB = (keptB + whole.map {
                fromPairPixels(it, width, heightB, heightA.toFloat())
            }).sortedWith(compareBy({ it.top }, { it.left }))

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
                    // The fast form pins with a chapter run; the AI form
                    // stays a loose page, so the folder he picked only
                    // ever holds the finished chapter's one CBZ.
                    val pinA = if (form.tag == FAST_TAG) {
                        pinned || store.isPinned(form.keyA)
                    } else {
                        store.isPinned(form.keyA)
                    }
                    val pinB = if (form.tag == FAST_TAG) {
                        pinned || store.isPinned(form.keyB)
                    } else {
                        store.isPinned(form.keyB)
                    }
                    val uriA = store.write(form.keyA, newA, imageA, pinned = pinA, renderStyle = style)
                    val uriB = store.write(form.keyB, newB, imageB, pinned = pinB, renderStyle = style)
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
        }
        TranslateStore.timing(
            "r69 boundary=$index repaired bubbles=${whole.size} replaced=$replacedCount",
        )
        return 2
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

    fun submit(context: Context, loader: PageLoader, page: ContentPage, force: Boolean = false) =
        submitInternal(context, loader, page, force, userPage = true, chainNext = false)

    /**
     * x3: reading page by page in the pure AI engine prepares the
     * neighbour a cut bubble needs, instead of waiting for Ahmed to
     * reach it or download the chapter. The page he is on and the next
     * page go first (the reader's two slots); from there the rest of
     * the chapter continues one page at a time in the background, each
     * finished page starting the following one, so a jump ahead never
     * queues behind a whole chapter of background work. A page already
     * stored costs no AI call, a failed or rate-limited page stops the
     * walk (reaching it retries it as his page), and nothing here runs
     * for the fast or hybrid engines, whose behaviour is unchanged.
     */
    private fun prepareAiNeighbours(context: Context, loader: PageLoader, page: ContentPage) {
        if (TranslateSettings.engine(context) != TranslateEngine.AI) return
        if (aiConfig(context) == null) return
        val pages = ReaderPageListHolder.pages
        val index = pages.indexOfFirst { it.id == page.id }
        if (index < 0) return
        val chapterId = pages[index].chapterId
        val next = (index + 1 until pages.size).firstOrNull {
            !pages[it].isChapterBreak && pages[it].chapterId == chapterId
        }
        val previous = (index - 1 downTo 0).firstOrNull {
            !pages[it].isChapterBreak && pages[it].chapterId == chapterId
        }
        // Next first: it takes the second reader slot beside his page.
        next?.let {
            submitInternal(context, loader, pages[it].toContentPage(), force = false,
                userPage = false, chainNext = true)
        }
        // The previous page only when its AI form is not already stored:
        // a jump into the middle of a chapter can land on the lower half
        // of a cut bubble, and the pair cannot be repaired without it.
        previous?.let {
            val previousPage = pages[it].toContentPage()
            val store = cache(context)
            val overlay = TranslateSettings.isOverlayBackground(context)
            val config = aiConfig(context) ?: return@let
            // A Done state alone is not enough: it may be a fast page
            // from an earlier hybrid read, and the AI pair is what the
            // boundary repair needs.
            val stored = store.read(store.key(previousPage.id, overlay, aiTag(config))) != null ||
                store.hasNoText(previousPage.id)
            if (!stored) {
                submitInternal(context, loader, previousPage, force = false,
                    userPage = false, chainNext = false)
            }
        }
    }

    /** The background walk's next step, after a prepared page lands. */
    private fun chainAiNext(context: Context, loader: PageLoader, page: ContentPage) {
        if (TranslateSettings.engine(context) != TranslateEngine.AI) return
        if (aiConfig(context) == null) return
        if (System.currentTimeMillis() < aiPausedUntil) return
        if (!TranslateSettings.isEnabled(context)) return
        val pages = ReaderPageListHolder.pages
        val index = pages.indexOfFirst { it.id == page.id }
        if (index < 0) return
        val chapterId = pages[index].chapterId
        val next = (index + 1 until pages.size).firstOrNull {
            !pages[it].isChapterBreak && pages[it].chapterId == chapterId
        } ?: return
        submitInternal(context, loader, pages[next].toContentPage(), force = false,
            userPage = false, chainNext = true)
    }

    private fun submitInternal(
        context: Context,
        loader: PageLoader,
        page: ContentPage,
        force: Boolean,
        userPage: Boolean,
        chainNext: Boolean,
    ) {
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
        if (force) {
            // A retranslated page is a new reading: its boundaries are
            // checked again when it lands.
            boundaryAttempts.removeIf {
                it.substringBefore('|').toLongOrNull() == page.id ||
                    it.substringAfter('|').toLongOrNull() == page.id
            }
        }
        val state = TranslateStore.mutable(page.id)
        val current = state.value
        if (!force && current is TranslateState.Loading) {
            if (chainNext) aiChainPages.add(page.id)
            if (userPage) prepareAiNeighbours(context, loader, page)
            return
        }
        if (!force && (current is TranslateState.Done || current is TranslateState.Skipped)) {
            // Already stored -- from this session or an earlier one. Its
            // cut boundaries may never have been checked page by page.
            scheduleBoundaryRepair(context, loader, page)
            if (userPage) prepareAiNeighbours(context, loader, page)
            // A stored page in the background walk passes the walk on,
            // off this call stack: a long stored run must not recurse.
            if (chainNext) scope.launch { chainAiNext(context, loader, page) }
            return
        }
        if (jobs[page.id]?.isActive == true) {
            // His page is already on its way (perhaps as the prepared
            // neighbour): its own neighbour is prepared beside it now.
            if (chainNext) aiChainPages.add(page.id)
            if (userPage) prepareAiNeighbours(context, loader, page)
            return
        }
        state.value = TranslateState.Loading
        TranslateStore.record("request page=${page.id} engine=${TranslateSettings.engine(context)}")
        val job = scope.launch {
            try {
                withTimeout(PAGE_TIMEOUT_MS) {
                    runPage(context, loader, page, force, state, pinned = false)
                }
                // The page landed; if a bubble was cut at either edge and
                // the neighbour is already translated, make it whole now,
                // the way a whole-chapter run always has.
                if (state.value is TranslateState.Done || state.value is TranslateState.Skipped) {
                    scheduleBoundaryRepair(context, loader, page)
                    if (chainNext || aiChainPages.remove(page.id)) {
                        chainAiNext(context, loader, page)
                    }
                } else {
                    // A failed or rate-limited page stops the walk;
                    // reaching it retries it as his page.
                    aiChainPages.remove(page.id)
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                aiChainPages.remove(page.id)
                state.value = TranslateState.Idle
                TranslateStore.record("page timeout page=${page.id}")
            }
        }
        jobs[page.id] = job
        // Beside his page, not after it: the neighbour a cut bubble
        // needs is ready when his page lands, and the repair above can
        // then run before he scrolls into the cut half.
        if (userPage) prepareAiNeighbours(context, loader, page)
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
        chapterAi: AiConfig? = null,
        previousPageId: Long = 0L,
        reuseIsAi: Boolean = false,
    ) {
        val store = cache(context)
        val overlay = TranslateSettings.isOverlayBackground(context)
        // x2: a chapter download with an AI engine selected runs the AI
        // on every page, even over reused fast blocks; blocks already
        // translated by that AI are only mirrored into the packed form.
        val config = when {
            reuseIsAi -> null
            chapterAi != null -> chapterAi
            fastOnly || reuseBlocks != null -> null
            else -> aiConfig(context)
        }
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
        // A chapter AI page is drawn fast first, then replaced by the AI
        // page, whichever AI mode is selected: if the AI call fails, the
        // chapter still packs a translated page instead of a blank one.
        val mode = when {
            chapterAi != null -> TranslateEngine.HYBRID
            fastOnly -> TranslateEngine.FAST
            else -> TranslateSettings.engine(context)
        }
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
                if (!force && !fastOnly && chapterAi == null) {
                    val hit = hydrate(context, page.id) as? TranslateState.Done
                    if (hit != null) {
                        state.value = hit
                        preloaded?.let { if (!it.isRecycled) it.recycle() }
                        return@withPermit
                    }
                }
                val fetchStarted = System.currentTimeMillis()
                val loaded = preloaded?.takeIf { !it.isRecycled } ?: loadBitmap(context, loader, page)
                fetchMs = System.currentTimeMillis() - fetchStarted
                val page_ = loaded ?: throw IllegalStateException("page image is not available")
                bitmap = page_
                val rawBlocks = reuseBlocks ?: run {
                    val ocrStarted = System.currentTimeMillis()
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
                    publish(
                        context, page_, page.id, fastBlocks, overlay,
                        store.key(page.id, overlay, FAST_TAG), state, "fast", pinned,
                        // Reused AI blocks redraw their own form too, so a
                        // stale drawing never sends the page back to the AI.
                        mirrorKey = if (reuseIsAi && chapterAi != null) {
                            store.key(page.id, overlay, aiTag(chapterAi))
                        } else {
                            null
                        },
                        mirrorPinned = false,
                    )
                    renderMs += System.currentTimeMillis() - renderStarted
                }

                if (config != null) {
                    if (mode == TranslateEngine.AI) {
                        // nothing was drawn yet: the AI answer is the only page
                    }
                    if (System.currentTimeMillis() < aiPausedUntil) {
                        if (chapterAi == null) {
                            TranslateStore.record("ai skipped page=${page.id} rate limited")
                            if (mode == TranslateEngine.AI) {
                                throw IllegalStateException("ai rate limited")
                            }
                            return@withPermit
                        }
                        // A chapter download waits the pause out instead of
                        // silently packing fast pages under an AI choice.
                        val waitMs = aiPausedUntil - System.currentTimeMillis()
                        TranslateStore.record(
                            "ai chapter page=${page.id} waiting ${waitMs}ms rate limit",
                        )
                        delay(waitMs + 500L)
                    }
                    val translated = try {
                        val translateStarted = System.currentTimeMillis()
                        val previous = if (previousPageId != 0L) {
                            storedContext(context, previousPageId, config, overlay)
                        } else {
                            previousContext(context, page, config, overlay)
                        }
                        val call: suspend () -> List<String> = {
                            ai.translate(
                                config,
                                blocks.map { it.original },
                                previous,
                                ReaderPageListHolder.mangaTitle,
                                glossary = session.glossaryFor(blocks.map { it.original }),
                            )
                        }
                        // Chapter AI calls run one at a time, however many
                        // page workers OCR in parallel: the endpoint's rate
                        // limit is the chapter's speed limit, honestly.
                        val answer = if (chapterAi != null) aiGate.withLock { call() } else call()
                        answer.also {
                            translateMs += System.currentTimeMillis() - translateStarted
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        TranslateStore.record("ai failed page=${page.id}: ${e.message}")
                        if (e.message?.contains("429") == true) {
                            aiPausedUntil = System.currentTimeMillis() + AI_PAUSE_MS
                        }
                        // Chapter AI failure is a failed page, retried once
                        // by the caller over the fast page already stored;
                        // it is never quietly counted as an AI page.
                        if (mode == TranslateEngine.AI || chapterAi != null) throw e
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
                        if (chapterAi != null) {
                            throw IllegalStateException("ai returned no text")
                        }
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
                        // The AI form stays loose; in a chapter download
                        // the same AI page is mirrored under the fast key,
                        // which is the form packing, offline lookup and
                        // chapter status already speak -- so the CBZ that
                        // packs is the AI chapter, with no second archive.
                        pinned = if (chapterAi != null) false else pinned,
                        mirrorKey = if (chapterAi != null) {
                            store.key(page.id, overlay, FAST_TAG)
                        } else {
                            null
                        },
                        mirrorPinned = pinned,
                    )
                    renderMs += System.currentTimeMillis() - aiRenderStarted
                    TranslateStore.record("ai page=${page.id} model=${config.model} bubbles=${aiBlocks.size}")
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
        mirrorKey: String? = null,
        mirrorPinned: Boolean = false,
    ) {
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
                "rect=${report.lastLeft},${report.lastTop},${report.lastRight},${report.lastBottom}",
        )
        val uri = store.write(key, blocks, rendered, pinned, style)
        if (mirrorKey != null && mirrorKey != key) {
            store.write(mirrorKey, blocks, rendered, mirrorPinned, style)
        }
        if (rendered !== source) rendered.recycle()
        state.value = TranslateState.Done(blocks, uri)
        TranslateStore.record("done page=$pageId blocks=${blocks.size} $tag")
        if (!pinned && mirrorKey == null) {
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
        chapterAi: AiConfig? = null,
        previousPageId: Long = 0L,
    ): PageOutcome {
        val store = cache(context)
        val overlay = TranslateSettings.isOverlayBackground(context)
        if (store.hasNoText(page.id)) {
            // Read once, no usable text: settled, so it is not downloaded and read again.
            preloaded?.let { if (!it.isRecycled) it.recycle() }
            return PageOutcome.DONE
        }
        val cachedKey = store.key(page.id, overlay, FAST_TAG)
        val aiKey = chapterAi?.let { store.key(page.id, overlay, aiTag(it)) }
        // A page already inside a finished chapter's CBZ is Ahmed's
        // chapter as packed; an AI re-download does not rewrite the
        // archive under him. Deleting the translation first is how a
        // packed chapter is downloaded again in another engine.
        val archived = store.isArchivedComplete(cachedKey)
        val fastCurrent = store.hasCurrentPage(cachedKey)
        val aiCurrent = aiKey == null || store.hasCurrentPage(aiKey)
        // Both forms stored is not enough: a chapter read hybrid page by
        // page holds a fast form and an AI form with different words, and
        // packing speaks the fast form. The AI page must be mirrored into
        // it, or the CBZ would quietly be the fast chapter.
        val aiMirrored = aiKey == null || archived || run {
            val fastBlocks = store.read(cachedKey)?.first
            val aiBlocks = store.read(aiKey)?.first
            fastBlocks != null && aiBlocks != null &&
                fastBlocks.map { it.original to it.translated } ==
                aiBlocks.map { it.original to it.translated }
        }
        if (fastCurrent && aiCurrent && aiMirrored) {
            if (pinned) store.promote(cachedKey)
            hydrate(context, page.id)
            preloaded?.let { if (!it.isRecycled) it.recycle() }
            return PageOutcome.DONE
        }
        // A page translated by an older renderer keeps its translation: only the drawing is redone.
        // Blocks from an older translation layer are not reused: the page
        // retranslates with the current one instead of only being redrawn.
        // With chapter AI, current AI blocks are reused as the AI page
        // (only their packed mirror is missing), and current fast blocks
        // are reused as the AI call's input, so neither OCR nor the free
        // translation runs again for a page that already has them.
        fun reuseBlocks(): Pair<List<TranslateBlock>?, Boolean> {
            if (aiKey != null) {
                store.read(aiKey)?.first
                    ?.takeIf { store.isTranslationCurrent(aiKey) }
                    ?.let { return it to true }
            }
            val fast = store.read(cachedKey)?.first
                ?.takeIf { store.isTranslationCurrent(cachedKey) }
            return fast to false
        }
        repeat(2) { attempt ->
            val (reuse, reuseIsAi) = reuseBlocks()
            val state = TranslateStore.mutable(page.id)
            val remembered = state.value
            if (remembered is TranslateState.Done) {
                // Only a Done whose file is still there AND whose stored
                // page is current in the form this run packs is done. A
                // remembered Done from before a deletion, or a fast page
                // in an AI chapter run, is work, not a result.
                val storedCurrent = store.hasCurrentPage(cachedKey) &&
                    (aiKey == null || store.hasCurrentPage(aiKey) ||
                        store.isArchivedComplete(cachedKey)) &&
                    aiMirrored
                if (remembered.imageUri.isReadable() && storedCurrent) {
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
                // An AI chapter page may wait out a rate-limit pause and
                // still make its call; the fast page's budget would kill
                // it mid-wait and count an honest wait as a failure.
                withTimeout(if (chapterAi != null) AI_PAGE_TIMEOUT_MS else PAGE_TIMEOUT_MS) {
                    runPage(
                        context,
                        loader,
                        page,
                        reuse != null,
                        state,
                        pinned,
                        fastOnly = chapterAi == null,
                        reuseBlocks = reuse,
                        preloaded = if (attempt == 0) preloaded else null,
                        queued = true,
                        chapterSession = chapterSession,
                        chapterAi = chapterAi,
                        previousPageId = previousPageId,
                        reuseIsAi = reuseIsAi,
                    )
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                error = e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                error = e
            }
            if (state.value is TranslateState.Done) {
                // In an AI chapter run a Done is only done when the AI
                // form landed; a fast page under a failed AI call is the
                // retry's input, not the result.
                if (aiKey == null || store.hasCurrentPage(aiKey)) {
                    return PageOutcome.DONE
                }
                TranslateStore.record("ai page=${page.id} not stored, retrying")
            }
            if (state.value is TranslateState.Skipped) return PageOutcome.SKIPPED
            error?.let {
                TranslateStore.record(
                    "page retry page=${page.id} attempt=${attempt + 1}: ${it.message ?: it::class.java.simpleName}",
                )
            }
        }
        // Given up: the reader draws the original page for it. A fast page
        // stored along the way stays stored and still packs, so an AI
        // chapter that hit its limit is a partial chapter, not a blank.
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
                submitInternal(context, loader, next.toContentPage(), force = false,
                    userPage = false, chainNext = false)
                added++
            }
            i++
        }
    }

    /**
     * Translates every page of a chapter and pins the result, so a downloaded
     * chapter reads translated offline. The selected engine is the chapter's
     * engine: fast stays fast, and an AI engine (AI or hybrid, with a key)
     * translates every page through the AI and packs that AI chapter.
     * Suspend: chapters queue one after another.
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
        // x2: the engine Ahmed selected is the download engine. AI or
        // hybrid with a key downloads through the AI; fast is unchanged.
        // An AI engine with no key cannot run, so the chapter falls back
        // to fast and says so in the log instead of pretending.
        val chapterAi = aiConfig(context)
        if (TranslateSettings.engine(context) != TranslateEngine.FAST && chapterAi == null) {
            TranslateStore.record(
                "chapter=$chapterId ai engine selected but no key, fast download",
            )
        }
        val missing = pages.filter { page ->
            val key = chapterStore.key(page.id, overlayFlag, FAST_TAG)
            if (chapterStore.hasNoText(page.id)) return@filter false
            if (!chapterStore.hasCurrentPage(key)) return@filter true
            // Packed already: the archive is his finished chapter and an
            // AI re-download never rewrites it (delete first to redo it).
            if (chapterAi == null || chapterStore.isArchivedComplete(key)) {
                return@filter false
            }
            // Fast page stored loose: the AI still owes this page when
            // its AI form is missing, or when the packed form does not
            // yet carry the AI words (read hybrid, then downloaded).
            val aiKey = chapterStore.key(page.id, overlayFlag, aiTag(chapterAi))
            if (!chapterStore.hasCurrentPage(aiKey)) return@filter true
            val fastBlocks = chapterStore.read(key)?.first
            val aiBlocks = chapterStore.read(aiKey)?.first
            fastBlocks == null || aiBlocks == null ||
                fastBlocks.map { it.original to it.translated } !=
                aiBlocks.map { it.original to it.translated }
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
        TranslateStore.record(
            "chapter start chapter=$chapterId pages=${pages.size} " +
                "engine=${chapterAi?.let { "ai ${it.model}" } ?: "fast"} missing=${missing.size}",
        )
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
        val previousIds = pages.mapIndexed { index, page ->
            page.id to (pages.getOrNull(index - 1)?.id ?: 0L)
        }.toMap()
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
                                translateOnePage(
                                    context, loader, page, pinned = true,
                                    preloaded = preloaded,
                                    chapterSession = chapterSession,
                                    chapterAi = chapterAi,
                                    previousPageId = previousIds[page.id] ?: 0L,
                                )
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
            applyChapterReview(context, loader, pages, chapterSession, overlayFlag, chapterAi)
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
    private const val AI_PAUSE_MS = 60_000L

    /** A page that has not finished by then is a page that will not finish: give up and move on. */
    private const val PAGE_TIMEOUT_MS = 90_000L

    /** Chapter AI page budget: one rate-limit pause plus the call itself. */
    private const val AI_PAGE_TIMEOUT_MS = 240_000L

    /** How long the ring stays on the row at least, so a fast run still reads as a run. */
    private const val MIN_VISIBLE_MS = 500L
}
