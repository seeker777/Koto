#!/usr/bin/env python3
"""Koto x4: one page, one writer. The boundary repair is never overwritten by a page run.

Ahmed's chapter, page by page: the cut caption is repaired, then the page comes back as the
fragment it was before. The repair writes both pages; a page run that lands after it writes the
page's own single-page drawing over the repair, so the fragment returns. This makes the two
writers take a lock per page, and makes the repair re-read both pages once it holds them.
"""
import pathlib
import sys

root = pathlib.Path.cwd()
RUNNER = 'app/src/main/kotlin/org/skepsun/kototoro/reader/mangatranslate/TranslateRunner.kt'
GRADLE = 'app/build.gradle'


def die(message):
    print('x4: ' + message)
    sys.exit(1)


def read(path):
    return (root / path).read_text(encoding='utf-8')


def write(path, text):
    (root / path).write_text(text, encoding='utf-8')


def rep(path, old, new, count=1):
    text = read(path)
    found = text.count(old)
    if found != count:
        die('%s: expected %d occurrence(s) of %r, found %d' % (path, count, old[:80], found))
    write(path, text.replace(old, new))


# --- 1. the per-page locks ---------------------------------------------------
rep(RUNNER,
    '    /** Reader page boundaries already checked this session, "upperId|lowerId". */\n'
    '    private val boundaryAttempts = ConcurrentHashMap.newKeySet<String>()\n',
    '    /** Reader page boundaries already checked this session, "upperId|lowerId". */\n'
    '    private val boundaryAttempts = ConcurrentHashMap.newKeySet<String>()\n'
    '\n'
    '    /**\n'
    '     * x4: one lock per page. A page run and a boundary repair both write a page\'s blocks and\n'
    '     * image, and the last writer wins: a run that landed after a repair put the page\'s own\n'
    '     * single-page drawing back, fragment and all, so the repair looked like it had never run.\n'
    '     */\n'
    '    private val pageLocks = ConcurrentHashMap<Long, Mutex>()\n'
    '\n'
    '    private fun lockFor(pageId: Long): Mutex = pageLocks.getOrPut(pageId) { Mutex() }\n'
    '\n'
    '    /** Both pages of a boundary, locked in ascending id order so two repairs cannot deadlock. */\n'
    '    private suspend fun <T> withPageLocks(a: Long, b: Long, block: suspend () -> T): T {\n'
    '        if (a == b) return lockFor(a).withLock { block() }\n'
    '        val first = lockFor(minOf(a, b))\n'
    '        val second = lockFor(maxOf(a, b))\n'
    '        return first.withLock { second.withLock { block() } }\n'
    '    }\n')

# --- 2. publish takes the page lock -----------------------------------------
rep(RUNNER,
    '    private fun publish(\n'
    '        context: Context,\n'
    '        source: Bitmap,\n'
    '        pageId: Long,\n'
    '        blocks: List<TranslateBlock>,\n'
    '        overlay: Boolean,\n'
    '        key: String,\n'
    '        state: MutableStateFlow<TranslateState>,\n'
    '        tag: String,\n'
    '        pinned: Boolean,\n'
    '        mirrorKey: String? = null,\n'
    '        mirrorPinned: Boolean = false,\n'
    '    ) {\n',
    '    private suspend fun publish(\n'
    '        context: Context,\n'
    '        source: Bitmap,\n'
    '        pageId: Long,\n'
    '        blocks: List<TranslateBlock>,\n'
    '        overlay: Boolean,\n'
    '        key: String,\n'
    '        state: MutableStateFlow<TranslateState>,\n'
    '        tag: String,\n'
    '        pinned: Boolean,\n'
    '        mirrorKey: String? = null,\n'
    '        mirrorPinned: Boolean = false,\n'
    '    ) = lockFor(pageId).withLock {\n'
    '        publishLocked(\n'
    '            context, source, pageId, blocks, overlay, key, state, tag, pinned,\n'
    '            mirrorKey, mirrorPinned,\n'
    '        )\n'
    '    }\n'
    '\n'
    '    private fun publishLocked(\n'
    '        context: Context,\n'
    '        source: Bitmap,\n'
    '        pageId: Long,\n'
    '        blocks: List<TranslateBlock>,\n'
    '        overlay: Boolean,\n'
    '        key: String,\n'
    '        state: MutableStateFlow<TranslateState>,\n'
    '        tag: String,\n'
    '        pinned: Boolean,\n'
    '        mirrorKey: String?,\n'
    '        mirrorPinned: Boolean,\n'
    '    ) {\n')

# --- 3. the repair: locks first, then re-read both pages --------------------
rep(RUNNER,
    '    /** 0 = not triggered, 1 = read across the cut, 2 = a bubble was made whole. */\n'
    '    private suspend fun repairOneBoundary(\n'
    '        context: Context,\n'
    '        pageA: ContentPage,\n'
    '        pageB: ContentPage,\n'
    '        bitmapA: Bitmap,\n'
    '        bitmapB: Bitmap,\n'
    '        session: TranslateSession,\n'
    '        overlay: Boolean,\n'
    '        index: Int,\n'
    '        aiConfig: AiConfig? = null,\n'
    '        pinned: Boolean = true,\n'
    '    ): Int {\n',
    '    /**\n'
    '     * 0 = not triggered, 1 = read across the cut, 2 = a bubble was made whole, 3 = the AI\n'
    '     * crossing could not run and both pages were kept for a later try.\n'
    '     *\n'
    '     * x4: both pages are locked for the whole repair, and their blocks are read again once\n'
    '     * the locks are held. A repair computed against a pair that a page run has rewritten in\n'
    '     * the meantime is dropped instead of written, and no page run can land on top of it.\n'
    '     */\n'
    '    private suspend fun repairOneBoundary(\n'
    '        context: Context,\n'
    '        pageA: ContentPage,\n'
    '        pageB: ContentPage,\n'
    '        bitmapA: Bitmap,\n'
    '        bitmapB: Bitmap,\n'
    '        session: TranslateSession,\n'
    '        overlay: Boolean,\n'
    '        index: Int,\n'
    '        aiConfig: AiConfig? = null,\n'
    '        pinned: Boolean = true,\n'
    '        aiOnly: Boolean = false,\n'
    '    ): Int {\n'
    '        val lockStore = cache(context)\n'
    '        val keyA = lockStore.key(pageA.id, overlay, FAST_TAG)\n'
    '        val keyB = lockStore.key(pageB.id, overlay, FAST_TAG)\n'
    '        val beforeA = lockStore.read(keyA)?.first\n'
    '        val beforeB = lockStore.read(keyB)?.first\n'
    '        return withPageLocks(pageA.id, pageB.id) {\n'
    '            val nowA = lockStore.read(keyA)?.first\n'
    '            val nowB = lockStore.read(keyB)?.first\n'
    '            if (beforeA != nowA || beforeB != nowB) {\n'
    '                0\n'
    '            } else {\n'
    '                repairOneBoundaryLocked(\n'
    '                    context, pageA, pageB, bitmapA, bitmapB, session, overlay, index,\n'
    '                    aiConfig, pinned, aiOnly,\n'
    '                )\n'
    '            }\n'
    '        }\n'
    '    }\n'
    '\n'
    '    private suspend fun repairOneBoundaryLocked(\n'
    '        context: Context,\n'
    '        pageA: ContentPage,\n'
    '        pageB: ContentPage,\n'
    '        bitmapA: Bitmap,\n'
    '        bitmapB: Bitmap,\n'
    '        session: TranslateSession,\n'
    '        overlay: Boolean,\n'
    '        index: Int,\n'
    '        aiConfig: AiConfig?,\n'
    '        pinned: Boolean,\n'
    '        aiOnly: Boolean,\n'
    '    ): Int {\n')

# --- 4. a failed AI crossing never writes a free page into the AI form ------
rep(RUNNER,
    '        var whole: List<TranslateBlock> = emptyList()\n'
    '        if (aiConfig != null && aiForm != null) {\n',
    '        var whole: List<TranslateBlock> = emptyList()\n'
    '        var aiCrossingFailed = false\n'
    '        if (aiConfig != null && aiForm != null) {\n')

rep(RUNNER,
    '                TranslateStore.timing(\n'
    '                    "x2 boundary=$index ai crossing failed, free path: " +\n'
    '                        (e.message ?: e::class.java.simpleName),\n'
    '                )\n'
    '                emptyList()\n'
    '            }\n'
    '        }\n'
    '        if (whole.isEmpty()) {\n',
    '                aiCrossingFailed = true\n'
    '                TranslateStore.timing(\n'
    '                    "x2 boundary=$index ai crossing failed, free path: " +\n'
    '                        (e.message ?: e::class.java.simpleName),\n'
    '                )\n'
    '                emptyList()\n'
    '            }\n'
    '        }\n'
    '        if (aiCrossingFailed && aiOnly) {\n'
    '            // A free translation written into the AI form would be a fast page\n'
    '            // pretending to be the AI one: keep both pages and try again later.\n'
    '            TranslateStore.timing("x2 boundary=$index ai crossing kept for a later try")\n'
    '            return 3\n'
    '        }\n'
    '        if (whole.isEmpty()) {\n')

# --- 5. the reader gate accepts an AI pair when there is no fast pair -------
rep(RUNNER,
    '        fun stored(page: ContentPage, tag: String): List<TranslateBlock>? =\n'
    '            store.read(store.key(page.id, overlay, tag))?.first\n'
    '                ?: if (tag == FAST_TAG && store.hasNoText(page.id)) emptyList() else null\n'
    '        val blocksA = stored(pageA, FAST_TAG)\n'
    '        val blocksB = stored(pageB, FAST_TAG)\n'
    '        if (blocksA == null || blocksB == null) {\n'
    '            boundaryAttempts.remove(attempt)\n'
    '            return\n'
    '        }\n'
    '        if (store.isArchivedKey(store.key(pageA.id, overlay, FAST_TAG)) ||\n'
    '            store.isArchivedKey(store.key(pageB.id, overlay, FAST_TAG))\n'
    '        ) {\n'
    '            return\n'
    '        }\n'
    '        // Cheap gate first, on stored blocks alone: widths are unknown\n'
    '        // until an image loads, so edge proximity is judged in page\n'
    '        // fractions here and exactly inside repairOneBoundary. A bubble\n'
    '        // hard against the cut, or lines on both sides of it, passes;\n'
    '        // anything else never loads the neighbour.\n'
    '        val aiTag = config?.let { aiTag(it) } ?: settingsAiTag(context)\n'
    '        val forms = listOfNotNull(\n'
    '            blocksA to blocksB,\n'
    '            stored(pageA, aiTag)?.let { a -> stored(pageB, aiTag)?.let { b -> a to b } },\n'
    '        )\n',
    '        fun stored(page: ContentPage, tag: String): List<TranslateBlock>? =\n'
    '            store.read(store.key(page.id, overlay, tag))?.first\n'
    '                ?: if (tag == FAST_TAG && store.hasNoText(page.id)) emptyList() else null\n'
    '        val aiTag = config?.let { aiTag(it) } ?: settingsAiTag(context)\n'
    '        // x4: a page read in the pure AI engine stores only its AI form, so requiring the\n'
    '        // fast pair here is exactly why a cut caption was never repaired on that path. A\n'
    '        // complete pair in either form is enough; with no AI engine the fast pair still is.\n'
    '        val fastA = stored(pageA, FAST_TAG)\n'
    '        val fastB = stored(pageB, FAST_TAG)\n'
    '        val fastPair = if (fastA != null && fastB != null) fastA to fastB else null\n'
    '        val aiA = if (config != null) stored(pageA, aiTag) else null\n'
    '        val aiB = if (config != null) stored(pageB, aiTag) else null\n'
    '        val aiPair = if (aiA != null && aiB != null) aiA to aiB else null\n'
    '        if (fastPair == null && aiPair == null) {\n'
    '            // The neighbour\'s form has not landed yet; its own finish schedules this again.\n'
    '            boundaryAttempts.remove(attempt)\n'
    '            return\n'
    '        }\n'
    '        val guardedKeys = listOfNotNull(\n'
    '            store.key(pageA.id, overlay, FAST_TAG),\n'
    '            store.key(pageB.id, overlay, FAST_TAG),\n'
    '            if (aiPair != null) store.key(pageA.id, overlay, aiTag) else null,\n'
    '            if (aiPair != null) store.key(pageB.id, overlay, aiTag) else null,\n'
    '        )\n'
    '        if (guardedKeys.any { store.isArchivedKey(it) }) return\n'
    '        // Cheap gate first, on stored blocks alone: widths are unknown\n'
    '        // until an image loads, so edge proximity is judged in page\n'
    '        // fractions here and exactly inside repairOneBoundary. A bubble\n'
    '        // hard against the cut, or lines on both sides of it, passes;\n'
    '        // anything else never loads the neighbour.\n'
    '        val forms = listOfNotNull(fastPair, aiPair)\n')

# --- 6. the reader repair passes aiOnly and releases a kept boundary --------
rep(RUNNER,
    '            repairOneBoundary(\n'
    '                context, pageA, pageB, first, second, session, overlay, index,\n'
    '                config, pinned = false,\n'
    '            )\n',
    '            val outcome = repairOneBoundary(\n'
    '                context, pageA, pageB, first, second, session, overlay, index,\n'
    '                config, pinned = false,\n'
    '                aiOnly = fastPair == null && aiPair != null,\n'
    '            )\n'
    '            // Kept for a later try: the neighbour finishing or the page being opened again\n'
    '            // schedules this boundary once more, with no retry loop of its own.\n'
    '            if (outcome == 3) boundaryAttempts.remove(attempt)\n')

# --- 7. a page run waits for a repair that owns the page --------------------
rep(RUNNER,
    '        val job = scope.launch {\n'
    '            try {\n'
    '                withTimeout(PAGE_TIMEOUT_MS) {\n'
    '                    runPage(context, loader, page, force, state, pinned = false)\n'
    '                }\n',
    '        val job = scope.launch {\n'
    '            try {\n'
    '                // x4: a boundary repair owns this page while it runs. Wait for it, then take\n'
    '                // the page it wrote instead of translating the page a second time over it.\n'
    '                lockFor(page.id).withLock { }\n'
    '                if (!force && state.value is TranslateState.Done) {\n'
    '                    scheduleBoundaryRepair(context, loader, page)\n'
    '                    return@launch\n'
    '                }\n'
    '                withTimeout(PAGE_TIMEOUT_MS) {\n'
    '                    runPage(context, loader, page, force, state, pinned = false)\n'
    '                }\n')

# --- version ---------------------------------------------------------------
gradle = read(GRADLE)
if gradle.count('\t\tversionCode = 1404') != 1:
    die('expected versionCode 1404')
write(GRADLE, gradle.replace('\t\tversionCode = 1404', '\t\tversionCode = 1405'))

# --- post-conditions --------------------------------------------------------
text = read(RUNNER)
for needle in (
    'private val pageLocks',
    'private suspend fun publish(',
    'private fun publishLocked(',
    'private suspend fun repairOneBoundaryLocked(',
    'aiCrossingFailed && aiOnly',
    'val aiPair = if (aiA != null && aiB != null) aiA to aiB else null',
    'if (outcome == 3) boundaryAttempts.remove(attempt)',
    'lockFor(page.id).withLock { }',
):
    if needle not in text:
        die('missing after patch: ' + needle)
if read(GRADLE).count('versionCode = 1405') != 1:
    die('version not bumped')

print('x4: per-page locks, repair re-reads under the lock, AI pair gate, aiOnly kept for retry')
