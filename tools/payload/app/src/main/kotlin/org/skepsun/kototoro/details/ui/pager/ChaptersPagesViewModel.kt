package org.skepsun.kototoro.details.ui.pager

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import okio.FileNotFoundException
import org.skepsun.kototoro.R
import org.skepsun.kototoro.bookmarks.domain.Bookmark
import org.skepsun.kototoro.bookmarks.domain.BookmarksRepository
import org.skepsun.kototoro.core.model.getLocale
import org.skepsun.kototoro.core.model.getPreferredBranch
import org.skepsun.kototoro.core.model.isLocal
import org.skepsun.kototoro.core.model.toChipModel
import org.skepsun.kototoro.core.prefs.AppSettings
import org.skepsun.kototoro.core.prefs.observeAsStateFlow
import org.skepsun.kototoro.core.ui.BaseViewModel
import org.skepsun.kototoro.core.ui.chapters.chapterBranchOptions
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.core.ui.util.ReversibleAction
import org.skepsun.kototoro.core.util.LocaleStringComparator
import org.skepsun.kototoro.core.util.ext.MutableEventFlow
import org.skepsun.kototoro.core.util.ext.call
import org.skepsun.kototoro.core.util.ext.combine
import org.skepsun.kototoro.core.util.ext.processLifecycleScope
import org.skepsun.kototoro.core.util.ext.requireValue
import org.skepsun.kototoro.core.util.ext.sortedWithSafe
import org.skepsun.kototoro.details.data.ContentDetails
import org.skepsun.kototoro.details.domain.DetailsInteractor
import org.skepsun.kototoro.details.domain.calculateGroupedChapterProgress
import org.skepsun.kototoro.details.ui.DetailsActivity
import org.skepsun.kototoro.details.ui.DetailsViewModel
import org.skepsun.kototoro.details.ui.mapChapters
import org.skepsun.kototoro.details.ui.model.ChapterListItem
import org.skepsun.kototoro.download.ui.worker.DownloadTask
import org.skepsun.kototoro.download.ui.worker.DownloadTaskKind
import org.skepsun.kototoro.download.ui.worker.DownloadWorker
import org.skepsun.kototoro.download.ui.worker.ExecutionChapterRef
import org.skepsun.kototoro.history.data.HistoryRepository
import org.skepsun.kototoro.list.domain.ListFilterOption
import org.skepsun.kototoro.local.domain.DeleteLocalContentUseCase
import org.skepsun.kototoro.local.domain.model.LocalContent
import org.skepsun.kototoro.core.parser.ContentRepository
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.core.model.getContentType
import org.skepsun.kototoro.parsers.model.ContentType

import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.reader.ui.ReaderActivity
import org.skepsun.kototoro.reader.ui.ReaderState
import org.skepsun.kototoro.reader.ui.ReaderViewModel
import java.time.Instant

abstract class ChaptersPagesViewModel(
    @JvmField protected val settings: AppSettings,
    @JvmField protected val interactor: DetailsInteractor,
    private val bookmarksRepository: BookmarksRepository,
    private val historyRepository: HistoryRepository,
    private val downloadScheduler: DownloadWorker.Scheduler,
    private val deleteLocalContentUseCase: DeleteLocalContentUseCase,
    protected val mangaRepositoryFactory: ContentRepository.Factory,
    private val localStorageChanges: SharedFlow<LocalContent?>,
) : BaseViewModel() {

    val mangaDetails = MutableStateFlow<ContentDetails?>(null)
    val readingState = MutableStateFlow<ReaderState?>(null)

    /** Furthest chapter in saved history, or 0 when unavailable. */
    val furthestReadChapterId = MutableStateFlow(0L)

    val onActionDone = MutableEventFlow<ReversibleAction>()
    val onDownloadStarted = MutableEventFlow<Unit>()
    val onShowMessage = MutableEventFlow<Int>()
    val onContentRemoved = MutableEventFlow<Content>()

    private val chaptersQuery = MutableStateFlow("")
    val chapterQuery: StateFlow<String> = chaptersQuery
    val selectedBranch = MutableStateFlow<String?>(null)

    val manga = mangaDetails.map { x -> x?.toContent() }
        .withErrorHandling()
        .stateIn(viewModelScope + Dispatchers.Default, SharingStarted.Eagerly, null)

    val coverUrl = mangaDetails.map { x -> x?.coverUrl }
        .withErrorHandling()
        .stateIn(viewModelScope + Dispatchers.Default, SharingStarted.Eagerly, null)

    val isChaptersReversed = settings.observeAsStateFlow(
        scope = viewModelScope + Dispatchers.Default,
        key = AppSettings.KEY_REVERSE_CHAPTERS,
        valueProducer = { isChaptersReverse },
    )

    val isChaptersInGridView = settings.observeAsStateFlow(
        scope = viewModelScope + Dispatchers.Default,
        key = AppSettings.KEY_GRID_VIEW_CHAPTERS,
        valueProducer = { isChaptersGridView },
    )

    val isHideReadChapters = settings.observeAsStateFlow(
        scope = viewModelScope + Dispatchers.Default,
        key = AppSettings.KEY_HIDE_READ_CHAPTERS,
        valueProducer = { isHideReadChapters },
    )

    val isKeepReadChaptersDimmed = settings.observeAsStateFlow(
        scope = viewModelScope + Dispatchers.Default,
        key = AppSettings.KEY_KEEP_READ_CHAPTERS_DIMMED,
        valueProducer = { keepReadChaptersDimmed },
    )

    val isMergeRepeatedChapters = settings.observeAsStateFlow(
        scope = viewModelScope + Dispatchers.Default,
        key = AppSettings.KEY_MERGE_REPEATED_CHAPTERS,
        valueProducer = { isMergeRepeatedChapters },
    )

    val showMergeRepeatedChapters = mangaDetails.map { it?.chapters?.size ?: 0 > 1 }
        .stateIn(viewModelScope + Dispatchers.Default, SharingStarted.Eagerly, false)

    val isDownloadedOnly = MutableStateFlow(false)

    val newChaptersCount = mangaDetails.flatMapLatest { d ->
        if (d?.isLocal == false) {
            interactor.observeNewChapters(d.id)
        } else {
            flowOf(0)
        }
    }.stateIn(viewModelScope + Dispatchers.Default, SharingStarted.Eagerly, 0)

    val emptyReason: StateFlow<EmptyContentReason?> = combine(
        mangaDetails,
        isLoading,
        onError.onStart { emit(null) },
    ) { details, loading, error ->
        when {
            details == null || loading -> null
            details.chapters.isNotEmpty() -> null
            details.toContent().state == ContentState.RESTRICTED -> EmptyContentReason.RESTRICTED
            error != null -> EmptyContentReason.LOADING_ERROR
            else -> EmptyContentReason.NO_CHAPTERS
        }
    }.stateIn(viewModelScope + Dispatchers.Default, SharingStarted.WhileSubscribed(), null)

    val bookmarks = mangaDetails.flatMapLatest {
        if (it != null) {
            bookmarksRepository.observeBookmarks(it.toContent()).withErrorHandling()
        } else {
            flowOf(emptyList())
        }
    }.stateIn(viewModelScope + Dispatchers.Default, SharingStarted.Lazily, emptyList())

    private val downloadInvalidation = MutableStateFlow(0)

    private val chapterSourceDetails = mangaDetails.distinctUntilChanged { old, new ->
        old === new || (
            old != null && new != null &&
                old.id == new.id &&
                old.isLocal == new.isLocal &&
                old.toContent().source.getContentType() == new.toContent().source.getContentType() &&
                old.allChapters == new.allChapters &&
                old.local?.manga?.chapters == new.local?.manga?.chapters
            )
    }

    private val baseChaptersFlow = combine(
        chapterSourceDetails,
        combine(readingState, furthestReadChapterId, isKeepReadChaptersDimmed) { state, furthest, keepDimmed ->
            ReadMarks(current = state?.chapterId ?: 0L, furthest = furthest, keepDimmed = keepDimmed)
        }.distinctUntilChanged(),
        selectedBranch,
        newChaptersCount,
        bookmarks,
        isChaptersInGridView,
        isDownloadedOnly,
        isMergeRepeatedChapters,
    ) { manga, marks, branch, news, bookmarks, grid, downloadedOnly, mergeRepeated ->
        if (manga == null || (manga.allChapters.isEmpty() && manga.local?.manga?.chapters.isNullOrEmpty())) {
            return@combine emptyList()
        }
        val baseChapters = if (mergeRepeated) {
            val allBranches = manga.chapters.keys.toList()
            if (allBranches.size > 1) {
                allBranches.flatMap { b ->
                    manga.mapChapters(
                        currentChapterId = marks.current,
                        furthestChapterId = marks.furthest,
                        newCount = news,
                        branch = b,
                        bookmarks = bookmarks,
                        isGrid = grid,
                        isDownloadedOnly = downloadedOnly,
                        shareProgressAcrossBranches = true,
                        keepReadChaptersDimmed = marks.keepDimmed,
                    )
                }
            } else {
                manga.mapChapters(
                    currentChapterId = marks.current,
                    furthestChapterId = marks.furthest,
                    newCount = news,
                    branch = branch,
                    bookmarks = bookmarks,
                    isGrid = grid,
                    isDownloadedOnly = downloadedOnly,
                    keepReadChaptersDimmed = marks.keepDimmed,
                )
            }
        } else {
            manga.mapChapters(
                currentChapterId = marks.current,
                furthestChapterId = marks.furthest,
                newCount = news,
                branch = branch,
                bookmarks = bookmarks,
                isGrid = grid,
                isDownloadedOnly = downloadedOnly,
                keepReadChaptersDimmed = marks.keepDimmed,
            )
        }
        baseChapters
    }.combine(downloadInvalidation) { chapters, _ ->
        // Reread the index when a download changes, even if the source list is unchanged.
        expandEpubChaptersIfNeeded(chapters)
    }

    val chapters = combine(
        combine(baseChaptersFlow, downloadInvalidation) { list, _ -> list },
        isChaptersReversed,
        isHideReadChapters,
        isMergeRepeatedChapters,
        chaptersQuery,
    ) { list, reversed, hideReadChapters, mergeRepeatedChapters, query ->
        val filtered = list.hideReadAndOrder(hideRead = hideReadChapters, reversed = reversed)
        val merged = if (mergeRepeatedChapters) filtered.mergeRepeated() else filtered
        merged.filterSearch(query)
    }.stateIn(viewModelScope + Dispatchers.Default, SharingStarted.Eagerly, emptyList())

    protected fun notifyDownloadChanged() {
        downloadInvalidation.value = downloadInvalidation.value + 1
    }

    /**
     * Expand EPUB chapters by loading mappings from database.
     * This is a hook that can be overridden by subclasses to provide EPUB expansion.
     * Default implementation returns chapters as-is.
     */
    protected open suspend fun expandEpubChaptersIfNeeded(chapters: List<ChapterListItem>): List<ChapterListItem> {
        return chapters
    }

    val quickFilter = combine(
        mangaDetails,
        selectedBranch,
    ) { details, branch ->
        chapterBranchOptions(
            chapters = details?.allChapters.orEmpty(),
            branch = ContentChapter::branch,
            comparator = LocaleStringComparator(),
        ).map {
            val option = ListFilterOption.Branch(titleText = it.name, chaptersCount = it.chaptersCount)
            option.toChipModel(isChecked = it.name == branch)
        }
    }

    init {
        launchJob(Dispatchers.Default) {
            localStorageChanges
                .collect { onDownloadComplete(it) }
        }
        launchJob(Dispatchers.Default) {
            mangaDetails.collect { details ->
                val content = details?.toContent() ?: return@collect
                android.util.Log.d(
                    "ChaptersPagesViewModel",
                    "mangaDetails.collect: mangaId=${content.id}, chapterCount=${content.chapters?.size ?: 0}, selectedBranch=${selectedBranch.value}, branches=${details.chapters.mapValues { it.value.size }}",
                )
                if (content.chapters.isNullOrEmpty()) {
                    return@collect
                }
                val currentBranch = selectedBranch.value
                android.util.Log.d(
                    "ChaptersPagesViewModel",
                    "mangaDetails.collect: currentBranch=$currentBranch, currentBranchCount=${details.chapters[currentBranch].orEmpty().size}",
                )
                if (currentBranch == null || details.chapters[currentBranch].isNullOrEmpty()) {
                    val preferredBranch = content.getPreferredBranch(null)
                    android.util.Log.d(
                        "ChaptersPagesViewModel",
                        "mangaDetails.collect: switching selectedBranch from $currentBranch to $preferredBranch",
                    )
                    selectedBranch.value = preferredBranch
                }
            }
        }
    }

    fun setChaptersReversed(newValue: Boolean) {
        settings.isChaptersReverse = newValue
    }

    fun setChaptersInGridView(newValue: Boolean) {
        settings.isChaptersGridView = newValue
    }

    fun setHideReadChapters(newValue: Boolean) {
        settings.isHideReadChapters = newValue
    }

    fun setKeepReadChaptersDimmed(newValue: Boolean) {
        settings.keepReadChaptersDimmed = newValue
    }

    fun setMergeRepeatedChapters(newValue: Boolean) {
        settings.isMergeRepeatedChapters = newValue
    }

    fun setSelectedBranch(branch: String?) {
        selectedBranch.value = branch
    }

    fun performChapterSearch(query: String?) {
        chaptersQuery.value = query?.trim().orEmpty()
    }

    fun getContentOrNull(): Content? = mangaDetails.value?.toContent()

    /** Translate these chapters, one after another. Overridden by the details view model. */
    open fun translateChapters(chapterIds: Collection<Long>) = Unit

    /** Rebuilds the translated marks from what is already stored. Overridden by the details view model. */
    open fun rebuildTranslationMarks(chapterIds: Collection<Long>) = Unit

    fun requireContent() = mangaDetails.requireValue().toContent()

    fun markChapterAsCurrent(chapterId: Long) {
        launchJob(Dispatchers.Default) {
            val manga = mangaDetails.requireValue()
            val progress = calculateGroupedChapterProgress(
                chapters = manga.allChapters,
                chapterId = chapterId,
                chapterPercent = 0f,
            ) ?: error("Chapter not found")
            historyRepository.addOrUpdate(
                manga = manga.toContent(),
                chapterId = chapterId,
                page = 0,
                scroll = 0,
                percent = progress.percent,
                force = true,
                resetFurthest = true,
            )
        }
    }

    fun download(chapterId: Long, isMeteredNetworkAllowed: Boolean, preferredQuality: String? = null) {
        download(setOf(chapterId), isMeteredNetworkAllowed, preferredQuality)
    }

    fun setBookmarksForChapters(chapterIds: Set<Long>, removeExisting: Boolean) {
        launchJob(Dispatchers.Default) {
            val manga = mangaDetails.value?.toContent() ?: return@launchJob
            // Every branch counts: the video player's episode panel lists them all, not only the selected one.
            val bookmarkableIds = chapterIds.filter { manga.findChapterById(it) != null }
            val bookmarksByChapter = bookmarks.value
                .filter { it.chapterId in chapterIds }
                .groupBy { it.chapterId }
            if (removeExisting) {
                val bookmarkIdsToRemove = bookmarksByChapter.values
                    .flatten()
                    .mapTo(LinkedHashSet()) { it.pageId }
                if (bookmarkIdsToRemove.isNotEmpty()) {
                    bookmarksRepository.removeBookmarks(bookmarkIdsToRemove)
                }
                return@launchJob
            }
            for (chapterId in bookmarkableIds) {
                if (chapterId in bookmarksByChapter) {
                    continue
                }
                val bookmark = Bookmark(
                    manga = manga,
                    pageId = chapterId,
                    chapterId = chapterId,
                    page = 0,
                    scroll = 0,
                    imageUrl = manga.coverUrl.orEmpty(),
                    createdAt = Instant.now(),
                    percent = 0f,
                )
                bookmarksRepository.addBookmark(bookmark)
            }
        }
    }

    /** 视频清晰度选择已随视频功能移除：直接按默认清晰度下载。 */
    fun probeAndDownload(snapshot: Set<Long>) {
        download(snapshot, isMeteredNetworkAllowed = true)
    }

    fun download(
        snapshot: Set<Long>,
        isMeteredNetworkAllowed: Boolean,
        preferredQuality: String? = null,
        videoSubtitleSelection: String? = null,
    ) {
        val manga = mangaDetails.value?.toContent() ?: return
        val items = chapters.value.filter { it.chapter.id in snapshot }

            val task = DownloadTask.createExecutionTask(
                executionMangaId = manga.id,
                displayMangaId = manga.id,
                isPaused = false,
                isSilent = false,
                executionChapterIds = items.map { it.chapter.id }.toLongArray(),
                executionChapterRefs = items.map { ExecutionChapterRef.fromChapter(it.chapter) },
                destination = null,
                format = null,
                allowMeteredNetwork = isMeteredNetworkAllowed,
                preferredQuality = preferredQuality,
                videoSubtitleSelection = videoSubtitleSelection,
        )
        launchJob(Dispatchers.Default) {
            downloadScheduler.schedule(setOf(manga to task))
            onDownloadStarted.call(Unit)
        }
    }

    /**
     * Upscales the selected chapters in the background. Chapters that are not downloaded are downloaded first,
     * and pages already upscaled with the current model are found in the cache and skipped.
     */
    fun prepareSuperResolution(snapshot: Set<Long>, isMeteredNetworkAllowed: Boolean) {
        schedulePreparation(snapshot, DownloadTaskKind.PREPARE_SUPER_RESOLUTION, isMeteredNetworkAllowed)
    }

    private fun schedulePreparation(
        snapshot: Set<Long>,
        kind: DownloadTaskKind,
        isMeteredNetworkAllowed: Boolean,
    ) {
        val manga = mangaDetails.value?.toContent() ?: return
        val items = chapters.value.filter { it.chapter.id in snapshot }
            .filter { kind == DownloadTaskKind.PREPARE_SUPER_RESOLUTION || it.isDownloaded || it.chapter.source.isLocal }
        if (items.isEmpty()) {
            return
        }
            val task = DownloadTask.createExecutionTask(
                executionMangaId = manga.id,
                displayMangaId = manga.id,
                isPaused = false,
                isSilent = snapshot.size == 1,
                executionChapterIds = items.map { it.chapter.id }.toLongArray(),
                executionChapterRefs = items.map { ExecutionChapterRef.fromChapter(it.chapter) },
                destination = null,
                format = null,
                allowMeteredNetwork = isMeteredNetworkAllowed,
                kind = kind,
        )
        launchJob(Dispatchers.Default) {
            downloadScheduler.schedule(setOf(manga to task))
            onDownloadStarted.call(Unit)
        }
    }

    fun deleteLocal() {
        val m = mangaDetails.value?.local?.manga
        if (m == null) {
            errorEvent.call(FileNotFoundException())
            return
        }
        launchLoadingJob(Dispatchers.Default) {
            deleteLocalContentUseCase(m)
            onContentRemoved.call(m)
        }
    }

    /**
     * Deletes downloaded chapters with no message and no waiting. The rows change
     * here, synchronously -- a deleted chapter becomes its plain source row again,
     * or leaves a local or downloaded-only list -- and the files follow. They used
     * to change only after a foreground service had started, the files had gone and
     * the whole folder had been re-parsed, which is what the "removed in the
     * background" snackbar was apologising for.
     *
     * The repository still re-parses and emits the real result, and the collector in
     * init overwrites this state with the disk, so the optimistic rows are only ever
     * a head start. A failure has to re-read the disk itself: the linked-directory
     * guard and the not-stored check throw before the repository's emit, and rows
     * trimmed for a deletion that never happened would be a lie.
     */
    fun deleteChapters(chapterIds: Set<Long>) {
        if (chapterIds.isEmpty()) {
            return
        }
        // Captured before the state is trimmed: the repository gets what the service
        // used to be handed, not a content whose chapters are already gone.
        val manga = mangaDetails.value?.toContent() ?: return
        removeLocalChaptersFromState(chapterIds)
        // Process scope, not viewModelScope: leaving the screen right after tapping
        // delete must not cancel a half-finished deletion.
        processLifecycleScope.launch(Dispatchers.IO) {
            try {
                interactor.deleteChapters(manga, chapterIds)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                runCatching { onDownloadComplete(null) }
                errorEvent.call(e)
            }
        }
    }

    /** Trims [chapterIds] out of the shown state; the details screen also trims its base. */
    protected open fun removeLocalChaptersFromState(chapterIds: Set<Long>) {
        mangaDetails.update { it?.withoutLocalChapters(chapterIds) }
    }

    private fun List<ChapterListItem>.filterSearch(query: String): List<ChapterListItem> {
        if (query.isEmpty() || this.isEmpty()) {
            return this
        }
        return filter { it.contains(query) }
    }

    protected open suspend fun onDownloadComplete(downloadedContent: LocalContent?) {
        mangaDetails.update { interactor.updateLocal(it, downloadedContent) }
    }

    private companion object {


    }

}

/**
 * Applies "hide read chapters" and then the list direction. The receiver must be in reading order:
 * "read before the current chapter" is judged by position, so filtering an already reversed list
 * would keep every earlier chapter.
 */
internal fun List<ChapterListItem>.hideReadAndOrder(
    hideRead: Boolean,
    reversed: Boolean,
): List<ChapterListItem> {
    val currentIndex = if (hideRead) indexOfFirst { it.isCurrent } else -1
    val visible = if (currentIndex <= 0) {
        this
    } else {
        filterIndexed { index, item -> index >= currentIndex || item.isUnread || item.isCurrent }
    }
    return if (reversed) visible.asReversed() else visible
}

internal fun List<ChapterListItem>.mergeRepeated(): List<ChapterListItem> {
    if (this.isEmpty()) return this
    val groups = this.groupBy { item ->
        val ch = item.chapter
        if (ch.number > 0f) {
            val volKey = if (ch.volume > 0) ch.volume else null
            "num_${volKey}_${ch.number}"
        } else {
            val titleKey = ch.title?.lowercase()?.trim()
            if (!titleKey.isNullOrBlank()) {
                "title_$titleKey"
            } else {
                "unique_${ch.id}_${ch.url}"
            }
        }
    }
    return groups.map { (_, groupList) ->
        if (groupList.size == 1) {
            groupList.first()
        } else {
            groupList.firstOrNull { it.isCurrent } ?: groupList.maxWithOrNull(
                compareBy<ChapterListItem> { it.chapter.uploadDate }
                    .thenBy { it.isDownloaded }
                    .thenBy { it.chapter.scanlator?.isNotBlank() == true }
                    .thenBy { it.chapter.title?.length ?: 0 }
            ) ?: groupList.first()
        }
    }
}

private data class ReadMarks(val current: Long, val furthest: Long, val keepDimmed: Boolean)
