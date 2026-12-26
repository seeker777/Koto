package org.skepsun.kototoro.details.ui.pager.chapters.compose

import android.view.View
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.clip
import org.skepsun.kototoro.core.ui.BaseComposeActivity
import org.skepsun.kototoro.core.ui.compose.KototoroGlassDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.android.material.snackbar.Snackbar
import org.skepsun.kototoro.R
import org.skepsun.kototoro.core.model.getContentType
import org.skepsun.kototoro.core.model.getLocalizedTitle
import org.skepsun.kototoro.core.model.isLocal
import org.skepsun.kototoro.core.nav.AppRouter
import org.skepsun.kototoro.core.nav.ReaderIntent
import org.skepsun.kototoro.core.prefs.AppSettings
import org.skepsun.kototoro.core.prefs.observeAsState
import org.skepsun.kototoro.core.prefs.rememberChapterRowActionPrefs
import org.skepsun.kototoro.core.ui.adaptive.TvTextButton
import org.skepsun.kototoro.core.util.ext.findActivity
import org.skepsun.kototoro.core.util.ext.makeSnackbar
import org.skepsun.kototoro.core.util.ext.printStackTraceDebug
import org.skepsun.kototoro.core.util.ext.observeEvent
import org.skepsun.kototoro.download.ui.worker.VideoDownloadSubtitleSelection
import org.skepsun.kototoro.details.ui.DetailsViewModel
import org.skepsun.kototoro.details.ui.model.ChapterListItem
import org.skepsun.kototoro.details.ui.compose.state.DetailsPaneState
import org.skepsun.kototoro.details.ui.pager.ChaptersPagesViewModel
import org.skepsun.kototoro.details.ui.pager.chapters.ChapterGroupsManager
import org.skepsun.kototoro.details.ui.missingChapterTotal
import org.skepsun.kototoro.details.ui.withVolumeHeaders
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.reader.ui.ReaderNavigationCallback

@Composable
fun ChaptersScreenRoot(
    viewModel: ChaptersPagesViewModel,
    router: AppRouter,
    viewForSnackbar: View,
    lifecycleOwner: LifecycleOwner,
    isScrollEnabled: Boolean = true,
    requestInitialFocus: Boolean = true,
    detailsPaneState: DetailsPaneState? = null,
    handleSelectionBackPressInternally: Boolean = true,
    onSelectionStateChange: (ChapterSelectionUiState?) -> Unit = {},
    dragModifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val isGridView by viewModel.isChaptersInGridView.collectAsStateWithLifecycle(initialValue = false)
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle(initialValue = false)
    val quickFilter by viewModel.quickFilter.collectAsStateWithLifecycle(initialValue = emptyList())
    val emptyReason by viewModel.emptyReason.collectAsStateWithLifecycle(initialValue = null)
    val chapters by viewModel.chapters.collectAsStateWithLifecycle(initialValue = emptyList())
    val selectedBranch by viewModel.selectedBranch.collectAsStateWithLifecycle(initialValue = null)
    val contentDetails by viewModel.mangaDetails.collectAsStateWithLifecycle(initialValue = null)
    val contentType = contentDetails?.toContent()?.source?.getContentType()
    // Super resolution upscales page images, so it only applies to downloaded image chapters.
    val isImageContent = contentType != ContentType.NOVEL && contentType != ContentType.HENTAI_NOVEL

    val appContext = context.applicationContext
    val settings = remember(appContext) { AppSettings(appContext) }
    val rowActions = rememberChapterRowActionPrefs()
    val gridSize by settings.observeAsState(AppSettings.KEY_GRID_SIZE_CHAPTERS) { gridSizeChapters }
    val showMissingChapters by settings.observeAsState(AppSettings.KEY_MISSING_CHAPTER_INDICATORS) {
        isMissingChapterIndicatorsEnabled
    }

    val gridScale = (gridSize / 100f)

    val chaptersWithHeaders = remember(chapters) {
        chapters.withVolumeHeaders(context, showMissingChapters)
    }
    val missingChapterTotal = remember(chaptersWithHeaders) { chaptersWithHeaders.missingChapterTotal() }

    val groupsManager = remember { ChapterGroupsManager() }

    val collapsedChapters = remember(chaptersWithHeaders, groupsManager.collapsedGroups) {
        groupsManager.applyCollapsedState(chaptersWithHeaders)
    }
    val foldableGroupIds = remember(chaptersWithHeaders) {
        groupsManager.foldableGroupIds(chaptersWithHeaders)
    }
    // Folding moves the rows; once the user folds, the list stays put instead of jumping back to the current chapter.
    var hasFolded by remember { mutableStateOf(false) }

    val selectedItemIds = remember { mutableStateListOf<Long>() }
    var hasShownSelectionHint by remember { mutableStateOf(false) }
    val selectedIds = remember(selectedItemIds.toList()) {
        selectedItemIds.toSet()
    }
    val visibleChapterIds = remember(chapters) {
        chapters.mapTo(linkedSetOf()) { it.chapter.id }
    }
    val visibleSelectableIds = remember(collapsedChapters) {
        collapsedChapters
            .filterIsInstance<ChapterListItem>()
            .map { it.chapter.id }
    }
    val initialCurrentChapterId = remember(collapsedChapters) {
        collapsedChapters
            .filterIsInstance<ChapterListItem>()
            .firstOrNull { it.isCurrent }
            ?.chapter
            ?.id
    }
    val selectedItems = remember(chapters, selectedIds) {
        chapters.filter { it.chapter.id in selectedIds }
    }
    val downloadableChapterIds = remember(selectedItems) {
        selectedItems
            .filterNot { it.isDownloaded || it.chapter.source.isLocal }
            .mapTo(linkedSetOf()) { it.chapter.id }
    }
    val deletableChapterIds = remember(selectedItems) {
        selectedItems
            .filter { it.isDownloaded || it.chapter.source.isLocal }
            .mapTo(linkedSetOf()) { it.chapter.id }
    }

    BackHandler(enabled = selectedIds.isNotEmpty() && handleSelectionBackPressInternally) {
        selectedItemIds.clear()
    }

    DisposableEffect(Unit) {
        viewModel.onShowMessage.observeEvent(lifecycleOwner) { messageResId ->
            viewForSnackbar.makeSnackbar(messageResId, Snackbar.LENGTH_LONG).show()
        }
        onDispose {
            onSelectionStateChange(null)
        }
    }

    LaunchedEffect(chapters, quickFilter, selectedBranch) {
        if (chapters.isNotEmpty()) {
            return@LaunchedEffect
        }
        val branches = quickFilter.mapNotNull { chip ->
            (chip.data as? org.skepsun.kototoro.list.domain.ListFilterOption.Branch)?.titleText
        }
        if (branches.isNotEmpty() && selectedBranch !in branches) {
            viewModel.setSelectedBranch(branches.first())
        }
    }
    LaunchedEffect(visibleChapterIds) {
        selectedItemIds.retainAll(visibleChapterIds)
    }
    LaunchedEffect(selectedIds.isNotEmpty()) {
        if (selectedIds.isNotEmpty() && !hasShownSelectionHint) {
            hasShownSelectionHint = true
            try {
                viewForSnackbar.makeSnackbar(R.string.chapter_range_selection_hint, Snackbar.LENGTH_LONG).show()
            } catch (e: IllegalArgumentException) {
                e.printStackTraceDebug()
                Toast.makeText(
                    context,
                    R.string.chapter_range_selection_hint,
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
    // 视频功能已移除：下载前只询问计费网络。
    val startDownload: (Set<Long>) -> Unit = remember(router, viewModel) {
        { chapterIds ->
            router.askForDownloadOverMeteredNetwork { allow ->
                viewModel.download(chapterIds, allow)
            }
        }
    }
    val handleSelectionAction: (Int) -> Unit = remember(
        startDownload,
        context,
        deletableChapterIds,
        downloadableChapterIds,
        router,
        selectedIds,
        selectedItems,
        selectedItemIds,
        viewForSnackbar,
        viewModel,
    ) {
        { actionId ->
            if (selectedIds.isEmpty()) {
                Unit
            } else {
                val removeBookmarks = selectedItems.isNotEmpty() && selectedItems.all { it.isBookmarked }
                when (actionId) {
                    R.id.action_save -> startDownload(downloadableChapterIds)

                    R.id.action_mark_current -> {
                        if (selectedIds.size == 1) {
                            viewModel.markChapterAsCurrent(selectedIds.first())
                        }
                    }

                    R.id.action_bookmark -> {
                        viewModel.setBookmarksForChapters(selectedIds, removeExisting = removeBookmarks)
                    }

                    // No message and no waiting: the rows change now, the files follow.
                    R.id.action_delete -> viewModel.deleteChapters(deletableChapterIds)
                }
                selectedItemIds.clear()
            }
        }
    }
    val selectionState = remember(
        deletableChapterIds,
        downloadableChapterIds,
        handleSelectionAction,
        isImageContent,
        router,
        selectedIds,
        selectedItems,
        viewModel,
        visibleSelectableIds,
    ) {
        if (selectedIds.isEmpty()) {
            null
        } else {
            ChapterSelectionUiState(
                selectedCount = selectedIds.size,
                canSelectAll = selectedIds.size < visibleSelectableIds.size,
                canDownload = downloadableChapterIds.isNotEmpty(),
                canDelete = deletableChapterIds.isNotEmpty(),
                canMarkCurrent = selectedItems.size == 1 && !selectedItems.first().isCurrent,
                canBookmark = selectedItems.isNotEmpty(),
                isBookmarkRemoveAction = selectedItems.isNotEmpty() && selectedItems.all { it.isBookmarked },
                canPrepareSuperResolution = isImageContent && settings.isReaderSuperResolutionEnabled,
                canTranslate = rowActions.showTranslate,
                canCancelTranslation = org.skepsun.kototoro.reader.mangatranslate.TranslateRunner
                    .chapterState.value?.running == true,
                canClearTranslation = selectedIds.any { id ->
                    org.skepsun.kototoro.reader.mangatranslate.ChapterTranslationStatus
                        .hasTranslation(id)
                },
                onTranslate = {
                    viewModel.translateChapters(selectedIds.toSet())
                    selectedItemIds.clear()
                },
                onCancelTranslation = {
                    org.skepsun.kototoro.reader.mangatranslate.TranslateRunner.cancelChapter()
                },
                onClearTranslation = {
                    selectedIds.toList().forEach { id ->
                        org.skepsun.kototoro.reader.mangatranslate.TranslateRunner
                            .clearChapter(context, id)
                    }
                    selectedItemIds.clear()
                },
                onClearSelection = { selectedItemIds.clear() },
                onSelectAll = {
                    selectedItemIds.clear()
                    selectedItemIds.addAll(visibleSelectableIds)
                },
                onDownload = { handleSelectionAction(R.id.action_save) },
                onDelete = { handleSelectionAction(R.id.action_delete) },
                onMarkCurrent = { handleSelectionAction(R.id.action_mark_current) },
                onBookmark = { handleSelectionAction(R.id.action_bookmark) },
                onPrepareSuperResolution = {
                    val chapterIds = selectedIds.toSet()
                    // Only chapters that still need downloading make the network type matter.
                    if (downloadableChapterIds.isEmpty()) {
                        viewModel.prepareSuperResolution(chapterIds, isMeteredNetworkAllowed = true)
                    } else {
                        router.askForDownloadOverMeteredNetwork { allow ->
                            viewModel.prepareSuperResolution(chapterIds, allow)
                        }
                    }
                    selectedItemIds.clear()
                },
            )
        }
    }

    SideEffect {
        onSelectionStateChange(selectionState)
    }

        val translationStatus by org.skepsun.kototoro.reader.mangatranslate.ChapterTranslationStatus
            .flow.collectAsStateWithLifecycle(initialValue = emptyMap())
        LaunchedEffect(collapsedChapters.size) {
            val chapterIds = collapsedChapters.filterIsInstance<ChapterListItem>()
                .map { it.chapter.id }
            org.skepsun.kototoro.reader.mangatranslate.ChapterTranslationStatus
                .prime(context, chapterIds)
            // A chapter whose pages are all translated already counts as translated, and one
            // that is half done says so, without translating anything again.
            org.skepsun.kototoro.reader.mangatranslate.ChapterTranslationStatus
                .reconcile(context, chapterIds)
            viewModel.rebuildTranslationMarks(chapterIds)
            // A chapter whose translation was interrupted resumes from the pages still missing.
            // r82: never in AI mode. The mark stays for a switch back to FAST or HYBRID, but
            // nothing starts translating a chapter he never opened on his own key.
            val aiMode = org.skepsun.kototoro.reader.mangatranslate.TranslateSettings
                .engine(context) == org.skepsun.kototoro.reader.mangatranslate.TranslateEngine.AI
            val pending = org.skepsun.kototoro.reader.mangatranslate.TranslateSettings
                .pendingChapters(context)
            if (!aiMode && pending.isNotEmpty()) {
                val visible = collapsedChapters.filterIsInstance<ChapterListItem>()
                    .map { it.chapter.id }
                    .filter { it in pending }
                if (visible.isNotEmpty()) viewModel.translateChapters(visible)
            }
        }
        val itemsWithTranslation = remember(collapsedChapters, translationStatus) {
            if (translationStatus.isEmpty()) {
                collapsedChapters
            } else {
                collapsedChapters.map { item ->
                    if (item !is ChapterListItem) return@map item
                    val status = translationStatus[item.chapter.id] ?: return@map item
                    item.copy(
                        isTranslated = status.state != org.skepsun.kototoro.reader.mangatranslate.ChapterTranslationStatus.State.RUNNING,
                        translationProgress = if (
                            status.state != org.skepsun.kototoro.reader.mangatranslate.ChapterTranslationStatus.State.DONE
                        ) {
                            status.progress
                        } else {
                            null
                        },
                    )
                }
            }
        }
        ChaptersScreen(
            requestInitialFocus = requestInitialFocus,
            items = itemsWithTranslation,
            onItemClearTranslation = { item ->
                org.skepsun.kototoro.reader.mangatranslate.TranslateRunner
                    .clearChapter(context, item.chapter.id)
            },
            isGridView = isGridView,
            isScrollEnabled = isScrollEnabled,
            detailsPaneState = detailsPaneState,
            gridScale = gridScale,
            missingChapterTotal = missingChapterTotal,
            selectedItemIds = selectedIds,
            filterChips = quickFilter,
            isLoading = isLoading,
        emptyMessageResId = emptyReason?.msgResId,
        initialChapterId = initialCurrentChapterId.takeUnless { hasFolded },
        onItemDownload = if (rowActions.showDownload) {
            { item -> startDownload(setOf(item.chapter.id)) }
        } else {
            null
        },
        showFirstPageThumbnails = rowActions.showThumbnails,
        onItemTranslate = if (rowActions.showTranslate) {
            { item, _ -> viewModel.translateChapters(listOf(item.chapter.id)) }
        } else {
            null
        },
        onItemClick = { item ->
            if (selectedIds.isNotEmpty()) {
                if (selectedIds.contains(item.chapter.id)) {
                    selectedItemIds.remove(item.chapter.id)
                } else {
                    selectedItemIds.add(item.chapter.id)
                }
            } else {
                val manga = viewModel.getContentOrNull() ?: return@ChaptersScreen
                val navigationCallback = (context as? ReaderNavigationCallback)
                    ?: (context.findActivity() as? ReaderNavigationCallback)
                if (navigationCallback?.onChapterSelected(item.chapter) == true) {
                    return@ChaptersScreen
                }
                val targetState = org.skepsun.kototoro.reader.ui.ReaderState(item.chapter.id, 0, 0)
                (viewModel as? DetailsViewModel)?.recordDetailsJump(targetState, "detail_chapter")
                router.openReader(
                    ReaderIntent.Builder(context)
                        .manga(manga)
                        .state(targetState)
                        .build()
                )
            }
        },
        onItemLongClick = { item ->
            val range = resolveVisibleSelectionRange(
                visibleChapterIds = visibleSelectableIds,
                selectedIds = selectedIds,
                targetId = item.chapter.id,
            )
            if (range != null) {
                range.forEach { id ->
                    if (!selectedItemIds.contains(id)) {
                        selectedItemIds.add(id)
                    }
                }
            } else if (selectedItemIds.contains(item.chapter.id)) {
                selectedItemIds.remove(item.chapter.id)
            } else {
                selectedItemIds.add(item.chapter.id)
            }
        },
        onHeaderClick = { header ->
            if (header.isCollapsible) {
                hasFolded = true
                groupsManager.toggleGroup(header.groupId)
            }
        },
        allGroupsCollapsed = groupsManager.areAllCollapsed(foldableGroupIds),
        onToggleAllGroups = {
            hasFolded = true
            groupsManager.toggleAll(foldableGroupIds)
        },
        onFilterChipClick = { chip ->
            val branch = chip.data as? org.skepsun.kototoro.list.domain.ListFilterOption.Branch
            if (branch != null) {
                viewModel.setSelectedBranch(branch.titleText)
            }
        },
        onSelectionActionClick = handleSelectionAction,
        onClearSelection = { selectedItemIds.clear() },
        dragModifier = dragModifier,
    )
}

private fun resolveVisibleSelectionRange(
    visibleChapterIds: List<Long>,
    selectedIds: Set<Long>,
    targetId: Long,
): List<Long>? {
    if (selectedIds.size != 2 || targetId in selectedIds) {
        return null
    }
    val endpointIndexes = selectedIds.map { visibleChapterIds.indexOf(it) }
    if (endpointIndexes.any { it == -1 }) {
        return null
    }
    val targetIndex = visibleChapterIds.indexOf(targetId)
    if (targetIndex == -1) {
        return null
    }
    val start = endpointIndexes.minOrNull() ?: return null
    val end = endpointIndexes.maxOrNull() ?: return null
    if (targetIndex !in start..end) {
        return null
    }
    return visibleChapterIds.subList(start, end + 1)
}
