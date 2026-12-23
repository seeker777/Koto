package org.skepsun.kototoro.reader.domain

import android.util.LongSparseArray
import android.util.Log
import androidx.core.net.toUri
import androidx.annotation.CheckResult
import dagger.hilt.android.scopes.ViewModelScoped
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.skepsun.kototoro.core.model.LocalMangaSource
import org.skepsun.kototoro.core.model.isLocal
import org.skepsun.kototoro.core.parser.ContentRepository
import org.skepsun.kototoro.core.util.ext.isFileUri
import org.skepsun.kototoro.core.util.ext.isContentZipUri
import org.skepsun.kototoro.core.util.ext.isZipUri
import org.skepsun.kototoro.core.util.ext.isPageEbookChapter
import org.skepsun.kototoro.details.data.ContentDetails
import org.skepsun.kototoro.local.data.isPdfPageUri
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.reader.ui.pager.ReaderPage
import org.skepsun.kototoro.core.prefs.AppSettings
import org.skepsun.kototoro.core.model.getMergeKey
import org.skepsun.kototoro.core.model.mergeRepeated
import org.skepsun.kototoro.core.model.isManga
import org.skepsun.kototoro.core.model.getContentType
import javax.inject.Inject

private const val PAGES_TRIM_THRESHOLD = 120
private const val READER_WINDOW_LOG_TAG = "ReaderWindow"

@ViewModelScoped
class ChaptersLoader @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val mangaRepositoryFactory: ContentRepository.Factory,
    private val settings: AppSettings,
    private val networkState: org.skepsun.kototoro.core.os.NetworkState,
) {

    @Volatile
    private var mangaId: Long = 0L

    private val chapters = LongSparseArray<ContentChapter>()

    /** Each chapter's remote identity, for when its downloaded files are gone. */
    private val remoteChapters = LongSparseArray<ContentChapter>()

    /** Latest details, so a missing twin can be rebuilt from the source on demand. */
    @Volatile
    private var detailsRef: ContentDetails? = null
    private val chapterPages = ChapterPages()
    private val mutex = Mutex()

    val size: Int
        get() = chapters.size()

    /** Per-title override for sources that list chapters newest first. */
    @Volatile
    var isChaptersReversed: Boolean = false

    suspend fun init(manga: ContentDetails) = mutex.withLock {
        mangaId = manga.id
        detailsRef = manga
        chapters.clear()
        remoteChapters.clear()
        manga.allChapters.forEach {
            chapters.put(it.id, it)
            // A downloaded chapter's id is a local path hash, not the source id:
            // its twin is matched by chapter number/title, not by id alone.
            manga.remoteChapterFor(it)?.let { remote -> remoteChapters.put(it.id, remote) }
        }
    }

    suspend fun loadPrevNextChapter(manga: ContentDetails, currentId: Long, isNext: Boolean): Boolean {
        val (chaptersList, index) = resolveChapterPosition(manga, currentId, isNext)
        if (index == -1) return false
        val newChapter = chaptersList.getOrNull(if (isNext) index + 1 else index - 1) ?: return false
        val newPages = loadChapter(newChapter.id)
        mutex.withLock {
            if (chapterPages.chaptersSize > 1) {
                // trim pages
                if (chapterPages.size > PAGES_TRIM_THRESHOLD) {
                    if (isNext) {
                        chapterPages.removeFirst()
                    } else {
                        chapterPages.removeLast()
                    }
                }
            }
            if (isNext) {
                chapterPages.addLast(newChapter.id, newPages)
            } else {
                chapterPages.addFirst(newChapter.id, newPages)
            }
        }
        return true
    }

    suspend fun loadReaderAdjacentChapter(
        manga: ContentDetails,
        currentId: Long,
        isNext: Boolean,
    ): Boolean {
        val (chaptersList, currentIndex) = resolveChapterPosition(manga, currentId, isNext)
        if (currentIndex == -1) return false
        val targetIndex = if (isNext) currentIndex + 1 else currentIndex - 1
        val targetChapter = chaptersList.getOrNull(targetIndex) ?: return false
        if (hasPages(targetChapter.id)) return true

        val targetPages = loadChapter(targetChapter.id)
        mutex.withLock {
            if (targetChapter.id !in chapterPages) {
                if (isNext) {
                    chapterPages.addLast(targetChapter.id, targetPages)
                } else {
                    chapterPages.addFirst(targetChapter.id, targetPages)
                }
                Log.d(
                    READER_WINDOW_LOG_TAG,
                    "loader append current=$currentId next=$isNext target=${targetChapter.id} " +
                        "pages=${targetPages.size} loadedChapters=${chapterPages.chaptersSize}",
                )
            }
        }
        return true
    }

    suspend fun keepOnlyChapter(chapterId: Long) = mutex.withLock {
        if (chapterId !in chapterPages) {
            chapterPages.clear()
            return@withLock
        }
        while (chapterPages.chaptersSize > 1) {
            if (chapterPages.first().chapterId != chapterId) {
                chapterPages.removeFirst()
            } else if (chapterPages.last().chapterId != chapterId) {
                chapterPages.removeLast()
            } else {
                break
            }
        }
    }

    @CheckResult
    suspend fun loadSingleChapter(chapterId: Long): Boolean {
        val pages = loadChapter(chapterId)
        return mutex.withLock {
            chapterPages.clear()
            chapterPages.addLast(chapterId, pages)
            pages.isNotEmpty()
        }
    }

    suspend fun loadLocalChapters() {
        val localChapters = mutex.withLock {
            buildList(chapters.size()) {
                for (i in 0 until chapters.size()) {
                    chapters.valueAt(i).takeIf { it.isLocalPageSource() }?.let(::add)
                }
            }
        }
        localChapters.forEach { chapter ->
            if (hasPages(chapter.id)) {
                return@forEach
            }
            val pages = loadChapter(chapter.id)
            mutex.withLock {
                if (chapter.id !in chapterPages) {
                    chapterPages.addLast(chapter.id, pages)
                }
            }
        }
    }

    fun peekChapter(chapterId: Long): ContentChapter? = chapters[chapterId]

    private fun pageListFile(chapterId: Long): java.io.File =
        java.io.File(java.io.File(context.filesDir, PAGE_LIST_DIR), "$chapterId.txt")

    /** The page list this chapter had the last time it loaded, so it opens without the source. */
    private fun readPageList(chapter: ContentChapter): List<ContentPage>? {
        val file = pageListFile(chapter.id)
        if (!file.isFile) return null
        return runCatching {
            file.readLines().mapNotNull { line ->
                val parts = line.split('\t')
                val id = parts.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
                val url = parts.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                ContentPage(id, url, parts.getOrNull(2)?.takeIf { it.isNotEmpty() }, chapter.source)
            }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun writePageList(chapter: ContentChapter, pages: List<ContentPage>) {
        // A list that carries per-page request headers is not worth a file: a restored page would
        // lose them and the image would fail to load.
        if (pages.any { it.headers != null }) return
        runCatching {
            val dir = java.io.File(context.filesDir, PAGE_LIST_DIR).apply { mkdirs() }
            java.io.File(dir, "${chapter.id}.txt").writeText(
                pages.joinToString("\n") { "${it.id}\t${it.url}\t${it.preview.orEmpty()}" },
            )
        }
    }

    private companion object {
        const val PAGE_LIST_DIR = "chapter-pages"

        /** A page list the source cannot answer in this long is a page list we do without. */
        const val PAGE_LIST_TIMEOUT_MS = 15_000L

        /** Second, longer turn when there is no stored list to fall back on. */
        const val PAGE_LIST_RETRY_TIMEOUT_MS = 45_000L

        /** Fresh chapter list from the source, to rebuild a deleted chapter's twin. */
        const val DETAILS_TIMEOUT_MS = 30_000L
    }

    fun isChapterLocal(chapterId: Long): Boolean {
        val chapter = chapters[chapterId] ?: return false
        return chapter.isLocalPageSource()
    }

    fun hasPages(chapterId: Long): Boolean {
        return chapterId in chapterPages
    }

    fun getPages(chapterId: Long): List<ContentPage> = synchronized(chapterPages) {
        return chapterPages.subList(chapterId).map { it.toContentPage() }
    }

    fun getPagesCount(chapterId: Long): Int {
        return synchronized(chapterPages) { chapterPages.size(chapterId) }
    }

    fun last() = chapterPages.last()

    fun first() = chapterPages.first()

    fun snapshot() = synchronized(chapterPages) { chapterPages.toList() }

    fun snapshotReaderWindow(currentChapterId: Long, adjacentPageCount: Int): List<ReaderPage> {
        return chapterPages.readerWindow(currentChapterId, adjacentPageCount)
    }

    private fun resolveChapterPosition(
        manga: ContentDetails,
        currentId: Long,
        isNext: Boolean,
    ): Pair<List<ContentChapter>, Int> {
        val contentType = manga.toContent().source.getContentType()
        val currentChapter = peekChapter(currentId) ?: manga.allChapters.find { it.id == currentId }
        val mergeBranches = settings.isMergeRepeatedChapters && contentType.isManga()
        val chaptersList = resolveReaderChapterCatalog(manga, currentChapter, mergeBranches, isChaptersReversed)
        val index = if (currentChapter != null && mergeBranches) {
            val currentKey = currentChapter.getMergeKey()
            chaptersList.indexOfFirst { it.getMergeKey() == currentKey }
        } else {
            val predicate: (ContentChapter) -> Boolean = { it.id == currentId }
            if (isNext) chaptersList.indexOfFirst(predicate) else chaptersList.indexOfLast(predicate)
        }
        return chaptersList to index
    }

    private suspend fun loadChapter(chapterId: Long): List<ReaderPage> {
        val chapter = checkNotNull(chapters[chapterId]) { "Requested chapter not found" }
        val basePages = if (chapter.isLocalPageSource()) {
            // A downloaded chapter whose files are gone (deleted outside the app, a partial
            // or corrupt archive) must not dead-end the reader on "Can't open InputStream":
            // read the local copy while it is really there, otherwise load the chapter
            // from its source again, exactly like a chapter that was never downloaded.
            val local = runCatching {
                org.skepsun.kototoro.local.data.input.LocalContentParser(
                    android.net.Uri.parse(chapter.url),
                ).getPages(chapter)
            }.getOrDefault(emptyList())
            val missing = local.isNotEmpty() && local.hasMissingLocalPages()
            val offline = networkState.isOfflineOrRestricted()
            org.skepsun.kototoro.reader.mangatranslate.TranslateStore.record(
                "open chapter=${chapter.id} localPages=${local.size} missing=$missing offline=$offline",
            )
            if (local.isNotEmpty() && (!missing || offline)) {
                // Offline the downloaded copy on disk is the chapter: reading it needs
                // no network, and its pages are the ones the stored translation was
                // made for. Handing it to the source fallback offline only swaps the
                // translated download for a remembered list of original pages.
                local
            } else {
                org.skepsun.kototoro.reader.mangatranslate.TranslateStore.record(
                    "local chapter missing chapter=${chapter.id}, reading from the source",
                )
                loadRemoteChapter(chapter)
                    ?: local.takeIf { it.isNotEmpty() }
                    ?: throw java.io.IOException(
                        "This chapter's downloaded files are missing and it could not be loaded from its source",
                    )
            }
        } else {
            loadRemoteChapter(chapter)
                ?: throw java.io.IOException("chapter page list unavailable")
        }
        return basePages.mapIndexed { index, page ->
            ReaderPage(page, index, chapterId)
        }
    }

    /**
     * The chapter's pages from its source, or null when it has no remote identity or the
     * source cannot answer. A stored or cached page list that points at local files which
     * no longer exist is stale state from a deleted download: it is dropped and refetched,
     * never handed to the reader.
     */
    private suspend fun loadRemoteChapter(chapter: ContentChapter): List<ContentPage>? {
        val remote = resolveRemoteChapter(chapter) ?: run {
            record(
                "no remote twin chapter=${chapter.id} number=${chapter.number} " +
                    "title=${chapter.title} source=${chapter.source.name}",
            )
            return null
        }
        record(
            "remote twin chapter=${chapter.id} -> remote=${remote.id} " +
                "number=${remote.number} source=${remote.source.name} url=${remote.url}",
        )
        val repo = mangaRepositoryFactory.create(remote.source)
        // The list may have been remembered under the local id or the remote id.
        var stored = (readPageList(remote) ?: readPageList(chapter))
            ?.takeIf { !it.hasMissingLocalPages() }
        if (stored == null) {
            // Whatever was remembered for this chapter pointed at deleted files.
            runCatching { pageListFile(remote.id).delete() }
            runCatching { pageListFile(chapter.id).delete() }
        }
        // A chapter whose list is already known opens from it: offline there is nothing to
        // ask, online the source gets a short turn before the stored list is used.
        val remotePages = if (networkState.isOfflineOrRestricted() && stored != null) {
            stored
        } else {
            var fetched = fetchPages(repo, remote)
            if (fetched != null && (fetched.isEmpty() || fetched.hasMissingLocalPages())) {
                // The repository answered from a cache built while the download existed.
                (repo as? org.skepsun.kototoro.core.parser.CachingContentRepository)?.invalidateCache()
                fetched = fetchPages(repo, remote)
            }
            if (fetched.isNullOrEmpty() && stored == null) {
                // A slow source (extension cold start) gets one longer turn before
                // the reader gives up on a chapter that exists online.
                record("page list retry chapter=${remote.id}")
                fetched = fetchPages(repo, remote, PAGE_LIST_RETRY_TIMEOUT_MS)
            }
            when {
                fetched != null && fetched.isNotEmpty() && !fetched.hasMissingLocalPages() ->
                    fetched.also { writePageList(remote, it) }
                stored != null -> stored
                else -> return null
            }
        }
        if (remotePages.size == 1 && remote.isPageEbookChapter(remotePages)) {
            val pageUri = remotePages[0].url.toUri()
            if (
                pageUri.isFileUri() ||
                pageUri.isZipUri() ||
                pageUri.isContentZipUri() ||
                pageUri.isPdfPageUri() ||
                pageUri.scheme == "content"
            ) {
                val localPages = runCatching {
                    org.skepsun.kototoro.local.data.input.LocalContentParser(pageUri).getPages(
                        remote.copy(url = remotePages[0].url),
                    )
                }.getOrDefault(emptyList())
                if (localPages.isNotEmpty() && !localPages.hasMissingLocalPages()) {
                    return localPages
                }
            }
        }
        return remotePages
    }

    /**
     * The chapter as its source knows it: the twin matched at init, the chapter itself
     * when it already is remote, or a twin rebuilt from a fresh chapter list fetched
     * from the manga's actual source (snapshot/stale details may not carry one).
     */
    private suspend fun resolveRemoteChapter(chapter: ContentChapter): ContentChapter? {
        remoteChapters[chapter.id]?.let { return it }
        chapter.takeIf { !it.source.isLocal && !it.isLocalPageSource() }?.let { return it }
        val details = detailsRef ?: return null
        details.remoteChapterFor(chapter)?.let { twin ->
            remoteChapters.put(chapter.id, twin)
            return twin
        }
        val manga = details.remoteManga() ?: run {
            record("local-only title, no source to fall back to chapter=${chapter.id}")
            return null
        }
        val repo = mangaRepositoryFactory.create(manga.source)
        for (mode in listOf(
            ContentRepository.DetailsFetchMode.CHAPTERS_REFRESH,
            ContentRepository.DetailsFetchMode.FORCE_REFRESH,
        )) {
            val fresh = try {
                kotlinx.coroutines.withTimeoutOrNull(DETAILS_TIMEOUT_MS) {
                    repo.getDetails(manga, mode)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                record(
                    "fresh chapter list failed mode=$mode: " +
                        (e.message ?: e::class.java.simpleName),
                )
                null
            }
            val twin = fresh?.chapters?.let { ContentDetails.matchRemoteChapter(chapter, it) }
            record(
                "fresh chapter list mode=$mode chapters=${fresh?.chapters?.size} " +
                    "twin=${twin?.id}",
            )
            if (twin != null) {
                remoteChapters.put(chapter.id, twin)
                return twin
            }
        }
        return null
    }

    private fun record(message: String) {
        org.skepsun.kototoro.reader.mangatranslate.TranslateStore.record(message)
    }

    private suspend fun fetchPages(
        repo: ContentRepository,
        chapter: ContentChapter,
        timeoutMs: Long = PAGE_LIST_TIMEOUT_MS,
    ): List<ContentPage>? = try {
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            repo.getPages(chapter)
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        org.skepsun.kototoro.reader.mangatranslate.TranslateStore.record(
            "page list fetch failed chapter=${chapter.id}: ${e.message ?: e::class.java.simpleName}",
        )
        null
    }

    /**
     * True when any page is a local file/archive entry that is no longer there (or is
     * empty/corrupt), so the list cannot be read as it stands. Remote pages never count.
     */
    private fun List<ContentPage>.hasMissingLocalPages(): Boolean {
        val zipEntries = HashMap<String, Map<String, Long>?>()
        for (page in this) {
            val uri = page.url.toUri()
            val missing = when {
                uri.isZipUri() -> {
                    val path = uri.path ?: uri.schemeSpecificPart
                    val entries = zipEntries.getOrPut(path) {
                        runCatching {
                            java.util.zip.ZipFile(java.io.File(path)).use { zip ->
                                zip.entries().asSequence().associate { it.name to it.size }
                            }
                        }.getOrNull()
                    }
                    val size = entries?.get(uri.fragment.orEmpty())
                    size == null || size == 0L
                }
                uri.isContentZipUri() -> runCatching {
                    org.skepsun.kototoro.core.util.ContentZipArchive
                        .entrySize(context.contentResolver, uri)
                }.getOrNull().let { it == null || it == 0L }
                uri.isFileUri() || uri.scheme == "file+pdf" -> {
                    val file = java.io.File(uri.path ?: uri.schemeSpecificPart)
                    !file.isFile || file.length() == 0L
                }
                uri.scheme == "content" -> runCatching {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
                }.getOrNull().let { it == null || it == 0L }
                else -> false
            }
            if (missing) return true
        }
        return false
    }

    private fun ContentChapter.isLocalPageSource(): Boolean {
        val uri = url.toUri()
        return uri.isFileUri() ||
            uri.isZipUri() ||
            uri.isContentZipUri() ||
            uri.isPdfPageUri() ||
            uri.scheme == "content" ||
            uri.scheme == "epub" ||
            uri.scheme == "localepub" ||
            source.isLocal
    }
}

internal fun resolveReaderChapterCatalog(
    manga: ContentDetails,
    currentChapter: ContentChapter?,
    mergeBranches: Boolean,
    reversed: Boolean = false,
): List<ContentChapter> {
    val catalog = if (mergeBranches) {
        manga.chapters.values.flatten().mergeRepeated()
    } else if (currentChapter != null) {
        manga.chapters[currentChapter.branch].orEmpty()
    } else {
        manga.allChapters
    }
    return if (reversed) catalog.asReversed() else catalog
}
