package org.skepsun.kototoro.reader.mangatranslate

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Disk cache for translated pages: the rendered page (overlay baked in) plus the blocks, so a
 * page he already read opens translated with no network at all. Lives in filesDir, not cacheDir,
 * because the system may wipe cacheDir under storage pressure.
 */
class TranslateCache(context: Context) {

    private val appContext = context.applicationContext

    /** Finished chapters live in one archive each, beside the scratch pages. */
    private val archive by lazy { TranslateArchive(appContext) }

    /** The folder he chose for translation files, or the app's own folder until he picks one. */
    private val root: File
        get() = TranslateSettings.storageRoot(appContext)

    /** Translations of downloaded chapters live here and are never evicted. */
    private val pinnedRoot: File
        get() = File(root, "pinned")

    /**
     * Pages translated while reading are a cache, not a download: they live in the app's own
     * folder, so the folder he picked only ever holds finished chapters, one CBZ each under
     * Translated/<manga>/, instead of hundreds of hash-named page files.
     */
    private val scratchRoot: File
        get() = File(appContext.filesDir, "manga-translate-cache")



    init {
        // A layout change in the renderer makes every stored page stale: drop them once per version.
        val marker = File(scratchRoot, ".version")
        val stored = runCatching { marker.readText().trim().toInt() }.getOrNull()
        if (stored != VERSION) {
            // Only the scratch cache goes stale. Finished chapters in the folder he picked are
            // his, and a layout bump never takes them.
            scratchRoot.deleteRecursively()
            scratchRoot.mkdirs()
            runCatching { marker.writeText(VERSION.toString()) }
        }
        if (!SWEPT.getAndSet(true)) {
            // Off the drawing path: moving the old loose pages and dropping the originals r40
            // kept must never stand between a tap and the first page.
            Thread {
                runCatching { migrateScratch() }
                runCatching { cleanupArchivedLoose() }
                runCatching { sweep() }
            }.apply { isDaemon = true }.start()
        }
    }

    fun key(pageId: Long, overlay: Boolean, engine: String): String =
        keyFor(pageId, overlay, engine, TranslateSettings.sourceLanguage())

    private fun keyFor(pageId: Long, overlay: Boolean, engine: String, language: String): String {
        val raw = "$VERSION|$pageId|$language|${TranslateSettings.TARGET_LANGUAGE}|$overlay|$engine"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun read(key: String): Pair<List<TranslateBlock>, Uri>? =
        readFromArchive(key) ?: readFrom(pinnedRoot, key) ?: readFrom(scratchRoot, key)

    /** Whether this page is already inside a finished chapter's archive. */
    fun isArchivedKey(key: String): Boolean = archive.chapterOfKey(key) != null

    /** Whether a finished chapter's archive holds both halves of this page. */
    fun isArchivedComplete(key: String): Boolean {
        val chapterId = archive.chapterOfKey(key) ?: return false
        val entries = archive.entries(chapterId)
        return "$key.jpg" in entries && "$key.json" in entries
    }

    /**
     * Whether this page needs no work in a chapter run. A page inside a finished chapter's
     * archive counts as done whatever renderer drew it: re-rendering archived pages on a
     * re-tap was a full chapter of work that never landed in the archive. Only loose pages
     * are redrawn when the renderer or the style changes.
     */
    fun hasCurrentPage(key: String): Boolean {
        if (isArchivedComplete(key)) return true
        val known = storeNames()
        if ("$key.jpg" !in known || "$key.json" !in known) return false
        return isRenderCurrent(key) && isTranslationCurrent(key)
    }

    /** A page whose chapter was finished: extract it from the chapter's archive. */
    private fun readFromArchive(key: String): Pair<List<TranslateBlock>, Uri>? {
        val chapterId = archive.chapterOfKey(key) ?: return null
        val picture = archive.extractPage(chapterId, key) ?: return null
        val blocks = archive.readBlocks(chapterId, key)?.let(::decode) ?: return null
        return blocks to Uri.fromFile(picture)
    }

    private fun readFrom(dir: File, key: String): Pair<List<TranslateBlock>, Uri>? {
        val json = File(dir, "$key.json")
        val jpg = File(dir, "$key.jpg")
        if (!json.isFile || !jpg.isFile) return null
        return try {
            val blocks = decode(json.readText())
            val now = System.currentTimeMillis()
            json.setLastModified(now)
            jpg.setLastModified(now)
            blocks to Uri.fromFile(jpg)
        } catch (e: Exception) {
            json.delete()
            jpg.delete()
            null
        }
    }

    fun isPinned(key: String): Boolean =
        (File(pinnedRoot, "$key.jpg").isFile && File(pinnedRoot, "$key.json").isFile) ||
            archive.chapterOfKey(key) != null

    fun write(
        key: String,
        blocks: List<TranslateBlock>,
        bitmap: Bitmap,
        pinned: Boolean = false,
        renderStyle: String = TranslateSettings.renderStyle(appContext),
    ): Uri {
        val dir = if (pinned && archive.chapterOfKey(key) == null) pinnedRoot else scratchRoot
        dir.mkdirs()
        val jpg = File(dir, "$key.jpg")
        val json = File(dir, "$key.json")
        val jpgPart = File(dir, "$key.jpg.part")
        FileOutputStream(jpgPart).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out) }
        jpgPart.renameTo(jpg)
        val jsonPart = File(dir, "$key.json.part")
        jsonPart.writeText(encode(blocks, renderStyle))
        jsonPart.renameTo(json)
        if (dir == scratchRoot) trim()
        forgetNames()
        return Uri.fromFile(jpg)
    }

    /**
     * Keeps a translation that was made while reading. The page being displayed keeps its file in
     * place, so it is copied, not moved.
     */
    fun promote(key: String) {
        // Already packed: promoting it again would only recreate the loose files r41 removed.
        if (archive.chapterOfKey(key) != null) return
        forgetNames()
        val source = File(scratchRoot, "$key.jpg")
        val target = File(pinnedRoot, "$key.jpg")
        if (target.isFile) return
        pinnedRoot.mkdirs()
        runCatching {
            if (source.isFile) source.copyTo(target, overwrite = true)
            val sourceJson = File(scratchRoot, "$key.json")
            if (sourceJson.isFile) sourceJson.copyTo(File(pinnedRoot, "$key.json"), overwrite = true)
        }
    }

    /** The key of a stored translation of this page, whichever folder it is in. */
    /**
     * The names of the files in the store, read once and reused until something is written. Asking
     * "is this page stored?" a page at a time cost a stat per page per chapter, and a details screen
     * with a few hundred translated chapters spent seconds doing nothing but that.
     */
    @Volatile
    private var names: Set<String>? = null

    private fun storeNames(): Set<String> {
        names?.let { return it }
        val collected = HashSet<String>(1024)
        scratchRoot.list()?.let { collected.addAll(it) }
        pinnedRoot.list()?.let { collected.addAll(it) }
        names = collected
        return collected
    }

    private fun forgetNames() {
        names = null
    }

    /** The stored key of every page in the list, or null where nothing is stored. */
    fun storedKeys(pageIds: List<Long>, chapterId: Long? = null): List<String?> {
        val archived = chapterId?.let { archive.storedKeys(it) }.orEmpty()
        val known = storeNames()
        return pageIds.map { pageId ->
            val plain = key(pageId, false, "fast")
            val overlay = key(pageId, true, "fast")
            when {
                archived.contains(plain) -> plain
                archived.contains(overlay) -> overlay
                known.contains("$plain.jpg") -> plain
                known.contains("$overlay.jpg") -> overlay
                else -> null
            }
        }
    }

    /** How many of these pages were read and had no usable text. */
    fun settledPages(pageIds: List<Long>): Int {
        val known = storeNames()
        return pageIds.count { known.contains(noTextName(it)) }
    }

    fun hasManifest(chapterId: Long): Boolean =
        File(pinnedRoot, "pages-$chapterId.txt").isFile || archive.isArchived(chapterId)

    fun findKey(pageId: Long): String? {
        for (overlay in booleanArrayOf(false, true)) {
            val key = key(pageId, overlay, "fast")
            if (archive.chapterOfKey(key) != null ||
                File(scratchRoot, "$key.jpg").isFile ||
                File(pinnedRoot, "$key.jpg").isFile
            ) {
                return key
            }
        }
        return null
    }

    /** The pages of a chapter, so a chapter can be checked without opening it again. */
    fun writeManifest(chapterId: Long, pageIds: List<Long>) {
        if (archive.isArchived(chapterId)) return
        pinnedRoot.mkdirs()
        runCatching { File(pinnedRoot, "pages-$chapterId.txt").writeText(pageIds.joinToString(",")) }
    }

    /**
     * Remembers a chapter's page ids in reading order, beside its manifest. Unlike the
     * manifest this survives packing: it is how a page opened from the downloaded copy
     * (local page id) finds the translation stored under the source's page id, by
     * chapter + index, with no network.
     */
    fun writeOrder(chapterId: Long, pageIds: List<Long>) {
        if (pageIds.isEmpty()) return
        // Never replace an order that resolves to stored translations with one that
        // does not: opening the downloaded copy offline must not overwrite the
        // source page order with local ids that have no translation stored.
        val existing = readOrderFile(chapterId)
        if (existing != null && existing != pageIds) {
            val existingHits = existing.count { storedHit(it) }
            val newHits = pageIds.count { storedHit(it) }
            if (existingHits > newHits) return
        }
        pinnedRoot.mkdirs()
        runCatching {
            File(pinnedRoot, "order-$chapterId.txt").writeText(pageIds.joinToString(","))
        }
    }

    /** Whether a translation is stored for this page id, without a stat per page. */
    private fun storedHit(pageId: Long): Boolean {
        val known = storeNames()
        return booleanArrayOf(false, true).any { overlay ->
            val key = key(pageId, overlay, "fast")
            archive.chapterOfKey(key) != null || "$key.jpg" in known
        }
    }

    private fun readOrderFile(chapterId: Long): List<Long>? {
        val file = File(pinnedRoot, "order-$chapterId.txt")
        if (!file.isFile) return null
        return runCatching {
            file.readText().split(',').mapNotNull { it.trim().toLongOrNull() }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /**
     * The stored key of the [index]-th page of a chapter, whatever id form the reader
     * is holding. Order comes from the order file, the archive's own page list, the
     * manifest, or -- for chapters packed before any of those -- a remembered page
     * list whose ids hash to exactly the keys this chapter's archive holds.
     */
    fun keyAt(chapterId: Long, index: Int): String? {
        if (index < 0) return null
        val orders = listOfNotNull(
            readOrderFile(chapterId),
            archive.readOrder(chapterId),
            manifest(chapterId),
        )
        for (order in orders) {
            val pageId = order.getOrNull(index) ?: continue
            findKey(pageId)?.let { return it }
        }
        val recovered = recoverOrder(chapterId) ?: return null
        val pageId = recovered.getOrNull(index) ?: return null
        return findKey(pageId)
    }

    private fun recoverOrder(chapterId: Long): List<Long>? {
        val archived = archive.storedKeys(chapterId)
        if (archived.isEmpty()) return null
        val dir = File(appContext.filesDir, "chapter-pages")
        val candidates = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".txt") }
            .orEmpty()
        var best: List<Long>? = null
        var bestHits = 0
        for (file in candidates) {
            val ids = runCatching {
                file.readLines().mapNotNull { it.split('\t').firstOrNull()?.toLongOrNull() }
            }.getOrNull().orEmpty()
            if (ids.isEmpty()) continue
            val hits = ids.count { pageId ->
                key(pageId, false, "fast") in archived || key(pageId, true, "fast") in archived
            }
            // The chapter's own list: nearly every page is in the archive (a no-text
            // page may be absent), and no other chapter's list can match like that.
            if (hits > bestHits && hits >= ids.size - 2 && hits * 2 >= archived.size) {
                best = ids
                bestHits = hits
            }
        }
        if (best != null) writeOrder(chapterId, best)
        return best
    }

    fun manifest(chapterId: Long): List<Long>? {
        val file = File(pinnedRoot, "pages-$chapterId.txt")
        if (!file.isFile) return null
        return runCatching {
            file.readText().split(',').mapNotNull { it.trim().toLongOrNull() }
        }.getOrNull()
    }

    /** Forgets one stored page, in both folders. */
    fun delete(key: String) {
        for (dir in arrayOf(scratchRoot, pinnedRoot)) {
            File(dir, "$key.jpg").delete()
            File(dir, "$key.json").delete()
        }
    }

    /**
     * Every page id this chapter is known by: the manifest, the order file
     * that survives packing, and the archive's own page list. An archived
     * chapter often has no manifest left, and deletion that only read the
     * manifest left its no-text marks and AI pages behind.
     */
    fun chapterPageIds(chapterId: Long): List<Long> = (
        manifest(chapterId).orEmpty() + readOrderFile(chapterId).orEmpty() +
            archive.readOrder(chapterId).orEmpty()
        ).distinct()

    /**
     * Forgets everything stored for one chapter: its pages in every form
     * they were stored -- fast and AI keys, both overlays, both source
     * languages, no-text marks -- its page lists, its marker and its
     * archive. Deleting only the current language's fast keys is how a
     * chapter deleted more than once came back with the same old page:
     * the AI page survived, and hydrate preferred it.
     */
    fun clearChapter(chapterId: Long, extraEngines: List<String> = emptyList()): Int {
        forgetNames()
        val pages = chapterPageIds(chapterId)
        val engines = (listOf("fast") + extraEngines).distinct()
        var removed = 0
        val counted = HashSet<String>()
        for (pageId in pages) {
            for (language in arrayOf("en", "ko")) {
                for (overlay in booleanArrayOf(false, true)) {
                    for (engine in engines) {
                        val key = keyFor(pageId, overlay, engine, language)
                        if ((File(pinnedRoot, "$key.jpg").isFile ||
                                File(scratchRoot, "$key.jpg").isFile) && counted.add(key)
                        ) {
                            removed++
                        }
                        delete(key)
                    }
                }
            }
            // r69: both languages' current marks and the old unkeyed one.
            for (language in arrayOf("en", "ko")) {
                File(scratchRoot, noTextName(pageId, language)).delete()
            }
            File(scratchRoot, ".notext-$pageId").delete()
        }
        for (key in archive.storedKeys(chapterId)) {
            if ((File(pinnedRoot, "$key.jpg").isFile || File(scratchRoot, "$key.jpg").isFile) &&
                counted.add(key)
            ) {
                removed++
            }
            delete(key)
        }
        File(pinnedRoot, "pages-$chapterId.txt").delete()
        File(pinnedRoot, "order-$chapterId.txt").delete()
        File(pinnedRoot, "chapter-$chapterId.done").delete()
        if (archive.deleteChapter(chapterId)) removed++
        return removed
    }

    /**
     * Removes half written pictures and pairs whose other half went missing. Only the two files a
     * stored page is made of are ever considered: chapter markers and page lists are not pictures
     * and must survive, or every translated chapter loses its mark on the next launch.
     */
    fun sweep() {
        forgetNames()
        for (dir in arrayOf(scratchRoot, pinnedRoot)) {
            val files = dir.listFiles() ?: continue
            for (file in files) {
                if (!file.isFile) continue
                if (file.name.endsWith(".part")) {
                    file.delete()
                    continue
                }
                val isPicture = file.name.endsWith(".jpg")
                val isData = file.name.endsWith(".json")
                if (!isPicture && !isData) continue
                val name = file.name.substringBeforeLast('.')
                val other = File(dir, if (isPicture) "$name.json" else "$name.jpg")
                if (!other.isFile) file.delete()
            }
        }
    }

    fun markChapterDone(chapterId: Long, pages: Int) {
        if (archive.isArchived(chapterId)) return
        forgetNames()
        pinnedRoot.mkdirs()
        runCatching { File(pinnedRoot, "chapter-$chapterId.done").writeText(pages.toString()) }
    }

    fun isChapterDone(chapterId: Long): Boolean =
        File(pinnedRoot, "chapter-$chapterId.done").isFile || archive.isArchived(chapterId)

    /**
     * A page that was read and had no usable text. Remembered so the page is not downloaded and
     * read again on every batch, and so a chapter made of such pages can still count as done.
     */
    fun markNoText(pageId: Long) {
        forgetNames()
        scratchRoot.mkdirs()
        runCatching { File(scratchRoot, noTextName(pageId)).writeText("1") }
    }

    fun hasNoText(pageId: Long): Boolean = File(scratchRoot, noTextName(pageId)).isFile

    // r69: keyed by translation version and source language, so a page
    // settled as no-text by an older layer, or in the other language, is
    // read again instead of staying blank for ever. Old unkeyed marks
    // are never read; clearChapter still deletes them.
    private fun noTextName(
        pageId: Long,
        language: String = TranslateSettings.sourceLanguage(),
    ): String = ".notext-v$TRANSLATION_VERSION-$language-$pageId"

    fun chapterPageCount(chapterId: Long): Int {
        val marked = runCatching {
            File(pinnedRoot, "chapter-$chapterId.done").readText().trim().toInt()
        }.getOrNull()
        return marked ?: archive.storedKeys(chapterId).size
    }

    /**
     * Whether a finished chapter still has loose files to pack or to drop: not packed yet, or
     * packed by r40, which kept the originals beside the archive.
     */
    fun needsPacking(chapterId: Long): Boolean {
        if (File(pinnedRoot, "chapter-$chapterId.done").isFile) return true
        val pages = manifest(chapterId).orEmpty()
        if (pages.isEmpty()) return false
        // A chapter whose pages are all stored or settled is finished whether or not a run
        // ever marked it done: a no-text page is skipped, not done, and that alone used to
        // keep the whole chapter loose forever.
        val stored = storedKeys(pages, chapterId).count { it != null }
        return stored + settledPages(pages) >= pages.size ||
            (archive.isArchived(chapterId) && stored > 0)
    }

    /**
     * Packs a finished chapter's loose files into its one archive and then drops the loose copies.
     * The archive is written, renamed into place and read back before anything is deleted, so a
     * chapter is never lost to a half written file. This is also the migration of the old layout,
     * including the chapters r40 packed while keeping their originals.
     */
    fun packChapter(
        mangaTitle: String,
        chapterId: Long,
        chapterNo: String?,
        chapterName: String?,
        pageIds: List<Long> = emptyList(),
    ): Boolean {
        val pages = manifest(chapterId).orEmpty().ifEmpty { pageIds }
        if (pages.isEmpty() && !archive.isArchived(chapterId)) return false
        // Loose pages the archive does not already hold complete. A loose copy of an archived
        // page (an old original, a scratch redraw) is not new work and must not trigger a
        // rewrite of the whole CBZ; an incomplete archived page with a loose copy is a repair.
        val loose = ArrayList<Triple<String, File, File>>()
        for (pageId in pages) {
            for (overlay in booleanArrayOf(false, true)) {
                val key = key(pageId, overlay, FAST_ENGINE)
                if (isArchivedComplete(key)) continue
                val dir = if (File(pinnedRoot, "$key.jpg").isFile) pinnedRoot else scratchRoot
                val picture = File(dir, "$key.jpg")
                if (picture.isFile) loose += Triple(key, picture, File(dir, "$key.json"))
            }
        }
        if (loose.isEmpty()) {
            if (!archive.isArchived(chapterId)) {
                TranslateStore.record("pack chapter=$chapterId nothing staged pages=${pages.size}")
                return false
            }
            // Already packed: only old leftovers (loose duplicates, markers) may need dropping.
            val hasMarkers = File(pinnedRoot, "pages-$chapterId.txt").isFile ||
                File(pinnedRoot, "chapter-$chapterId.done").isFile
            val hasDuplicates = archive.storedKeys(chapterId).any {
                File(pinnedRoot, "$it.jpg").isFile || File(pinnedRoot, "$it.json").isFile
            }
            if (!hasMarkers && !hasDuplicates) return true
            return cleanupArchivedChapter(chapterId, pages)
        }
        var staged = archive.stageArchived(chapterId)
        var stagedNew = 0
        for ((key, picture, blocks) in loose) {
            if (archive.stagePage(chapterId, key, picture, blocks)) stagedNew++
        }
        staged += stagedNew
        if (stagedNew == 0) {
            TranslateStore.record("pack chapter=$chapterId nothing staged pages=${pages.size}")
            return false
        }
        val written = archive.finalizeChapter(
            mangaTitle, chapterId, chapterNo, chapterName, orderedPageIds = pages,
        ) != null
        if (!written) {
            TranslateStore.record("pack chapter=$chapterId archive write failed staged=$staged")
            return false
        }
        // finalizeChapter read the archive back before returning. Only now, with the chapter
        // provably inside its one CBZ, do the loose copies go: the CBZ is the chapter.
        return cleanupArchivedChapter(chapterId, pages)
    }

    /**
     * Drops the loose copies of a chapter whose archive is already written. A loose page is
     * removed only when the archive holds both its picture and its blocks, and the page list
     * and marker go only when no pinned page of the chapter is left outside the archive, so a
     * pack that went wrong can never take a chapter with it.
     */
    private fun cleanupArchivedChapter(chapterId: Long, pages: List<Long>): Boolean {
        val entries = archive.entries(chapterId)
        if (entries.isEmpty()) return false
        val removable = archive.storedKeys(chapterId)
        if (removable.isEmpty()) return false
        for (key in removable) {
            File(pinnedRoot, "$key.jpg").delete()
            File(pinnedRoot, "$key.json").delete()
        }
        val leftOutside = pages.any { pageId ->
            booleanArrayOf(false, true).any { overlay ->
                val key = key(pageId, overlay, FAST_ENGINE)
                key !in removable && File(pinnedRoot, "$key.jpg").isFile
            }
        }
        if (!leftOutside) {
            File(pinnedRoot, "pages-$chapterId.txt").delete()
            File(pinnedRoot, "chapter-$chapterId.done").delete()
        }
        forgetNames()
        return true
    }

    /** Every chapter r40 packed while keeping its originals, cleaned up in one pass. */
    private fun cleanupArchivedLoose() {
        val files = pinnedRoot.listFiles() ?: return
        for (file in files) {
            if (!file.isFile) continue
            val stem = file.name.substringBefore('.')
            val isPage = stem.length == 64 &&
                stem.all { it in '0'..'9' || it in 'a'..'f' } &&
                (file.name.endsWith(".jpg") || file.name.endsWith(".json"))
            if (isPage && archive.chapterOfKey(stem) != null) file.delete()
        }
        for (file in files) {
            val chapterId = when {
                file.name.startsWith("pages-") && file.name.endsWith(".txt") ->
                    file.name.removePrefix("pages-").removeSuffix(".txt").toLongOrNull()
                file.name.startsWith("chapter-") && file.name.endsWith(".done") ->
                    file.name.removePrefix("chapter-").removeSuffix(".done").toLongOrNull()
                else -> null
            } ?: continue
            if (!archive.isArchived(chapterId)) continue
            cleanupArchivedChapter(chapterId, manifest(chapterId).orEmpty())
        }
    }

    /**
     * Moves the loose scratch pages out of the folder he picked and into the app's own folder.
     * Only the store's own files move: a hash-named page pair, a no-text mark, a half-written
     * part. Anything else in that folder is not ours and is left exactly where it is.
     */
    private fun migrateScratch() {
        val from = root
        if (from.absolutePath == scratchRoot.absolutePath) return
        val files = from.listFiles() ?: return
        var changed = false
        for (file in files) {
            if (!file.isFile) continue
            val name = file.name
            if (name == ".version") {
                file.delete()
                continue
            }
            val stem = name.substringBefore('.')
            val isPage = stem.length == 64 &&
                stem.all { it in '0'..'9' || it in 'a'..'f' } &&
                (name.endsWith(".jpg") || name.endsWith(".json") || name.endsWith(".part"))
            if (!isPage && !name.startsWith(".notext-")) continue
            if (name.endsWith(".part")) {
                file.delete()
                changed = true
                continue
            }
            scratchRoot.mkdirs()
            val target = File(scratchRoot, name)
            val moved = if (target.isFile) {
                file.delete()
            } else {
                file.renameTo(target) || runCatching {
                    file.copyTo(target, overwrite = false)
                    file.delete()
                    true
                }.getOrDefault(false)
            }
            if (moved) changed = true
        }
        if (changed) forgetNames()
    }

    /** Copies a page of the chapter being translated into its staging folder. */
    fun stagePinned(chapterId: Long, key: String): Boolean {
        val picture = File(scratchRoot, "$key.jpg")
        if (!picture.isFile) return false
        return archive.stagePage(chapterId, key, picture, File(scratchRoot, "$key.json"))
    }

    /** Turns the staged pages of a chapter into its one archive. */
    fun finalizeChapter(
        mangaTitle: String,
        chapterId: Long,
        chapterNo: String?,
        chapterName: String?,
    ): Boolean = archive.finalizeChapter(mangaTitle, chapterId, chapterNo, chapterName) != null

    fun sizeBytes(): Long = sizeOf(scratchRoot)

    /**
     * Moves what is already stored to another folder, so a new location starts with the chapters
     * he already translated. Chapter markers and page lists travel with the pictures; a file that
     * already exists in the target is kept and the source copy dropped.
     */
    fun relocateTo(target: File): Int {
        val from = root
        if (from.absolutePath == target.absolutePath) return 0
        // Anything loose still sitting in the old folder is scratch: it goes to the app's own
        // folder, not across to the new one.
        migrateScratch()
        var moved = 0
        fun copyDir(source: File, destination: File) {
            destination.mkdirs()
            for (file in source.listFiles().orEmpty()) {
                val out = File(destination, file.name)
                if (file.isDirectory) {
                    copyDir(file, out)
                    if (file.listFiles().isNullOrEmpty()) file.delete()
                    continue
                }
                if (out.isFile) {
                    file.delete()
                    continue
                }
                val done = file.renameTo(out) ||
                    runCatching { file.copyTo(out, overwrite = false); true }.getOrDefault(false)
                if (done) {
                    moved++
                    file.delete()
                }
            }
        }
        copyDir(from, target)
        forgetNames()
        return moved
    }

    fun pinnedBytes(): Long = sizeOf(pinnedRoot) + archive.sizeBytes()

    private fun sizeOf(dir: File): Long = dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L

    fun clear() {
        forgetNames()
        scratchRoot.deleteRecursively()
        pinnedRoot.deleteRecursively()
        File(root, ARCHIVE_DIR).deleteRecursively()
        archive.forgetAll()
        scratchRoot.mkdirs()
        runCatching { File(scratchRoot, ".version").writeText(VERSION.toString()) }
    }

    private fun trim() {
        val files = scratchRoot.listFiles()?.filter { it.isFile && !it.name.startsWith(".") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_BYTES) return
        val groups = files.groupBy { it.name.substringBefore('.') }
        val oldestFirst = groups.values.sortedBy { group -> group.maxOfOrNull { it.lastModified() } ?: 0L }
        for (group in oldestFirst) {
            if (total <= MAX_BYTES) break
            for (file in group) {
                total -= file.length()
                file.delete()
            }
        }
    }

    private fun encode(blocks: List<TranslateBlock>, renderStyle: String): String {
        val arr = JSONArray()
        for (b in blocks) {
            arr.put(
                JSONObject()
                    .put("o", b.original)
                    .put("t", b.translated)
                    .put("l", b.left.toDouble())
                    .put("u", b.top.toDouble())
                    .put("r", b.right.toDouble())
                    .put("d", b.bottom.toDouble()),
            )
        }
        return JSONObject().put("v", VERSION).put("rv", RENDER_VERSION).put("tv", TRANSLATION_VERSION).put("style", renderStyle).put("blocks", arr).toString()
    }

    /**
     * Whether a loose page was translated by the current translation layer.
     * Archived chapter pages always count as current: a finished CBZ is the
     * user's and keeps its text until he translates the chapter again.
     */
    fun isTranslationCurrent(key: String): Boolean {
        if (archive.chapterOfKey(key) != null) return true
        val text = File(if (isPinned(key)) pinnedRoot else scratchRoot, "$key.json")
            .takeIf { it.isFile }
            ?.let { runCatching { it.readText() }.getOrNull() }
            ?: return false
        return runCatching {
            JSONObject(text).optInt("tv", 1) >= TRANSLATION_VERSION
        }.getOrDefault(false)
    }

    /** Whether this page was drawn by the current renderer, so an old drawing can be replaced. */
    fun isRenderCurrent(key: String): Boolean {
        val chapterId = archive.chapterOfKey(key)
        val text = if (chapterId != null) {
            archive.readBlocks(chapterId, key)
        } else {
            File(if (isPinned(key)) pinnedRoot else scratchRoot, "$key.json")
                .takeIf { it.isFile }
                ?.let { runCatching { it.readText() }.getOrNull() }
        } ?: return false
        return runCatching {
            val data = JSONObject(text)
            data.optInt("rv", 1) == RENDER_VERSION && data.optString("style") == TranslateSettings.renderStyle(appContext)
        }.getOrDefault(false)
    }

    private fun decode(text: String): List<TranslateBlock> {
        val rootObj = JSONObject(text)
        val arr = rootObj.optJSONArray("blocks") ?: JSONArray(text)
        val out = ArrayList<TranslateBlock>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val translated = o.optString("t", "")
            if (translated.isBlank()) continue
            out += TranslateBlock(
                original = o.optString("o", ""),
                translated = translated,
                left = o.optDouble("l").toFloat(),
                top = o.optDouble("u").toFloat(),
                right = o.optDouble("r").toFloat(),
                bottom = o.optDouble("d").toFloat(),
            )
        }
        return out
    }

    private companion object {
        val SWEPT = java.util.concurrent.atomic.AtomicBoolean(false)

        const val VERSION = 4

        /** Finished chapters, one CBZ each: user content, never evicted and never wiped by a bump. */
        const val ARCHIVE_DIR = "Translated"

        /** The keyless engine every stored page name is built with. */
        const val FAST_ENGINE = "fast"

        /** Bumped whenever the drawing changes: a stored page from an older one is drawn again. */
        // r80: 13, past r79's 12, so a loose page drawn by r72-r79 is drawn
        // again by r71's renderer instead of being served as it was.
        const val RENDER_VERSION = 13

        /** Bumped when translation quality changes: loose pages retranslate once. */
        // r63: loose/pinned pages from older layers retranslate once, so a
        // translation fix is visible on pages prefetch already touched.
        // Archived CBZ chapters keep their text until translated again.
        // r68: grouping and drawing are back exactly to r65 (r66/r67
        // enclosure grouping and whole-interior patch removed, not
        // adjusted), and deletion really clears every stored form.
        // 9, past r67's 8, so loose and pinned pages drawn by r66/r67
        // (tv 7/8) retranslate once with the r65 look; an archived CBZ
        // chapter keeps its pages until it is deleted or translated again.
        // r69: a bubble cut by a page slice is read whole across the
        // cut, with the r65 renderer untouched. 10, so loose and pinned
        // pages retranslate once; an archived CBZ chapter keeps its pages
        // until it is deleted or translated again.
        // r80: 11, so loose and pinned pages retranslate once through r71's
        // grouping rather than keeping r72/r77 blocks. An archived CBZ chapter
        // keeps its pages until it is deleted or translated again.
        const val TRANSLATION_VERSION = 11
        const val MAX_BYTES = 150L * 1024L * 1024L
    }
}
